package aasmaan.player

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Every setting in one place. SharedPreferences: small, synchronous, survives process death. */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("mux", Context.MODE_PRIVATE)

    var muxUrl: String
        get() = sp.getString("muxUrl", "") ?: ""
        set(v) = sp.edit { putString("muxUrl", v.trim().trimEnd('/')) }

    /**
     * HTTP Basic auth in front of the server (a reverse proxy when it is
     * reached over the Internet). Blank user = none. Kept in app-private
     * preferences; nothing else on the phone can read them.
     */
    var authUser: String
        get() = sp.getString("authUser", "") ?: ""
        set(v) = sp.edit { putString("authUser", v) }

    var authPass: String
        get() = sp.getString("authPass", "") ?: ""
        set(v) = sp.edit { putString("authPass", v) }

    val hasAuth: Boolean get() = authUser.isNotBlank()

    /** A persisted SAF tree URI, or null for the app's own external files folder. */
    var downloadTree: String?
        get() = sp.getString("downloadTree", null)
        set(v) = sp.edit { putString("downloadTree", v) }

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifiOnly", true)
        set(v) = sp.edit { putBoolean("wifiOnly", v) }

    /** builtin | external | web */
    var defaultPlayer: String
        get() = sp.getString("defaultPlayer", "builtin") ?: "builtin"
        set(v) = sp.edit { putString("defaultPlayer", v) }

    /**
     * Where video comes from: "auto" = straight from the source when the
     * server is reached by an Internet address, through it on the LAN;
     * "server" = always through the server; "direct" = direct whenever offered.
     */
    /** "app" plays YouTube videos in the built-in player; "youtube" opens the YouTube app. */
    var youtubeMode: String
        get() = sp.getString("youtubeMode", "app") ?: "app"
        set(v) = sp.edit { putString("youtubeMode", v) }

    var routeMode: String
        get() = sp.getString("routeMode", "auto") ?: "auto"
        set(v) = sp.edit { putString("routeMode", v) }

    // ---- player -------------------------------------------------------------

    var seekStepSec: Int
        get() = sp.getInt("seekStep", 10)
        set(v) = sp.edit { putInt("seekStep", v) }

    var subtitleScale: Float
        get() = sp.getFloat("subScale", 1f)
        set(v) = sp.edit { putFloat("subScale", v) }

    var subtitleBackground: Boolean
        get() = sp.getBoolean("subBg", false)
        set(v) = sp.edit { putBoolean("subBg", v) }

    var subtitleBottom: Float
        get() = sp.getFloat("subBottom", 0.08f)
        set(v) = sp.edit { putFloat("subBottom", v) }

    var preferredAudioLang: String
        get() = sp.getString("audioLang", "") ?: ""
        set(v) = sp.edit { putString("audioLang", v) }

    var preferredSubLang: String
        get() = sp.getString("subLang", "") ?: ""
        set(v) = sp.edit { putString("subLang", v) }

    var backgroundPlay: Boolean
        get() = sp.getBoolean("bgPlay", false)
        set(v) = sp.edit { putBoolean("bgPlay", v) }

    var autoPip: Boolean
        get() = sp.getBoolean("autoPip", true)
        set(v) = sp.edit { putBoolean("autoPip", v) }

    var gestureBrightness: Boolean
        get() = sp.getBoolean("gBright", true)
        set(v) = sp.edit { putBoolean("gBright", v) }

    var gestureVolume: Boolean
        get() = sp.getBoolean("gVol", true)
        set(v) = sp.edit { putBoolean("gVol", v) }

    var gestureSeek: Boolean
        get() = sp.getBoolean("gSeek", true)
        set(v) = sp.edit { putBoolean("gSeek", v) }

    /** Software audio (ffmpeg) for AC3/DTS/TrueHD when the phone has no decoder. */
    var ffmpegAudio: Boolean
        get() = sp.getBoolean("ffmpegAudio", true)
        set(v) = sp.edit { putBoolean("ffmpegAudio", v) }

    var lastBrightness: Float
        get() = sp.getFloat("brightness", -1f)
        set(v) = sp.edit { putFloat("brightness", v) }

    // ---- small JSON blobs ----------------------------------------------------

    fun getBlob(name: String): String? = sp.getString("blob.$name", null)
    fun putBlob(name: String, value: String?) = sp.edit { putString("blob.$name", value) }
}
