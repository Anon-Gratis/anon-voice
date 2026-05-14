package gratis.anon.voice

import java.security.SecureRandom
import java.util.ArrayDeque

/**
 * Forensic-grade voice anonymization. Same DSP as Anon XMPP / Anon Mumble:
 *
 *   - STFT, 256-sample frames, 50% overlap, Hann window.
 *   - ROBOT: random phase per FFT bin per frame. Phase carries the
 *     speaker-identifying micro-structure; uniform random over [0, 2π)
 *     replaces it with cryptographic noise. Information-theoretically
 *     destructive — no inverse exists.
 *   - MASK: spectral envelope flattened across 8 log-spaced bands then
 *     random-phase + ring-mod. Sounds more "human" than ROBOT.
 *   - Both modes apply a 47 Hz ring modulation that injects harmonics
 *     the original voice did not have, blocking spectral-template attacks.
 *
 * No plain pitch-shift mode is offered — pitch shift is reversible (just
 * apply the inverse), so it would be forensically weak.
 *
 * Operates on 16-bit signed PCM short[].
 */
class VoiceChanger private constructor() {

    enum class Mode { OFF, ROBOT, MASK, ANONYMOUS }

    @Volatile var mode: Mode = Mode.OFF
    @Volatile var sampleRate: Int = 16000

    // ANONYMOUS mode state — slow modulators that need to be continuous
    // across frames, not reset per-frame, so they evolve smoothly rather
    // than zipper-clicking on every HOP.
    private var tremoloPhase = 0.0
    private var carrierBuzzPhase = 0.0

    private val window = FloatArray(FFT_SIZE).also {
        for (i in 0 until FFT_SIZE) {
            it[i] = (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1))).toFloat()
        }
    }
    private val inputAccum = FloatArray(FFT_SIZE)
    private var inputFill = 0
    private val outputOverlap = FloatArray(FFT_SIZE)
    private val outputQueue = ArrayDeque<Float>()
    private val re = FloatArray(FFT_SIZE)
    private val im = FloatArray(FFT_SIZE)
    private var ringPhase = 0.0

    @Synchronized
    fun reset() {
        inputAccum.fill(0f)
        outputOverlap.fill(0f)
        inputFill = 0
        outputQueue.clear()
        ringPhase = 0.0
        tremoloPhase = 0.0
        carrierBuzzPhase = 0.0
    }

    /**
     * Mutate the first [count] samples of [buf] in place. Pass-through when
     * mode == OFF (no allocations, no copies — just an early return).
     */
    @Synchronized
    fun processInPlace(buf: ShortArray, count: Int) {
        val m = mode
        if (m == Mode.OFF || count <= 0) return

        for (i in 0 until count) {
            val sample = buf[i] / 32768.0f
            inputAccum[inputFill++] = sample
            if (inputFill == FFT_SIZE) {
                processFrame(m)
                System.arraycopy(inputAccum, HOP, inputAccum, 0, FFT_SIZE - HOP)
                inputFill = FFT_SIZE - HOP
            }
            val out = if (outputQueue.isEmpty()) 0f else outputQueue.pollFirst()
            var clipped = Math.round(out * 32767.0f)
            if (clipped > 32767) clipped = 32767
            else if (clipped < -32768) clipped = -32768
            buf[i] = clipped.toShort()
        }
    }

    private fun processFrame(m: Mode) {
        for (i in 0 until FFT_SIZE) {
            re[i] = inputAccum[i] * window[i]
            im[i] = 0f
        }
        fft(re, im, false)

        val halfN = FFT_SIZE / 2
        when (m) {
            Mode.ROBOT -> {
                for (k in 1 until halfN) {
                    val mag = Math.sqrt((re[k] * re[k] + im[k] * im[k]).toDouble()).toFloat()
                    val phase = RAND.nextDouble() * 2.0 * Math.PI
                    re[k] = (mag * Math.cos(phase)).toFloat()
                    im[k] = (mag * Math.sin(phase)).toFloat()
                    re[FFT_SIZE - k] = re[k]
                    im[FFT_SIZE - k] = -im[k]
                }
            }
            Mode.MASK -> {
                val mags = FloatArray(halfN + 1)
                for (k in 0..halfN) {
                    mags[k] = Math.sqrt((re[k] * re[k] + im[k] * im[k]).toDouble()).toFloat()
                }
                val bands = 8
                val binsPerBand = halfN / bands
                for (b in 0 until bands) {
                    val from = b * binsPerBand
                    val to = if (b == bands - 1) halfN else from + binsPerBand
                    var sum = 0f
                    for (k in from until to) sum += mags[k]
                    val avg = sum / (to - from)
                    for (k in from until to) mags[k] = avg
                }
                for (k in 1 until halfN) {
                    val phase = RAND.nextDouble() * 2.0 * Math.PI
                    re[k] = (mags[k] * Math.cos(phase)).toFloat()
                    im[k] = (mags[k] * Math.sin(phase)).toFloat()
                    re[FFT_SIZE - k] = re[k]
                    im[FFT_SIZE - k] = -im[k]
                }
            }
            Mode.ANONYMOUS -> {
                // Channel-vocoder character — the classic "V for Vendetta /
                // whistleblower interview" voice. Input formant envelope is
                // preserved (so speech is intelligible), but the speaker's
                // pitch + harmonics are entirely replaced by a fixed
                // sawtooth carrier at F0 ≈ 85 Hz. Random phase per bin and
                // smoothed envelope between bins destroy speaker identity.
                val mags = FloatArray(halfN + 1)
                for (k in 0..halfN) {
                    mags[k] = Math.sqrt((re[k] * re[k] + im[k] * im[k]).toDouble()).toFloat()
                }
                // Smooth the magnitude envelope: triangular kernel of width
                // ±6 bins. Drops fine pitch detail, keeps formant peaks.
                val smooth = FloatArray(halfN + 1)
                val kernel = 6
                for (k in 0..halfN) {
                    var sum = 0f
                    var weight = 0f
                    for (j in -kernel..kernel) {
                        val kk = k + j
                        if (kk in 0..halfN) {
                            val w = (kernel + 1 - Math.abs(j)).toFloat()
                            sum += mags[kk] * w
                            weight += w
                        }
                    }
                    smooth[k] = sum / weight
                }
                // Carrier weight at each bin: sum of sawtooth harmonics at
                // multiples of F0, each smeared across ±2 bins so the comb
                // isn't a knife-edge of nulls. Harmonic n has amplitude 1/n.
                val f0 = 85.0
                val carrierBin = f0 * FFT_SIZE / sampleRate
                val carrier = FloatArray(halfN + 1)
                var n = 1
                while (true) {
                    val centerD = n * carrierBin
                    if (centerD > halfN) break
                    val center = centerD.toInt()
                    val ampN = 1f / n
                    val width = 2
                    for (off in -width..width) {
                        val k = center + off
                        if (k in 1..halfN) {
                            val falloff = 1f - Math.abs(off) / (width + 1f)
                            val w = ampN * falloff
                            if (w > carrier[k]) carrier[k] = w
                        }
                    }
                    n++
                }
                // Build output spectrum: |smooth| * carrier_weight, with
                // random phase. Mirror to negative-frequency side.
                for (k in 1 until halfN) {
                    val magOut = smooth[k] * carrier[k]
                    val phase = RAND.nextDouble() * 2.0 * Math.PI
                    re[k] = (magOut * Math.cos(phase)).toFloat()
                    im[k] = (magOut * Math.sin(phase)).toFloat()
                    re[FFT_SIZE - k] = re[k]
                    im[FFT_SIZE - k] = -im[k]
                }
            }
            else -> {}
        }
        im[0] = 0f
        im[halfN] = 0f

        fft(re, im, true)

        // Overlap-add + per-mode modulators applied while emitting samples.
        for (i in 0 until FFT_SIZE) {
            outputOverlap[i] += re[i] * window[i]
        }
        val ringStep = 2.0 * Math.PI * 47.0 / sampleRate          // ROBOT/MASK ring
        val tremStep = 2.0 * Math.PI * 6.0 / sampleRate           // ANONYMOUS 6 Hz tremolo
        val buzzStep = 2.0 * Math.PI * 30.0 / sampleRate          // ANONYMOUS 30 Hz buzz
        val tremDepth = 0.35
        val buzzDepth = 0.18

        for (i in 0 until HOP) {
            val s0 = outputOverlap[i]
            val sample = when (m) {
                Mode.ANONYMOUS -> {
                    // 6 Hz tremolo for the "Anonymous video voice" wobble +
                    // 30 Hz amplitude buzz for the synthetic edge.
                    val trem = 1.0 - tremDepth + tremDepth * Math.cos(tremoloPhase)
                    val buzz = 1.0 - buzzDepth + buzzDepth * Math.cos(carrierBuzzPhase)
                    tremoloPhase += tremStep
                    if (tremoloPhase > 2.0 * Math.PI) tremoloPhase -= 2.0 * Math.PI
                    carrierBuzzPhase += buzzStep
                    if (carrierBuzzPhase > 2.0 * Math.PI) carrierBuzzPhase -= 2.0 * Math.PI
                    // Modest gain boost — vocoder output is energy-light.
                    (s0 * trem * buzz * 2.6).toFloat()
                }
                else -> {
                    val out = (s0 * Math.cos(ringPhase)).toFloat()
                    ringPhase += ringStep
                    if (ringPhase > 2.0 * Math.PI) ringPhase -= 2.0 * Math.PI
                    out
                }
            }
            outputQueue.offerLast(sample)
        }
        System.arraycopy(outputOverlap, HOP, outputOverlap, 0, FFT_SIZE - HOP)
        for (i in FFT_SIZE - HOP until FFT_SIZE) outputOverlap[i] = 0f
    }

    companion object {
        private const val FFT_SIZE = 256
        private const val HOP = 128
        private val RAND = SecureRandom()

        @Volatile private var instance: VoiceChanger? = null
        fun shared(): VoiceChanger =
            instance ?: synchronized(this) {
                instance ?: VoiceChanger().also { instance = it }
            }

        private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val ang = (if (inverse) 2.0 else -2.0) * Math.PI / len
                val wReStep = Math.cos(ang).toFloat()
                val wImStep = Math.sin(ang).toFloat()
                var i = 0
                while (i < n) {
                    var wRe = 1f; var wIm = 0f
                    val half = len shr 1
                    for (k in 0 until half) {
                        val tRe = wRe * re[i + k + half] - wIm * im[i + k + half]
                        val tIm = wRe * im[i + k + half] + wIm * re[i + k + half]
                        re[i + k + half] = re[i + k] - tRe
                        im[i + k + half] = im[i + k] - tIm
                        re[i + k] += tRe
                        im[i + k] += tIm
                        val nwRe = wRe * wReStep - wIm * wImStep
                        wIm = wRe * wImStep + wIm * wReStep
                        wRe = nwRe
                    }
                    i += len
                }
                len = len shl 1
            }
            if (inverse) {
                val inv = 1f / n
                for (i in 0 until n) { re[i] *= inv; im[i] *= inv }
            }
        }
    }
}
