// The viewer's own YouTube playlists (signed in): the add-to-playlist picker (yt/playlist/targets),
// adding a video (yt/playlist/add), creating one from videos (yt/playlist/create), and saving an
// owned playlist's sort order (setPlaylistOrder, yt/playlist's Sort menu). Sharing one playlist between
// people is YouTube Music's own feature, so those commands speak to its client: who may do what
// (yt/playlist/access), the invite (yt/playlist/invite), joining by one (yt/playlist/join), ending it
// (yt/playlist/close) and who can open the playlist (yt/playlist/privacy).
// Kotlin twin: yt/YtPlaylistEdit.kt.

import { onAccept } from "../../transport";
import { JsEngineErrorImpl, commandHandler } from "../../protocol/command";
import { hostLogger } from "../../protocol/logger";
import { innertubeJson } from "./innertube";
import { musicJson } from "./ytmusic";
import type { JsLogger } from "../../protocol/logger";
import { REMOVE_TOKEN_PREFIX } from "./parse";
import { asString, get, isObj, textOf, walk } from "./scan";
import type { WirePlaylistTarget } from "./wire";

async function writeJson(out: PipeSink, value: object): Promise<void> {
  const p = out.writeObjectAsJson(value as Record<string, unknown>);
  if (p) await p;
}

function requiredString(args: Record<string, unknown>, name: string, command: string): string {
  const v = asString(args[name]);
  if (v === undefined || v === "") throw JsEngineErrorImpl.parse(command + " needs " + name);
  return v;
}

function videoIdsOf(args: Record<string, unknown>, command: string): string[] {
  const raw = args["videoIds"];
  const ids: string[] = [];
  if (Array.isArray(raw)) {
    for (const v of raw) {
      const id = asString(v);
      if (id !== undefined && id !== "") ids.push(id);
    }
  }
  if (ids.length === 0) throw JsEngineErrorImpl.parse(command + " needs videoIds");
  return ids;
}

/** The viewer's playlists (Watch later included), each flagged when it already holds the video. */
async function playlistTargets(videoId: string, log?: JsLogger): Promise<WirePlaylistTarget[]> {
  const root = await innertubeJson(
    "playlist/get_add_to_playlist",
    { "videoIds": [videoId], "excludeWatchLater": false },
    log,
  );
  const playlists: WirePlaylistTarget[] = [];
  walk(root, (k, v) => {
    if (k !== "playlistAddToOptionRenderer" || !isObj(v)) return;
    const playlistId = asString(v["playlistId"]);
    const title = textOf(v["title"]);
    if (playlistId === undefined || title === undefined) return true;
    const target: WirePlaylistTarget = { "playlistId": playlistId, "title": title };
    const privacy = asString(v["privacy"]);
    if (privacy !== undefined) target["privacy"] = privacy;
    if (v["containsSelectedVideos"] === "ALL") target["containsVideo"] = true;
    playlists.push(target);
    return true;
  });
  return playlists;
}

// {"videoId"} -> {"playlists": WirePlaylistTarget[]}.
onAccept(
  "yt/playlist/targets",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const videoId = requiredString(args, "videoId", "yt/playlist/targets");
    await writeJson(out, {
      "playlists": await playlistTargets(videoId, hostLogger(args, "yt/playlist/targets")),
    });
  }),
);

/** edit_playlist / create answer HTTP 200 with a failure status in the body. */
function requireSucceeded(root: Record<string, unknown>, what: string, code: string): void {
  const status = asString(root["status"]);
  if (status !== undefined && status !== "STATUS_SUCCEEDED") {
    throw new JsEngineErrorImpl(what + " answered " + status, code);
  }
}

// {"playlistId","videoId"} -> {}.
onAccept(
  "yt/playlist/add",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const playlistId = requiredString(args, "playlistId", "yt/playlist/add");
    const videoId = requiredString(args, "videoId", "yt/playlist/add");
    const root = await innertubeJson(
      "browse/edit_playlist",
      {
        "playlistId": playlistId,
        "actions": [{ "action": "ACTION_ADD_VIDEO", "addedVideoId": videoId }],
      },
      hostLogger(args, "yt/playlist/add"),
    );
    requireSucceeded(root, "edit_playlist", "E20105");
    await writeJson(out, {});
  }),
);

/** Whether the viewer's playlist holds the video; null when YouTube doesn't list the playlist. */
async function holdsVideo(
  playlistId: string,
  videoId: string,
  log?: JsLogger,
): Promise<boolean | null> {
  for (const target of await playlistTargets(videoId, log)) {
    if (target["playlistId"] === playlistId) return target["containsVideo"] === true;
  }
  return null;
}

// {"token"} -> {}. `token` is a video item's removeToken. YouTube's word on the edit is the answer: its
// add-to-playlist list goes on naming a removed video for seconds, so that list never turns a success into a
// failure. Other copies of the video go by its id; YouTube refuses that when none is left.
onAccept(
  "yt/playlist/remove",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const token = requiredString(args, "token", "yt/playlist/remove");
    const body =
      token.indexOf(REMOVE_TOKEN_PREFIX) === 0 ? token.slice(REMOVE_TOKEN_PREFIX.length) : "";
    const [playlistId, setVideoId, videoId] = body.split(":");
    if (!playlistId || !setVideoId || !videoId) {
      throw JsEngineErrorImpl.parse("yt/playlist/remove bad token " + token);
    }
    const log = hostLogger(args, "yt/playlist/remove");
    /** Whether YouTube said the edit succeeded; false when it answered without a status. */
    const edit = async (action: Record<string, unknown>): Promise<boolean> => {
      const root = await innertubeJson(
        "browse/edit_playlist",
        { "playlistId": playlistId, "actions": [action] },
        log,
      );
      requireSucceeded(root, "edit_playlist", "E20111");
      return asString(root["status"]) !== undefined;
    };

    // YouTube's refusal of an entry or a video the playlist doesn't have: removed elsewhere, or a moment ago.
    const refused = (e: unknown): e is JsEngineErrorImpl =>
      e instanceof JsEngineErrorImpl && (e.code === "E20140" || e.code === "E20111");

    let removed = false;
    let failure = new JsEngineErrorImpl("edit_playlist answered without a status", "E20178");
    try {
      removed = await edit({ "action": "ACTION_REMOVE_VIDEO", "setVideoId": setVideoId });
    } catch (e) {
      if (!refused(e)) throw e;
      failure = e;
    }
    const copies = await edit({
      "action": "ACTION_REMOVE_VIDEO_BY_VIDEO_ID",
      "removedVideoId": videoId,
    }).catch((e: unknown) => {
      if (!refused(e)) throw e;
      return false;
    });
    if (!removed && !copies && (await holdsVideo(playlistId, videoId, log)) !== false) {
      throw failure;
    }
    await writeJson(out, {});
  }),
);

// {"title","privacy","videoIds"} -> {"playlistId"}. `privacy` is PUBLIC | UNLISTED | PRIVATE.
onAccept(
  "yt/playlist/create",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const title = requiredString(args, "title", "yt/playlist/create");
    const privacy = requiredString(args, "privacy", "yt/playlist/create");
    const videoIds = videoIdsOf(args, "yt/playlist/create");
    const root = await innertubeJson(
      "playlist/create",
      { "title": title, "privacyStatus": privacy, "videoIds": videoIds },
      hostLogger(args, "yt/playlist/create"),
    );
    requireSucceeded(root, "playlist/create", "E20106");
    const playlistId =
      asString(root["playlistId"]) ?? asString(get(root, "playlist", "playlistId"));
    if (playlistId === undefined) {
      throw new JsEngineErrorImpl("playlist/create answered without a playlistId", "E20107");
    }
    await writeJson(out, { "playlistId": playlistId });
  }),
);

/** One edit of a playlist through YouTube Music. */
async function editOnMusic(
  playlistId: string,
  action: Record<string, unknown>,
  code: string,
  log?: JsLogger,
): Promise<Record<string, unknown>> {
  const root = await musicJson(
    "browse/edit_playlist",
    { "playlistId": playlistId, "actions": [action] },
    log,
  );
  requireSucceeded(root, "edit_playlist", code);
  return root;
}

// {"playlistId"} -> {"owned","privacy"?,"shared"}: `privacy` (PUBLIC | UNLISTED | PRIVATE) is known only
// for the viewer's own; `shared` when other people can add songs to it.
onAccept(
  "yt/playlist/access",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const playlistId = requiredString(args, "playlistId", "yt/playlist/access");
    const root = await musicJson(
      "browse",
      { "browseId": "VL" + playlistId },
      hostLogger(args, "yt/playlist/access"),
    );
    const access: Record<string, unknown> = { "owned": false, "shared": false };
    walk(root, (k, v) => {
      // Rows below the header carry nothing of this, and there can be hundreds.
      if (k === "musicPlaylistShelfRenderer") return true;
      if (k === "musicEditablePlaylistDetailHeaderRenderer") access["owned"] = true;
      if (k === "musicPlaylistEditHeaderRenderer") {
        const privacy = asString(get(v, "privacy"));
        if (privacy !== undefined) access["privacy"] = privacy;
      }
      // The faces in the header open the list of people when there are several.
      if (k === "facepile") {
        walk(v, (_, inner) => {
          if (inner === "PAplaylist_collaborate") access["shared"] = true;
        });
      }
      return;
    });
    await writeJson(out, access);
  }),
);

// {"playlistId"} -> {"token"}: opens the playlist to other people and mints the invite they join by.
// YouTube refuses it on a private playlist.
onAccept(
  "yt/playlist/invite",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const root = await editOnMusic(
      requiredString(args, "playlistId", "yt/playlist/invite"),
      { "action": "ACTION_CREATE_COLLABORATION_INVITE_LINK" },
      "E20174",
      hostLogger(args, "yt/playlist/invite"),
    );
    const m = /[?&]jct=([^&#]+)/.exec(asString(root["collaborationInviteLink"]) ?? "");
    if (m === null || m[1] === undefined) {
      throw new JsEngineErrorImpl("invite answered without a link", "E20175");
    }
    await writeJson(out, { "token": decodeURIComponent(m[1]) });
  }),
);

// {"playlistId","token"} -> {}. YouTube turns away a spent invite and someone already in with the same
// refusal, so both get one code.
onAccept(
  "yt/playlist/join",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    const playlistId = requiredString(args, "playlistId", "yt/playlist/join");
    const token = requiredString(args, "token", "yt/playlist/join");
    try {
      await editOnMusic(
        playlistId,
        { "action": "ACTION_JOIN_COLLABORATION", "joinCollaborationToken": token },
        "invite_refused",
        hostLogger(args, "yt/playlist/join"),
      );
    } catch (e) {
      if (e instanceof JsEngineErrorImpl && (e.code === "sign_in" || e.code === "E20142")) {
        throw new JsEngineErrorImpl(e.message, "invite_refused");
      }
      throw e;
    }
    await writeJson(out, {});
  }),
);

// {"playlistId"} -> {}: ends every invite and takes everyone else off the playlist; their songs stay.
onAccept(
  "yt/playlist/close",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    await editOnMusic(
      requiredString(args, "playlistId", "yt/playlist/close"),
      { "action": "ACTION_SET_CLOSED_TO_CONTRIBUTIONS", "closedToContributions": true },
      "E20176",
      hostLogger(args, "yt/playlist/close"),
    );
    await writeJson(out, {});
  }),
);

// {"playlistId","privacy"} -> {}. `privacy` is PUBLIC | UNLISTED | PRIVATE.
onAccept(
  "yt/playlist/privacy",
  commandHandler(async (src, out) => {
    const args = await src.readJsonObject();
    await editOnMusic(
      requiredString(args, "playlistId", "yt/playlist/privacy"),
      {
        "action": "ACTION_SET_PLAYLIST_PRIVACY",
        "playlistPrivacy": requiredString(args, "privacy", "yt/playlist/privacy"),
      },
      "E20177",
      hostLogger(args, "yt/playlist/privacy"),
    );
    await writeJson(out, {});
  }),
);

/** Save [playlistId]'s video order — YouTube's Sort menu on an owned playlist does exactly this. */
export async function setPlaylistOrder(
  playlistId: string,
  order: number,
  params: string,
  log?: JsLogger,
): Promise<void> {
  const fields: Record<string, unknown> = {
    "playlistId": playlistId,
    "actions": [{ "action": "ACTION_SET_PLAYLIST_VIDEO_ORDER", "playlistVideoOrder": order }],
  };
  if (params !== "") fields["params"] = params;
  const root = await innertubeJson("browse/edit_playlist", fields, log);
  requireSucceeded(root, "edit_playlist", "E20160");
}
