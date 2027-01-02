package io.mahlune.ui.vocals

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A song's sound as 44.1 kHz stereo, left and right in turn. */
interface SongReader {
    /** About how many frames there are, for the progress only; 0 when unknown. */
    val frames: Long

    /** Fills [out] with up to [count] frames; fewer only at the end, 0 after it. */
    fun read(out: FloatArray, count: Int): Int
    fun close()
}

/** Takes 44.1 kHz stereo sound, left and right in turn. */
interface SongWriter {
    fun write(sound: FloatArray, count: Int)

    /** Finishes the file; the song is incomplete without it. */
    fun close()
}

/**
 * The network that finds the voice in a piece of a song. Both arrays hold [VocalSplitter.PLANES] planes (left real, left
 * imaginary, right real, right imaginary) of [VocalSplitter.BINS] rows with [VocalSplitter.FRAMES] values each.
 */
fun interface VoiceModel {
    fun voice(song: FloatArray, voice: FloatArray)
}

/**
 * Splits a song into its voice and its music, piece by piece, so a long song takes no more memory than a short one. The
 * music is the song less the voice: the two together are the song again.
 */
class VocalSplitter(private val model: VoiceModel) {
    private val fft = Fft()
    private val window = FloatArray(SIZE) { (0.5 - 0.5 * cos(2 * PI * it / SIZE)).toFloat() }
    private val left = FloatArray(PIECE)
    private val right = FloatArray(PIECE)
    private val spectrum = FloatArray(PLANES * BINS * FRAMES)
    private val voice = FloatArray(PLANES * BINS * FRAMES)
    private val re = FloatArray(SIZE)
    private val im = FloatArray(SIZE)
    private val outLeft = FloatArray(PIECE + SIZE)
    private val outRight = FloatArray(PIECE + SIZE)

    /** What the overlapping windows add up to at each frame. */
    private val weight = FloatArray(PIECE + SIZE).also { sum ->
        for (f in 0 until FRAMES) for (i in 0 until SIZE) sum[f * HOP + i] += window[i] * window[i]
    }

    /** [goOn] is asked between pieces; when it says no, the split ends there. True when the whole song was split. */
    fun split(song: SongReader, music: SongWriter, vocals: SongWriter, onProgress: (Float) -> Unit, goOn: () -> Boolean): Boolean {
        val read = FloatArray(STEP * 2)
        val musicOut = FloatArray(STEP * 2)
        val voiceOut = FloatArray(STEP * 2)
        left.fill(0f)
        right.fill(0f)
        // The frames from EDGE on are the song's; a piece's edges are only there for its middle to sound right.
        var known = fill(song, read, EDGE, PIECE - EDGE)
        var ended = known < PIECE - EDGE
        var done = 0L
        while (known > 0) {
            if (!goOn()) return false
            findVoice()
            val count = min(STEP, known)
            for (i in 0 until count) {
                val at = EDGE + i
                val l = outLeft[EDGE + at] / weight[EDGE + at]
                val r = outRight[EDGE + at] / weight[EDGE + at]
                voiceOut[2 * i] = l.coerceIn(-1f, 1f)
                voiceOut[2 * i + 1] = r.coerceIn(-1f, 1f)
                musicOut[2 * i] = (left[at] - l).coerceIn(-1f, 1f)
                musicOut[2 * i + 1] = (right[at] - r).coerceIn(-1f, 1f)
            }
            vocals.write(voiceOut, count)
            music.write(musicOut, count)
            done += count
            if (song.frames > 0) onProgress((done.toFloat() / song.frames).coerceAtMost(1f))
            left.copyInto(left, 0, STEP, PIECE)
            right.copyInto(right, 0, STEP, PIECE)
            left.fill(0f, PIECE - STEP, PIECE)
            right.fill(0f, PIECE - STEP, PIECE)
            known -= count
            if (!ended) {
                val more = fill(song, read, PIECE - STEP, STEP)
                known += more
                ended = more < STEP
            }
        }
        return true
    }

    /** Reads [count] frames to [at]; returns how many there were. */
    private fun fill(song: SongReader, buffer: FloatArray, at: Int, count: Int): Int {
        var got = 0
        while (got < count) {
            val n = song.read(buffer, min(count - got, buffer.size / 2))
            if (n <= 0) break
            for (i in 0 until n) {
                left[at + got + i] = buffer[2 * i]
                right[at + got + i] = buffer[2 * i + 1]
            }
            got += n
        }
        return got
    }

    /** The voice of the piece in [left] and [right], into [outLeft] and [outRight], which start EDGE frames before it. */
    private fun findVoice() {
        for (f in 0 until FRAMES) {
            val from = f * HOP - EDGE
            for (i in 0 until SIZE) {
                val at = mirrored(from + i)
                re[i] = left[at] * window[i]
                im[i] = right[at] * window[i]
            }
            fft.forward(re, im)
            // Left and right went through as one: the two halves of the result tell them apart.
            for (k in 0 until BINS) {
                val m = if (k == 0) 0 else SIZE - k
                spectrum[at(0, k, f)] = (re[k] + re[m]) / 2
                spectrum[at(1, k, f)] = (im[k] - im[m]) / 2
                spectrum[at(2, k, f)] = (im[k] + im[m]) / 2
                spectrum[at(3, k, f)] = (re[m] - re[k]) / 2
            }
        }
        model.voice(spectrum, voice)
        outLeft.fill(0f)
        outRight.fill(0f)
        for (f in 0 until FRAMES) {
            re[BINS] = 0f
            im[BINS] = 0f
            re[0] = voice[at(0, 0, f)]
            im[0] = voice[at(2, 0, f)]
            for (k in 1 until BINS) {
                val lr = voice[at(0, k, f)]
                val li = voice[at(1, k, f)]
                val rr = voice[at(2, k, f)]
                val ri = voice[at(3, k, f)]
                re[k] = lr - ri
                im[k] = li + rr
                re[SIZE - k] = lr + ri
                im[SIZE - k] = rr - li
            }
            fft.inverse(re, im)
            for (i in 0 until SIZE) {
                outLeft[f * HOP + i] += re[i] * window[i]
                outRight[f * HOP + i] += im[i] * window[i]
            }
        }
    }

    companion object {
        const val PLANES = 4
        const val BINS = 3072
        const val FRAMES = 256
        const val RATE = 44_100
        private const val SIZE = BINS * 2
        private const val HOP = 1024
        private const val EDGE = SIZE / 2
        private const val PIECE = HOP * (FRAMES - 1)
        private const val STEP = PIECE - 2 * EDGE

        internal fun at(plane: Int, bin: Int, frame: Int) = (plane * BINS + bin) * FRAMES + frame

        private fun mirrored(i: Int): Int = if (i < 0) -i else if (i >= PIECE) 2 * (PIECE - 1) - i else i
    }
}

/** The Fourier transform of 6144 complex values: three of 2048 each, put together. */
internal class Fft {
    private val third = N / 3
    private val cosines = FloatArray(N) { cos(2 * PI * it / N).toFloat() }
    private val sines = FloatArray(N) { (-sin(2 * PI * it / N)).toFloat() }
    private val order = IntArray(third).also { order ->
        var bits = 0
        while (1 shl bits < third) bits++
        for (i in 0 until third) {
            var r = 0
            for (b in 0 until bits) if (i and (1 shl b) != 0) r = r or (1 shl (bits - 1 - b))
            order[i] = r
        }
    }
    private val partRe = Array(3) { FloatArray(third) }
    private val partIm = Array(3) { FloatArray(third) }

    fun forward(re: FloatArray, im: FloatArray) {
        for (p in 0 until 3) {
            val r = partRe[p]
            val i = partIm[p]
            for (n in 0 until third) {
                val to = order[n]
                r[to] = re[3 * n + p]
                i[to] = im[3 * n + p]
            }
            powerOfTwo(r, i)
        }
        for (k in 0 until third) {
            val c1 = cosines[k]
            val s1 = sines[k]
            val c2 = cosines[2 * k]
            val s2 = sines[2 * k]
            val ar = partRe[0][k]
            val ai = partIm[0][k]
            val br = partRe[1][k] * c1 - partIm[1][k] * s1
            val bi = partRe[1][k] * s1 + partIm[1][k] * c1
            val cr = partRe[2][k] * c2 - partIm[2][k] * s2
            val ci = partRe[2][k] * s2 + partIm[2][k] * c2
            val sumR = br + cr
            val sumI = bi + ci
            val turnR = HALF_ROOT3 * (bi - ci)
            val turnI = -HALF_ROOT3 * (br - cr)
            re[k] = ar + sumR
            im[k] = ai + sumI
            re[k + third] = ar - sumR / 2 + turnR
            im[k + third] = ai - sumI / 2 + turnI
            re[k + 2 * third] = ar - sumR / 2 - turnR
            im[k + 2 * third] = ai - sumI / 2 - turnI
        }
    }

    fun inverse(re: FloatArray, im: FloatArray) {
        forward(im, re)
        for (i in 0 until N) {
            re[i] /= N
            im[i] /= N
        }
    }

    private fun powerOfTwo(re: FloatArray, im: FloatArray) {
        var half = 1
        while (half < third) {
            val turn = N / (2 * half)
            var start = 0
            while (start < third) {
                for (k in 0 until half) {
                    val c = cosines[k * turn]
                    val s = sines[k * turn]
                    val a = start + k
                    val b = a + half
                    val r = re[b] * c - im[b] * s
                    val i = re[b] * s + im[b] * c
                    re[b] = re[a] - r
                    im[b] = im[a] - i
                    re[a] += r
                    im[a] += i
                }
                start += 2 * half
            }
            half *= 2
        }
    }

    companion object {
        const val N = 6144
        private const val HALF_ROOT3 = 0.8660254f
    }
}
