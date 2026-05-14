package gratis.anon.voice

import android.content.Context

/** Persists user-pickable settings: voice mode + audio route preference. */
object VoicePrefs {
    private const val NAME = "anon_voice"
    private const val KEY_MODE = "mode"
    private const val KEY_ROUTE = "route"

    enum class Route { AUTO, PHONE, BLUETOOTH }

    fun mode(ctx: Context): VoiceChanger.Mode {
        val s = sp(ctx).getString(KEY_MODE, VoiceChanger.Mode.OFF.name)!!
        return runCatching { VoiceChanger.Mode.valueOf(s) }
            .getOrDefault(VoiceChanger.Mode.OFF)
    }

    fun setMode(ctx: Context, m: VoiceChanger.Mode) =
        sp(ctx).edit().putString(KEY_MODE, m.name).apply()

    fun route(ctx: Context): Route {
        val s = sp(ctx).getString(KEY_ROUTE, Route.AUTO.name)!!
        return runCatching { Route.valueOf(s) }.getOrDefault(Route.AUTO)
    }

    fun setRoute(ctx: Context, r: Route) =
        sp(ctx).edit().putString(KEY_ROUTE, r.name).apply()

    /** Push the saved mode into the shared DSP. Call at app start. */
    fun applyMode(ctx: Context) {
        VoiceChanger.shared().mode = mode(ctx)
    }

    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}
