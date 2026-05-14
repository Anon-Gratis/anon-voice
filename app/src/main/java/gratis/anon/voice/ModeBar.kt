package gratis.anon.voice

import android.app.AlertDialog
import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton

/**
 * Top-of-fragment mode selector. Big, unmissable, on every tab. Tapping the
 * button opens the mode picker and updates the live status line so the user
 * can confirm the DSP is actually engaged.
 */
class ModeBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private val button: MaterialButton
    private val status: TextView

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.view_mode_bar, this, true)
        button = findViewById(R.id.modeButton)
        status = findViewById(R.id.modeStatus)
        button.setOnClickListener { pickMode() }
        refresh()
    }

    /** Re-read the current mode and update both the button label + status. */
    fun refresh() {
        val mode = VoicePrefs.mode(context)
        button.text = "[ VOICE MODE: ${mode.name} ]"
        status.text = when (mode) {
            VoiceChanger.Mode.OFF ->
                "DSP: PASS-THROUGH (tap above to enable distortion)"
            VoiceChanger.Mode.ROBOT ->
                "DSP: ROBOT — random-phase + ring-mod"
            VoiceChanger.Mode.MASK ->
                "DSP: MASK — envelope flat + random-phase"
            VoiceChanger.Mode.ANONYMOUS ->
                "DSP: ANONYMOUS — channel vocoder + tremolo"
        }
    }

    private fun pickMode() {
        val labels = arrayOf(
            context.getString(R.string.voice_mode_off),
            context.getString(R.string.voice_mode_robot),
            context.getString(R.string.voice_mode_mask),
            context.getString(R.string.voice_mode_anonymous)
        )
        val modes = arrayOf(
            VoiceChanger.Mode.OFF,
            VoiceChanger.Mode.ROBOT,
            VoiceChanger.Mode.MASK,
            VoiceChanger.Mode.ANONYMOUS
        )
        val currentIdx = modes.indexOf(VoicePrefs.mode(context))
        AlertDialog.Builder(context)
            .setTitle(R.string.voice_mode)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                VoicePrefs.setMode(context, modes[which])
                VoiceChanger.shared().mode = modes[which]
                refresh()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
