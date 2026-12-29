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
    AudioFx *fx;
} LocalFx;

/* One item's tap: the format its samples come in. */
typedef struct {
    LocalFx *shared;
    int channels;
    int interleaved;
    int usable;
} LocalTap;

static void local_fx_release(LocalFx *s)
{
    if (atomic_fetch_sub(&s->refs, 1) == 1) {
        audio_fx_destroy(s->fx);
        free(s);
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
        audio_fx_reset(t->shared->fx);
        audio_fx_set_rate(t->shared->fx, (int)(f->mSampleRate + 0.5));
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
    if (t->channels == 1) {
        audio_fx_color_f32(t->shared->fx, (float *)io->mBuffers[0].mData, NULL, 1, (int)*frames_out);
    } else if (t->interleaved) {
        float *s = (float *)io->mBuffers[0].mData;
        audio_fx_color_f32(t->shared->fx, s, s + 1, 2, (int)*frames_out);
    } else if (io->mNumberBuffers >= 2 && io->mBuffers[1].mData) {
        audio_fx_color_f32(t->shared->fx, (float *)io->mBuffers[0].mData, (float *)io->mBuffers[1].mData, 1,
                           (int)*frames_out);
    }
}

void *mse_local_fx_create(void)
{
    LocalFx *s = (LocalFx *)calloc(1, sizeof(LocalFx));
    if (!s)
        return NULL;
    s->fx = audio_fx_create();
    if (!s->fx) {
        free(s);
        return NULL;
    }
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
    audio_fx_set_eq(s->fx, bands_db);
    audio_fx_set_bass(s->fx, bass_db);
    audio_fx_set_virtualizer(s->fx, width);
    audio_fx_set_preamp(s->fx, preamp_db);
}

int mse_local_fx_attach(void *h, void *av_player_item)
{
    LocalFx *s = (LocalFx *)h;
    AVPlayerItem *item = (__bridge AVPlayerItem *)av_player_item;
    AVAssetTrack *track = [item.asset tracksWithMediaType:AVMediaTypeAudio].firstObject;
    if (!s || !track)
        return 0;
    LocalTap *t = (LocalTap *)calloc(1, sizeof(LocalTap));
    if (!t)
        return 0;
    t->shared = s;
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
        return 0;
    }
    AVMutableAudioMixInputParameters *params = [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:track];
    params.audioTapProcessor = tap;
    CFRelease(tap);
    AVMutableAudioMix *mix = [AVMutableAudioMix audioMix];
    mix.inputParameters = @[ params ];
    item.audioMix = mix;
    return 1;
}
#endif
