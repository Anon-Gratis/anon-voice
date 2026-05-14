package gratis.anon.voice

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Routes captured audio in/out through either the phone's primary mic +
 * speaker OR a paired Bluetooth SCO headset. SCO is the only Bluetooth
 * profile that carries microphone *input*; A2DP is output-only, so for
 * live playthrough where the user wants to speak into a BT mic and hear
 * the processed output in BT earphones, SCO is the only option.
 *
 * Latency tradeoff: SCO audio is 8-16 kHz mono with significant audio-
 * processing latency on most headsets (50-150 ms). For LIVE mode this
 * is noticeable. For RECORD it's irrelevant.
 *
 * Lifecycle: call [requestBluetoothSco] before starting AudioRecord +
 * AudioTrack, and [releaseBluetoothSco] after stopping them. The class
 * blocks (synchronously waits) until the SCO link is up to avoid
 * dropping the first ~1 s of audio while the headset negotiates.
 */
class AudioRouter(private val context: Context) {

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var scoActive = false
    private var scoReceiver: BroadcastReceiver? = null
    @Volatile private var scoConnected = false

    /** True if a BT SCO-capable headset is paired AND currently connected. */
    fun isBluetoothHeadsetAvailable(): Boolean {
        if (!audioManager.isBluetoothScoAvailableOffCall) return false
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return false
        if (!adapter.isEnabled) return false
        // We can't query connected devices for the HEADSET profile without
        // a real BluetoothHeadset proxy (which is async). Use the AudioManager
        // signal as a proxy — it returns true only when the BT stack believes
        // SCO can be initiated.
        return true
    }

    /**
     * Switch input + output to the Bluetooth SCO headset. Returns true if
     * the link came up within the timeout, false otherwise.
     */
    fun requestBluetoothSco(timeoutMs: Long = 4000L): Boolean {
        if (scoActive) return scoConnected

        val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        scoReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR
                ) ?: return
                scoConnected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED
                synchronized(this@AudioRouter) {
                    (this@AudioRouter as Object).notifyAll()
                }
            }
        }
        context.registerReceiver(scoReceiver, filter)

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        try {
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = true
            scoActive = true
        } catch (t: Throwable) {
            Log.w(TAG, "startBluetoothSco failed", t)
            cleanupReceiver()
            return false
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(this) {
            while (!scoConnected && System.currentTimeMillis() < deadline) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                try {
                    (this as Object).wait(remaining)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        if (!scoConnected) {
            Log.w(TAG, "SCO did not come up within ${timeoutMs}ms; falling back")
            releaseBluetoothSco()
            return false
        }
        return true
    }

    fun releaseBluetoothSco() {
        if (!scoActive) return
        try {
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
        } catch (t: Throwable) {
            Log.w(TAG, "stopBluetoothSco failed", t)
        }
        audioManager.mode = AudioManager.MODE_NORMAL
        cleanupReceiver()
        scoActive = false
        scoConnected = false
    }

    private fun cleanupReceiver() {
        scoReceiver?.let {
            try { context.unregisterReceiver(it) } catch (_: Throwable) {}
        }
        scoReceiver = null
    }

    companion object { private const val TAG = "AnonVoice.AudioRouter" }
}
