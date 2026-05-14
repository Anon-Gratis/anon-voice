package gratis.anon.voice

import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordFragment : Fragment() {

    private lateinit var btnRecord: MaterialButton
    private lateinit var btnShare: MaterialButton
    private lateinit var status: TextView
    private lateinit var modeBar: ModeBar

    @Volatile private var running = false
    private var worker: Thread? = null
    private var lastFile: File? = null
    private var startedAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (running) {
                val secs = ((System.currentTimeMillis() - startedAt) / 1000).toInt()
                status.text = getString(R.string.record_status_running, secs)
                mainHandler.postDelayed(this, 500)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?
    ): View = inflater.inflate(R.layout.fragment_record, container, false)

    override fun onViewCreated(v: View, saved: Bundle?) {
        btnRecord = v.findViewById(R.id.btnRecord)
        btnShare = v.findViewById(R.id.btnShare)
        status = v.findViewById(R.id.status)
        modeBar = v.findViewById(R.id.modeBar)

        btnRecord.setOnClickListener { if (running) stop() else start() }
        btnShare.setOnClickListener { shareLast() }
    }

    override fun onResume() {
        super.onResume()
        if (::modeBar.isInitialized) modeBar.refresh()
    }

    override fun onPause() {
        super.onPause()
        if (running) stop()
    }

    private fun start() {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outDir = File(requireContext().cacheDir, "voicememos").apply { mkdirs() }
        val outFile = File(outDir, "anon-voice-$ts.wav")
        lastFile = outFile

        running = true
        startedAt = System.currentTimeMillis()
        btnRecord.text = getString(R.string.record_stop)
        btnShare.visibility = View.GONE
        mainHandler.post(tickRunnable)

        worker = Thread { runLoop(outFile) }.also { it.start() }
    }

    private fun stop() {
        running = false
        worker?.join(1500)
        worker = null
        mainHandler.removeCallbacks(tickRunnable)
        btnRecord.text = getString(R.string.record_start)
        lastFile?.let {
            status.text = getString(R.string.record_status_saved, it.name)
            btnShare.visibility = View.VISIBLE
        }
    }

    private fun runLoop(outFile: File) {
        val sampleRate = 16000
        val channelIn = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
        if (minBuf <= 0) return

        VoiceChanger.shared().sampleRate = sampleRate
        VoiceChanger.shared().reset()

        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelIn, encoding, minBuf * 2)
        } catch (t: Throwable) { return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return }

        rec.startRecording()
        WavWriter(outFile, sampleRate).use { wav ->
            val frame = ShortArray(sampleRate / 100)
            while (running) {
                val n = rec.read(frame, 0, frame.size)
                if (n > 0) {
                    VoiceChanger.shared().processInPlace(frame, n)
                    wav.writeShorts(frame, n)
                }
            }
        }
        try { rec.stop() } catch (_: Throwable) {}
        rec.release()
    }

    private fun shareLast() {
        val f = lastFile ?: return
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
        startActivity(Intent.createChooser(intent, "Share voice memo"))
    }
}
