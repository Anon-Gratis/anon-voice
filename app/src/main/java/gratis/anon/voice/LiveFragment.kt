package gratis.anon.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton

/**
 * LIVE mode — captures the mic, runs the active VoiceChanger mode, and plays
 * the processed audio straight back out. Routing can be AUTO (let Android
 * pick), PHONE (force built-in mic + speaker via MODE_NORMAL), or BLUETOOTH
 * (route both input and output through SCO on a paired headset).
 *
 * One worker thread reads from AudioRecord, mutates the buffer via the DSP,
 * and writes to AudioTrack in a tight loop. Latency is dominated by the
 * AudioTrack minimum-buffer size (~30-80 ms on most devices) plus the
 * DSP's STFT delay (~8 ms at 16 kHz). On a Bluetooth headset, add 50-150 ms
 * of SCO codec/transport latency on top.
 */
class LiveFragment : Fragment() {

    private lateinit var btnStart: MaterialButton
    private lateinit var status: TextView
    private lateinit var routeGroup: RadioGroup
    private lateinit var modeBar: ModeBar

    @Volatile private var running = false
    private var worker: Thread? = null
    private var router: AudioRouter? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?
    ): View = inflater.inflate(R.layout.fragment_live, container, false)

    override fun onViewCreated(v: View, saved: Bundle?) {
        btnStart = v.findViewById(R.id.btnStart)
        status = v.findViewById(R.id.status)
        routeGroup = v.findViewById(R.id.routeGroup)
        modeBar = v.findViewById(R.id.modeBar)

        when (VoicePrefs.route(requireContext())) {
            VoicePrefs.Route.AUTO -> v.findViewById<RadioButton>(R.id.routeAuto).isChecked = true
            VoicePrefs.Route.PHONE -> v.findViewById<RadioButton>(R.id.routePhone).isChecked = true
            VoicePrefs.Route.BLUETOOTH -> v.findViewById<RadioButton>(R.id.routeBt).isChecked = true
        }
        routeGroup.setOnCheckedChangeListener { _, id ->
            val r = when (id) {
                R.id.routePhone -> VoicePrefs.Route.PHONE
                R.id.routeBt -> VoicePrefs.Route.BLUETOOTH
                else -> VoicePrefs.Route.AUTO
            }
            VoicePrefs.setRoute(requireContext(), r)
        }

        btnStart.setOnClickListener { if (running) stop() else start() }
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
        val route = VoicePrefs.route(requireContext())
        if (route == VoicePrefs.Route.BLUETOOTH) {
            router = AudioRouter(requireContext())
            if (!router!!.isBluetoothHeadsetAvailable()) {
                Toast.makeText(requireContext(), R.string.bt_unavailable, Toast.LENGTH_SHORT).show()
                return
            }
            status.text = getString(R.string.bt_connecting)
            // Block briefly on a background thread to wait for SCO link.
            Thread {
                val ok = router!!.requestBluetoothSco()
                requireActivity().runOnUiThread {
                    if (ok) launchWorker(true) else {
                        Toast.makeText(requireContext(), R.string.bt_unavailable, Toast.LENGTH_SHORT).show()
                        router?.releaseBluetoothSco()
                        router = null
                    }
                }
            }.start()
        } else {
            launchWorker(false)
        }
    }

    private fun launchWorker(viaBluetooth: Boolean) {
        running = true
        btnStart.text = getString(R.string.live_stop)
        val routeLabel = when (VoicePrefs.route(requireContext())) {
            VoicePrefs.Route.AUTO -> "AUTO"
            VoicePrefs.Route.PHONE -> "PHONE"
            VoicePrefs.Route.BLUETOOTH -> "BLUETOOTH (SCO)"
        }
        status.text = getString(R.string.live_status_running) + "\n" +
                getString(R.string.live_status_routing, routeLabel)

        worker = Thread { runLoop(viaBluetooth) }.also { it.start() }
    }

    private fun stop() {
        running = false
        worker?.join(1500)
        worker = null
        router?.releaseBluetoothSco()
        router = null
        btnStart.text = getString(R.string.live_start)
        status.text = getString(R.string.live_status_idle)
    }

    /**
     * The capture/play loop. Runs on a dedicated thread, exits cleanly when
     * `running` is flipped to false.
     */
    private fun runLoop(viaBluetooth: Boolean) {
        val sampleRate = if (viaBluetooth) 16000 else 16000  // SCO is always 8/16k
        val channelIn = AudioFormat.CHANNEL_IN_MONO
        val channelOut = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minRec = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
        val minPlay = AudioTrack.getMinBufferSize(sampleRate, channelOut, encoding)
        if (minRec <= 0 || minPlay <= 0) return

        VoiceChanger.shared().sampleRate = sampleRate
        VoiceChanger.shared().reset()

        val audioSource = if (viaBluetooth) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                          else MediaRecorder.AudioSource.MIC
        val rec = try {
            AudioRecord(audioSource, sampleRate, channelIn, encoding, minRec * 2)
        } catch (t: Throwable) { return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        if (viaBluetooth) AudioAttributes.USAGE_VOICE_COMMUNICATION
                        else AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .build()
            )
            .setBufferSizeInBytes(minPlay * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        rec.startRecording()
        track.play()

        val frame = ShortArray(sampleRate / 100)   // 10 ms
        try {
            while (running) {
                val n = rec.read(frame, 0, frame.size)
                if (n > 0) {
                    VoiceChanger.shared().processInPlace(frame, n)
                    track.write(frame, 0, n)
                }
            }
        } finally {
            try { rec.stop() } catch (_: Throwable) {}
            try { track.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
        }
    }
}
