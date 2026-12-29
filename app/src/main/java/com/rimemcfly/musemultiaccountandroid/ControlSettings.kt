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

    @Volatile var allowControl: Boolean = false
        private set
    @Volatile var confirmEach: Boolean = false
        private set
    @Volatile var showUserAvatar: Boolean = true
        private set
    @Volatile var token: String = ""
        private set
    /** Optional local proxy "host:port" for the WebViews; empty = system default. */
    @Volatile var proxy: String = ""
        private set

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        allowControl = prefs.getBoolean(KEY_ALLOW, false)
        confirmEach = prefs.getBoolean(KEY_CONFIRM, false)
        showUserAvatar = prefs.getBoolean(KEY_SHOW_AVATAR, true)
        proxy = prefs.getString(KEY_PROXY, "") ?: ""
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

    fun setProxy(value: String) {
        proxy = value.trim()
        prefs.edit().putString(KEY_PROXY, proxy).apply()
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
