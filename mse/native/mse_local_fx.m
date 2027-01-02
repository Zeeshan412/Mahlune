#ifdef __APPLE__
/* The in-app equalizer for AVPlayer: an audio tap on the item runs the same audio_fx.c as streamed audio. */
#import "audio_fx.h"
#import "mse_native.h"
#import <AVFoundation/AVFoundation.h>
#import <MediaToolbox/MediaToolbox.h>
#import <stdatomic.h>
#import <stdlib.h>

/* Shared by the player and every live tap: the last one out frees it. */
typedef struct {
    atomic_int refs;
    /* The equalizer remembers the sound it was given, so each part of a split song has its own. */
    AudioFx *fx[2];
    _Atomic float gain[2];
} LocalFx;

/* One item's tap: the format its samples come in. */
typedef struct {
    LocalFx *shared;
    AudioFx *fx;
    /* A split song's part: how loud it is to be, and how loud it is by now. NULL for a whole song. */
    _Atomic float *gain;
    float gain_now;
    int channels;
    int interleaved;
    int usable;
} LocalTap;

static void local_fx_release(LocalFx *s)
{
    if (atomic_fetch_sub(&s->refs, 1) == 1) {
        audio_fx_destroy(s->fx[0]);
        audio_fx_destroy(s->fx[1]);
        free(s);
    }
}

/* Glides to the wanted loudness over the buffer: a jump would click. */
static void apply_gain(float *l, float *r, int stride, int frames, float from, float to)
{
    if (from == 1.f && to == 1.f)
        return;
    for (int i = 0; i < frames; i++) {
        float g = from + (to - from) * (float)(i + 1) / (float)frames;
        l[i * stride] *= g;
        if (r)
            r[i * stride] *= g;
    }
}

static void tap_init(MTAudioProcessingTapRef tap, void *client, void **storage)
{
    (void)tap;
    *storage = client;
}

static void tap_finalize(MTAudioProcessingTapRef tap)
{
    LocalTap *t = (LocalTap *)MTAudioProcessingTapGetStorage(tap);
    local_fx_release(t->shared);
    free(t);
}

static void tap_prepare(MTAudioProcessingTapRef tap, CMItemCount max_frames, const AudioStreamBasicDescription *f)
{
    LocalTap *t = (LocalTap *)MTAudioProcessingTapGetStorage(tap);
    (void)max_frames;
    t->channels = (int)f->mChannelsPerFrame;
    t->interleaved = (f->mFormatFlags & kAudioFormatFlagIsNonInterleaved) == 0;
    /* Mono and stereo float, which is what AVPlayer hands out; anything else plays untouched. */
    t->usable = f->mFormatID == kAudioFormatLinearPCM && (f->mFormatFlags & kAudioFormatFlagIsFloat) != 0 &&
        f->mBitsPerChannel == 32 && (t->channels == 1 || t->channels == 2);
    if (t->usable) {
        audio_fx_reset(t->fx);
        audio_fx_set_rate(t->fx, (int)(f->mSampleRate + 0.5));
    }
}

static void tap_unprepare(MTAudioProcessingTapRef tap)
{
    (void)tap;
}

static void tap_process(MTAudioProcessingTapRef tap, CMItemCount frames, MTAudioProcessingTapFlags flags,
                        AudioBufferList *io, CMItemCount *frames_out, MTAudioProcessingTapFlags *flags_out)
{
    LocalTap *t = (LocalTap *)MTAudioProcessingTapGetStorage(tap);
    (void)flags;
    if (MTAudioProcessingTapGetSourceAudio(tap, frames, io, flags_out, NULL, frames_out) != noErr) {
        *frames_out = 0;
        return;
    }
    if (!t->usable || io->mNumberBuffers < 1 || !io->mBuffers[0].mData)
        return;
    float *l = (float *)io->mBuffers[0].mData, *r = NULL;
    int stride = 1, frames_now = (int)*frames_out;
    if (t->channels == 2 && t->interleaved) {
        r = l + 1;
        stride = 2;
    } else if (t->channels == 2) {
        if (io->mNumberBuffers < 2 || !io->mBuffers[1].mData)
            return;
        r = (float *)io->mBuffers[1].mData;
    }
    if (t->gain && frames_now > 0) {
        float to = atomic_load(t->gain);
        apply_gain(l, r, stride, frames_now, t->gain_now, to);
        t->gain_now = to;
    }
    audio_fx_color_f32(t->fx, l, r, stride, frames_now);
}

void *mse_local_fx_create(void)
{
    LocalFx *s = (LocalFx *)calloc(1, sizeof(LocalFx));
    if (!s)
        return NULL;
    s->fx[0] = audio_fx_create();
    s->fx[1] = audio_fx_create();
    if (!s->fx[0] || !s->fx[1]) {
        audio_fx_destroy(s->fx[0]);
        audio_fx_destroy(s->fx[1]);
        free(s);
        return NULL;
    }
    atomic_init(&s->gain[0], 1.f);
    atomic_init(&s->gain[1], 1.f);
    atomic_init(&s->refs, 1);
    return s;
}

void mse_local_fx_destroy(void *h)
{
    if (h)
        local_fx_release((LocalFx *)h);
}

void mse_local_fx_set(void *h, const float *bands_db, float bass_db, float width, float preamp_db)
{
    LocalFx *s = (LocalFx *)h;
    if (!s)
        return;
    for (int i = 0; i < 2; i++) {
        audio_fx_set_eq(s->fx[i], bands_db);
        audio_fx_set_bass(s->fx[i], bass_db);
        audio_fx_set_virtualizer(s->fx[i], width);
        audio_fx_set_preamp(s->fx[i], preamp_db);
    }
}

void mse_local_fx_mix(void *h, float music, float vocals)
{
    LocalFx *s = (LocalFx *)h;
    if (!s)
        return;
    atomic_store(&s->gain[0], music);
    atomic_store(&s->gain[1], vocals);
}

/* [track]'s sound through equalizer [part]; nil when it can't be tapped. */
static AVMutableAudioMixInputParameters *tapped(LocalFx *s, AVAssetTrack *track, int part, int mixed)
{
    LocalTap *t = track ? (LocalTap *)calloc(1, sizeof(LocalTap)) : NULL;
    if (!t)
        return nil;
    t->shared = s;
    t->fx = s->fx[part];
    if (mixed) {
        t->gain = &s->gain[part];
        t->gain_now = atomic_load(t->gain);
    }
    atomic_fetch_add(&s->refs, 1);
    MTAudioProcessingTapCallbacks cb = {
        .version = kMTAudioProcessingTapCallbacksVersion_0,
        .clientInfo = t,
        .init = tap_init,
        .finalize = tap_finalize,
        .prepare = tap_prepare,
        .unprepare = tap_unprepare,
        .process = tap_process,
    };
    MTAudioProcessingTapRef tap = NULL;
    OSStatus err = MTAudioProcessingTapCreate(kCFAllocatorDefault, &cb, kMTAudioProcessingTapCreationFlag_PostEffects, &tap);
    if (err != noErr || !tap) {
        local_fx_release(s);
        free(t);
        return nil;
    }
    AVMutableAudioMixInputParameters *params = [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:track];
    params.audioTapProcessor = tap;
    CFRelease(tap);
    return params;
}

int mse_local_fx_attach(void *h, void *av_player_item, int parts)
{
    LocalFx *s = (LocalFx *)h;
    AVPlayerItem *item = (__bridge AVPlayerItem *)av_player_item;
    if (!s)
        return 0;
    NSMutableArray<AVAudioMixInputParameters *> *all = [NSMutableArray array];
    for (int part = 0; part < (parts ? 2 : 1); part++) {
        AVAssetTrack *track = parts ? [item.asset trackWithTrackID:part + 1]
                                    : [item.asset tracksWithMediaType:AVMediaTypeAudio].firstObject;
        AVMutableAudioMixInputParameters *params = tapped(s, track, part, parts);
        if (params)
            [all addObject:params];
    }
    if (all.count == 0)
        return 0;
    AVMutableAudioMix *mix = [AVMutableAudioMix audioMix];
    mix.inputParameters = all;
    item.audioMix = mix;
    return 1;
}
#endif
