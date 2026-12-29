package com.rimemcfly.musemultiaccountandroid

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom
import java.util.Base64

/** Settings shared by the UI, the MCP server and the accessibility service. */
object ControlSettings {
    private const val PREFS = "control"
    private const val KEY_ALLOW = "allow_control"
    private const val KEY_CONFIRM = "confirm_each"
    private const val KEY_TOKEN = "token"
    private const val KEY_SHOW_AVATAR = "show_user_avatar"
    private const val KEY_PROXY = "local_proxy"
    private const val KEY_PROXY_MANUAL = "proxy_manual"
    private const val KEY_AUTO_PROXY_TRIED = "auto_proxy_tried"
    private const val KEY_LAST_FRAME_THEME = "last_frame_theme"
    private const val KEY_LAST_FRAME_THEME_SOURCE = "last_frame_theme_source"

    @Volatile var allowControl: Boolean = false
        private set
    @Volatile var confirmEach: Boolean = false
        private set
    @Volatile var showUserAvatar: Boolean = true
        private set
    @Volatile var token: String = ""
        private set
    /**
     * Optional local proxy for the WebViews, "host:port" (HTTP) or
     * "socks5://host:port"; empty = system default.
     */
    @Volatile var proxy: String = ""
        private set
    /** True once the user filled in or cleared the proxy by hand. */
    @Volatile var proxyManual: Boolean = false
        private set
    /** True once automatic local-proxy detection has run. */
    @Volatile var autoProxyTried: Boolean = false
        private set
    /**
     * Last Muse page appearance detected for the active account:
     * "dark" / "light", plus its source ("dark" / "light" for an explicit
     * Muse choice, "system" when Muse follows the system). Restored at
     * startup so the frame does not flash the wrong colour.
     */
    @Volatile var lastFrameTheme: String? = null
        private set
    @Volatile var lastFrameThemeSource: String? = null
        private set

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        allowControl = prefs.getBoolean(KEY_ALLOW, false)
        confirmEach = prefs.getBoolean(KEY_CONFIRM, false)
        showUserAvatar = prefs.getBoolean(KEY_SHOW_AVATAR, true)
        proxy = prefs.getString(KEY_PROXY, "") ?: ""
        proxyManual = prefs.getBoolean(KEY_PROXY_MANUAL, false)
        autoProxyTried = prefs.getBoolean(KEY_AUTO_PROXY_TRIED, false)
        lastFrameTheme = prefs.getString(KEY_LAST_FRAME_THEME, null)
        lastFrameThemeSource = prefs.getString(KEY_LAST_FRAME_THEME_SOURCE, null)
        token = prefs.getString(KEY_TOKEN, null) ?: newToken().also {
            prefs.edit().putString(KEY_TOKEN, it).apply()
        }
    }

    fun setAllowControl(value: Boolean) {
        allowControl = value
        prefs.edit().putBoolean(KEY_ALLOW, value).apply()
    }

    fun setConfirmEach(value: Boolean) {
        confirmEach = value
        prefs.edit().putBoolean(KEY_CONFIRM, value).apply()
    }

    fun setShowUserAvatar(value: Boolean) {
        showUserAvatar = value
        prefs.edit().putBoolean(KEY_SHOW_AVATAR, value).apply()
    }

    /**
     * @param manual true when the user typed/cleared the proxy in Settings;
     * after that, automatic detection must not refill it on its own.
     */
    fun setProxy(value: String, manual: Boolean = false) {
        proxy = value.trim()
        if (manual) proxyManual = true
        prefs.edit()
            .putString(KEY_PROXY, proxy)
            .putBoolean(KEY_PROXY_MANUAL, proxyManual)
            .apply()
    }

    fun setAutoProxyTried() {
        autoProxyTried = true
        prefs.edit().putBoolean(KEY_AUTO_PROXY_TRIED, true).apply()
    }

    fun setLastFrameTheme(theme: String, source: String) {
        lastFrameTheme = theme
        lastFrameThemeSource = source
        prefs.edit()
            .putString(KEY_LAST_FRAME_THEME, theme)
            .putString(KEY_LAST_FRAME_THEME_SOURCE, source)
            .apply()
    }

    fun rotateToken(): String {
        token = newToken()
        prefs.edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    /** Emergency stop: revoke control immediately. */
    fun emergencyStop() = setAllowControl(false)

    private fun newToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
