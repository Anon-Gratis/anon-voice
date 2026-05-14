package gratis.anon.voice

import android.app.Application

class AnonVoiceApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Push the saved voice mode onto the DSP singleton so the very first
        // captured frame is processed without the user touching settings.
        VoicePrefs.applyMode(this)
    }
}
