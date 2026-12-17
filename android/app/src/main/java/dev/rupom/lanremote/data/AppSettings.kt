package dev.rupom.lanremote.data

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate

/** User preferences (non-sensitive). */
class AppSettings private constructor(context: Context) {

    enum class ThemeMode(val key: String, val nightMode: Int) {
        SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
        DARK("dark", AppCompatDelegate.MODE_NIGHT_YES),
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var themeMode: ThemeMode
        get() {
            val key = prefs.getString(KEY_THEME, ThemeMode.SYSTEM.key)
            return ThemeMode.entries.firstOrNull { it.key == key } ?: ThemeMode.SYSTEM
        }
        set(value) = prefs.edit().putString(KEY_THEME, value.key).apply()

    var autoRotate: Boolean
        get() = prefs.getBoolean("auto_rotate", false)
        set(value) = prefs.edit().putBoolean("auto_rotate", value).apply()

    var lockOnConnect: Boolean
        get() = prefs.getBoolean("lock_on_connect", false)
        set(value) = prefs.edit().putBoolean("lock_on_connect", value).apply()

    val orientation: Int
        get() = if (autoRotate) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    var autoDiscover: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DISCOVER, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DISCOVER, value).apply()

    /** True when the viewer's floating handle is docked to the end (right in LTR) edge. */
    var handleOnEnd: Boolean
        get() = prefs.getBoolean(KEY_HANDLE_END, true)
        set(value) = prefs.edit().putBoolean(KEY_HANDLE_END, value).apply()

    /** Vertical position of the viewer's floating handle, 0 (top) to 1 (bottom). */
    var handleVertical: Float
        get() = prefs.getFloat(KEY_HANDLE_Y, 0.3f).coerceIn(0f, 1f)
        set(value) = prefs.edit().putFloat(KEY_HANDLE_Y, value.coerceIn(0f, 1f)).apply()

    fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(themeMode.nightMode)
    }

    companion object {
        private const val KEY_THEME = "theme"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_AUTO_DISCOVER = "auto_discover"
        private const val KEY_HANDLE_END = "viewer_handle_end"
        private const val KEY_HANDLE_Y = "viewer_handle_y"

        @Volatile
        private var instance: AppSettings? = null

        fun get(context: Context): AppSettings =
            instance ?: synchronized(this) {
                instance ?: AppSettings(context.applicationContext).also { instance = it }
            }
    }
}
