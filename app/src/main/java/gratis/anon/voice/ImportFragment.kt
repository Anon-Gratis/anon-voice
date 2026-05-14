package gratis.anon.voice

import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * IMPORT — pick a user-supplied audio file via SAF (Storage Access Framework),
 * decode any container Android natively supports (wav, m4a/aac, mp3, ogg/opus,
 * flac, …) into 16-bit PCM, run the voice changer over the stream, and write
 * out a sibling .wav in cacheDir/imports/ that the user can then share via
 * the standard share sheet.
 *
 * The decode is done with MediaExtractor + MediaCodec (async-mode), so all
 * format-specific work happens in Android's audio framework — we just consume
 * the PCM frames it emits.
 */
class ImportFragment : Fragment() {

    private lateinit var status: TextView
    private lateinit var btnPick: MaterialButton
    private lateinit var btnShare: MaterialButton
    private lateinit var modeBar: ModeBar
    private var lastOutput: File? = null

    private val pickAudio = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? -> if (uri != null) onPicked(uri) }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?
    ): View = inflater.inflate(R.layout.fragment_import, container, false)

    override fun onViewCreated(v: View, saved: Bundle?) {
        status = v.findViewById(R.id.status)
        btnPick = v.findViewById(R.id.btnPick)
        btnShare = v.findViewById(R.id.btnShare)
        modeBar = v.findViewById(R.id.modeBar)
        btnPick.setOnClickListener {
            pickAudio.launch(arrayOf("audio/*"))
        }
        btnShare.setOnClickListener { shareLast() }
    }

    override fun onResume() {
        super.onResume()
        if (::modeBar.isInitialized) modeBar.refresh()
    }

    private fun onPicked(uri: Uri) {
        val displayName = queryDisplayName(uri) ?: "audio"
        status.text = getString(R.string.import_status_decoding, displayName)
        btnShare.visibility = View.GONE
        Thread { decodeAndProcess(uri, displayName) }.start()
    }

    private fun queryDisplayName(uri: Uri): String? {
        val c = requireContext().contentResolver.query(uri, null, null, null, null) ?: return null
        c.use {
            if (!it.moveToFirst()) return null
            val idx = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx < 0) return null
            return it.getString(idx)
        }
    }

    private fun decodeAndProcess(uri: Uri, displayName: String) {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outDir = File(requireContext().cacheDir, "imports").apply { mkdirs() }
        val outFile = File(outDir, "anon-voice-import-$ts.wav")

        var pfd: android.os.ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            pfd = requireContext().contentResolver.openFileDescriptor(uri, "r") ?: run {
                report(getString(R.string.import_status_idle)); return
            }
            extractor = MediaExtractor().apply { setDataSource(pfd.fileDescriptor) }

            var trackIdx = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    inputFormat = fmt
                    break
                }
            }
            if (trackIdx < 0 || inputFormat == null) {
                report("No audio track found."); return
            }
            extractor.selectTrack(trackIdx)

            val srcRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            VoiceChanger.shared().sampleRate = srcRate
            VoiceChanger.shared().reset()

            WavWriter(outFile, srcRate).use { wav ->
                val info = MediaCodec.BufferInfo()
                var sawInputEOS = false
                var sawOutputEOS = false
                while (!sawOutputEOS) {
                    if (!sawInputEOS) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)!!
                            val sz = extractor.readSampleData(buf, 0)
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEOS = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz,
                                    extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        // Downmix to mono if needed, then convert to short[].
                        val sampleCount = info.size / 2
                        val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val rawShorts = ShortArray(sampleCount)
                        sb.get(rawShorts)
                        val mono: ShortArray = if (srcChannels == 1) rawShorts
                            else downmixToMono(rawShorts, srcChannels)
                        VoiceChanger.shared().processInPlace(mono, mono.size)
                        wav.writeShorts(mono, mono.size)
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            sawOutputEOS = true
                        }
                    }
                }
            }
            lastOutput = outFile
            report(getString(R.string.import_status_saved, outFile.name), showShare = true)
        } catch (t: Throwable) {
            report("Failed: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }

    private fun downmixToMono(interleaved: ShortArray, channels: Int): ShortArray {
        val frames = interleaved.size / channels
        val out = ShortArray(frames)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += interleaved[i * channels + c]
            out[i] = (sum / channels).toShort()
        }
        return out
    }

    private fun report(text: String, showShare: Boolean = false) {
        requireActivity().runOnUiThread {
            status.text = text
            btnShare.visibility = if (showShare) View.VISIBLE else View.GONE
        }
    }

    private fun shareLast() {
        val f = lastOutput ?: return
        val uri: Uri = FileProvider.getUriForFile(
            requireContext(),
            requireContext().packageName + ".fileprovider",
            f
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share anonymized audio"))
    }
}
