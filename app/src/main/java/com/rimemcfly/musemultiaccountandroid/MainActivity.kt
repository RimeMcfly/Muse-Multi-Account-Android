package com.rimemcfly.musemultiaccountandroid

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.os.Message
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebStorage
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Switch
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.concurrent.thread

/**
 * Muse 多账号安卓版 / Muse Multi-Account Android.
 *
 * Left rail of account avatars; each account is its own WebView signed in to
 * muse.ai. Accounts are isolated with AndroidX WebKit multi-profile
 * (WebViewCompat.setProfile) when the device's WebView supports it, so each
 * account keeps its own cookies/storage and stays signed in. All accounts
 * load together at startup and keep running in the background, so
 * switching is instant — no reload, no sign-out. On WebViews without
 * multi-profile support a cookie-jar fallback isolates accounts instead:
 * switching saves the current account's cookies, clears the jar and web
 * storage, restores the target account's cookies and reloads home; that
 * mode cannot keep every account online at once (see README).
 */
class MainActivity : Activity() {

    private data class Account(val id: String, var name: String, var avatarBase64: String? = null)

    private val accounts = mutableListOf<Account>()
    private val webViews = mutableMapOf<String, WebView>()
    private var activeId: String? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var railSlot: FrameLayout
    private lateinit var railDivider: View
    private lateinit var contentFrame: FrameLayout
    private lateinit var railList: LinearLayout
    private lateinit var container: FrameLayout
    private lateinit var loadingOverlay: FrameLayout
    private lateinit var settingsPanel: ScrollView
    /** Per-account main-frame loading state, drives the loading overlay. */
    private val accountLoading = mutableMapOf<String, Boolean>()
    private var overlayTimeout: Runnable? = null
    private lateinit var settingsDot: View
    private var panelOpen = false
    private val mainHandler = Handler(Looper.getMainLooper())
    // No periodic page polling at all: appearance + avatar sync only
    // on page load and account switch, so the page is left alone.
    /** accountId -> hash of the last avatar source already stored. */
    private val lastAvatarSourceHash = mutableMapOf<String, Int>()
    /** accountId -> (avatar data hash, decoded bitmap) for the rail. */
    private val avatarBitmapCache = mutableMapOf<String, Pair<Int, Bitmap>>()
    /** accountId -> last elapsedRealtime when avatar DOM was scanned. */
    private val lastAvatarCheckAt = mutableMapOf<String, Long>()
    /** Cached rail item views for zero-rebuild selection switching. */
    private data class RailItemHolder(
        val root: LinearLayout,
        val avatar: View,
        val name: TextView,
        val hasBitmap: Boolean,
        val fallbackColorRes: Int
    )
    private val railHolders = mutableMapOf<String, RailItemHolder>()
    /** Serial background preload queue (waits for active page first). */
    private val preloadQueue = ArrayDeque<String>()
    private var preloadStarted = false
    private var preloadingAccountId: String? = null
    private var preloadFallback: Runnable? = null
    private var preloadStepTimeout: Runnable? = null
    private var statusTextView: TextView? = null
    private var allowControlSwitch: Switch? = null
    private var lastAccessEnabled: Boolean? = null
    private lateinit var backButton: View
    private lateinit var forwardButton: View

    // Frame appearance follows the active account's Muse page (like the
    // desktop app), not just the system night mode. palette holds the
    // current desktop colours; themedColor() resolves R.color.* through it.
    private data class Palette(
        val appBg: Int, val railBg: Int, val cardBg: Int, val border: Int,
        val text: Int, val muted: Int, val buttonBg: Int, val buttonHover: Int,
        val primary: Int, val active: Int, val danger: Int
    )

    private var frameDark: Boolean = false
    private var palette: Palette = LIGHT_PALETTE
    /** accountId -> (isDark, source) last detected, for instant switching. */
    private val accountThemes = mutableMapOf<String, Pair<Boolean, String>>()
    private var pageSyncInFlight = false

    @Volatile private var proxyDetecting = false
    private val proxyDetectCallbacks = mutableListOf<(String?) -> Unit>()
    private var proxyInputRef: EditText? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null

    private val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /**
     * Cookie-jar fallback only: which account's cookies are currently in
     * the shared CookieManager. Null at process start (jar contents are
     * unknown leftovers, never saved into any account) and while a swap
     * is in flight.
     */
    private var cookieJarOwnerId: String? = null
    /** Account a cookie swap is currently heading to, if any. */
    private var cookieSwapTargetId: String? = null
    /** Last jar string written per account, to skip unchanged writes. */
    private val lastSavedJar = mutableMapOf<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ControlSettings.init(this)
        applyProxy(ControlSettings.proxy)
        McpServer.confirmHandler = { action -> confirmControlAction(action) }
        McpServer.start(this)
        loadAccounts()
        // Start in the appearance Muse had last time (or the system one
        // when Muse follows the system), so the frame does not flash.
        frameDark = initialFrameDark()
        palette = if (frameDark) DARK_PALETTE else LIGHT_PALETTE
        buildUi()
        applyWindowColors()
        val startId = activeId?.takeIf { id -> accounts.any { it.id == id } }
            ?: accounts.first().id
        switchTo(startId)
        schedulePreloadStart()
    }

    /**
     * Every dialog in the app uses this one custom card, in the desktop
     * colours of the frame's current (Muse) appearance — no system-default
     * default dialog anywhere. Title, optional message / input / item list,
     * and a cancel + primary (or danger) button row like the settings
     * panel buttons.
     */
    private fun showAppDialog(
        title: String,
        message: String? = null,
        input: EditText? = null,
        items: Array<String>? = null,
        positiveText: String? = null,
        negativeText: String? = "取消",
        dangerPositive: Boolean = false,
        onPositive: (() -> Unit)? = null,
        onNegative: (() -> Unit)? = null,
        onItem: ((Int) -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ): Dialog {
        val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(16))
            background = roundedBg(R.color.card_bg, 16, R.color.border_color)
        }
        card.addView(panelText(title, 17f, bold = true))
        if (message != null) {
            val body = panelText(message, 14f, muted = true).apply {
                setLineSpacing(0f, 1.25f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            card.addView(body)
        }
        if (input != null) {
            input.apply {
                setSingleLine(true)
                textSize = 15f
                imeOptions = EditorInfo.IME_ACTION_DONE
                setTextColor(themedColor(R.color.text_color))
                setHintTextColor(themedColor(R.color.muted_color))
                background = roundedBg(R.color.app_bg, 9, R.color.border_color)
                setPadding(dp(12), dp(11), dp(12), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(14) }
            }
            card.addView(input)
        }
        if (items != null) {
            items.forEachIndexed { index, label ->
                val row = TextView(this).apply {
                    text = label
                    textSize = 15f
                    setTextColor(
                        themedColor(
                            if (label.contains("删除")) R.color.danger_color
                            else R.color.text_color
                        )
                    )
                    setPadding(dp(14), dp(13), dp(14), dp(13))
                    background = RippleDrawable(
                        ColorStateList.valueOf(themedColor(R.color.border_color)),
                        roundedBg(R.color.button_bg, 9, R.color.border_color),
                        roundedBg(android.R.color.white, 9)
                    )
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(10) }
                    setOnClickListener {
                        dialog.dismiss()
                        onItem?.invoke(index)
                    }
                }
                card.addView(row)
            }
        }
        if (positiveText != null || negativeText != null) {
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(16) }
            }
            if (negativeText != null) {
                buttons.addView(panelButton(negativeText) {
                    dialog.dismiss()
                    onNegative?.invoke()
                })
            }
            if (positiveText != null) {
                val positive = if (dangerPositive) {
                    panelButton(positiveText, danger = true) {
                        dialog.dismiss()
                        onPositive?.invoke()
                    }
                } else {
                    Button(this).apply {
                        text = positiveText
                        textSize = 14f
                        isAllCaps = false
                        setTextColor(Color.WHITE)
                        background = RippleDrawable(
                            ColorStateList.valueOf(themedColor(R.color.border_color)),
                            roundedBg(R.color.primary_color, 9),
                            roundedBg(android.R.color.white, 9)
                        )
                        setPadding(dp(18), dp(8), dp(18), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(4), 0, dp(4)) }
                        setOnClickListener {
                            dialog.dismiss()
                            onPositive?.invoke()
                        }
                    }
                }
                buttons.addView(positive)
            }
            card.addView(buttons)
        }
        dialog.setContentView(card)
        dialog.setOnCancelListener { onCancel?.invoke() }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.55f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout(
                minOf(dp(420), (resources.displayMetrics.widthPixels * 0.92).toInt()),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.CENTER)
            if (input != null) {
                setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                )
            }
        }
        input?.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                dialog.dismiss()
                onPositive?.invoke()
                true
            } else {
                false
            }
        }
        dialog.show()
        input?.requestFocus()
        return dialog
    }

    /** Per-action confirmation dialog, called from the MCP server thread. */
    private fun confirmControlAction(action: String): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        var allowed = false
        var dialog: Dialog? = null
        mainHandler.post {
            dialog = showAppDialog(
                title = "Muse 想操控手机",
                message = "$action\n\n每个账号的 Muse 共用同一条通道。允许吗？",
                positiveText = "允许",
                negativeText = "拒绝",
                onPositive = { allowed = true; latch.countDown() },
                onNegative = { latch.countDown() },
                onCancel = { latch.countDown() }
            )
        }
        val answered = latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        if (!answered) {
            // Timed out = denied; take the dialog down so a late tap
            // cannot look like it approved something already refused.
            mainHandler.post { dialog?.dismiss() }
            return false
        }
        return allowed
    }

    // ------------------------------------------------------------------ UI

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorRes: Int, radiusDp: Int, strokeRes: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(themedColor(colorRes))
            if (strokeRes != null) setStroke(dp(1), themedColor(strokeRes))
        }

    private fun circleBg(colorRes: Int, strokeRes: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(themedColor(colorRes))
            if (strokeRes != null) setStroke(dp(strokeDp), themedColor(strokeRes))
        }

    /** Resolve a chrome colour through the current Muse-appearance palette. */
    private fun themedColor(res: Int): Int = when (res) {
        R.color.app_bg, R.color.panel_background -> palette.appBg
        R.color.rail_bg, R.color.rail_background -> palette.railBg
        R.color.card_bg, R.color.card_background -> palette.cardBg
        R.color.border_color, R.color.rail_divider -> palette.border
        R.color.text_color, R.color.rail_text -> palette.text
        R.color.muted_color -> palette.muted
        R.color.button_bg, R.color.icon_background -> palette.buttonBg
        R.color.button_hover -> palette.buttonHover
        R.color.primary_color -> palette.primary
        R.color.active_color, R.color.avatar_selected_ring -> palette.active
        R.color.danger_color -> palette.danger
        else -> getColor(res) // avatar fallbacks, status dot, white: same both ways
    }

    private fun systemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun initialFrameDark(): Boolean = when {
        ControlSettings.lastFrameThemeSource == "system" -> systemDark()
        ControlSettings.lastFrameTheme == "dark" -> true
        ControlSettings.lastFrameTheme == "light" -> false
        else -> systemDark()
    }

    private fun applyWindowColors() {
        window.statusBarColor = palette.railBg
        window.navigationBarColor = palette.railBg
        window.setBackgroundDrawable(ColorDrawable(palette.appBg))
        @Suppress("DEPRECATION")
        var flags = window.decorView.systemUiVisibility
        flags = if (frameDark) {
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        } else {
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = flags
    }

    /**
     * Switch the native frame chrome to the given appearance WITHOUT
     * detaching WebViews from the window, so Chromium keeps GPU layers
     * warm and never stalls or reloads.
     */
    private fun applyFrameTheme(dark: Boolean) {
        if (dark == frameDark && ::container.isInitialized) {
            applyWindowColors()
            return
        }
        frameDark = dark
        palette = if (dark) DARK_PALETTE else LIGHT_PALETTE
        if (!::container.isInitialized) return
        val wasPanelOpen = panelOpen
        val panelScrollY = if (wasPanelOpen) settingsPanel.scrollY else 0
        val proxyDraft = if (wasPanelOpen) proxyInputRef?.text?.toString() else null

        railDivider.setBackgroundColor(palette.border)
        for (webView in webViews.values) {
            webView.setBackgroundColor(palette.appBg)
        }
        railSlot.removeAllViews()
        railSlot.addView(buildRail())
        refreshRail()

        val overlayIndex = contentFrame.indexOfChild(loadingOverlay)
        contentFrame.removeView(loadingOverlay)
        loadingOverlay = buildLoadingOverlay()
        contentFrame.addView(loadingOverlay, if (overlayIndex >= 0) overlayIndex else 1)

        settingsPanel.setBackgroundColor(palette.appBg)
        applyWindowColors()
        refreshLoadingOverlay()
        updateSettingsDot()
        if (wasPanelOpen) {
            openSettingsPanel()
            if (proxyDraft != null) proxyInputRef?.setText(proxyDraft)
            settingsPanel.post { settingsPanel.scrollTo(0, panelScrollY) }
        }
    }

    /**
     * Sync appearance (always cheap) and avatar (only when enabled and due)
     * from the active page in ONE JS evaluation — zero polling.
     */
    private fun syncPageState(accountId: String, includeAvatar: Boolean = true) {
        if (pageSyncInFlight || accountId != activeId) return
        val webView = webViews[accountId] ?: return
        val url = webView.url ?: return
        if (!url.contains("muse.ai")) return
        val account = accounts.firstOrNull { it.id == accountId } ?: return
        val scanAvatar = includeAvatar && ControlSettings.showUserAvatar
        val script = when {
            !scanAvatar -> THEME_ONLY_SCRIPT
            account.avatarBase64 == null -> PAGE_STATE_FORCE_AVATAR_SCRIPT
            else -> PAGE_STATE_SCRIPT
        }
        if (scanAvatar) {
            lastAvatarCheckAt[accountId] = android.os.SystemClock.elapsedRealtime()
        }
        pageSyncInFlight = true
        webView.evaluateJavascript(script) { result ->
            pageSyncInFlight = false
            if (accountId != activeId) return@evaluateJavascript
            val state = try {
                val unwrapped = JSONArray("[" + (result ?: "\"\"") + "]")
                    .optString(0, "{}")
                JSONObject(unwrapped)
            } catch (e: Exception) {
                return@evaluateJavascript
            }
            // Appearance
            val parts = state.optString("t").split("|")
            val theme = parts.getOrNull(0)?.takeIf { it == "dark" || it == "light" }
            val stored = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
            if (stored == "system" || theme != null) {
                val source = if (stored == "system") "system" else theme!!
                val dark = if (stored == "system") systemDark() else theme == "dark"
                accountThemes[accountId] = dark to source
                val themeName = theme ?: if (dark) "dark" else "light"
                if (ControlSettings.lastFrameTheme != themeName ||
                    ControlSettings.lastFrameThemeSource != source
                ) {
                    ControlSettings.setLastFrameTheme(themeName, source)
                }
                applyFrameTheme(dark)
            }
            // Avatar (skip when disabled or unchanged)
            if (scanAvatar) {
                val rawAvatar = state.optString("a")
                val found = if (rawAvatar.isNotEmpty()) {
                    try {
                        JSONObject(rawAvatar).optString("url")
                    } catch (e: Exception) {
                        ""
                    }
                } else ""
                if (found.isNotEmpty()) {
                    val hash = found.hashCode()
                    if (lastAvatarSourceHash[accountId] != hash) {
                        lastAvatarSourceHash[accountId] = hash
                        if (found.startsWith("data:image")) {
                            saveAvatarDataUrl(accountId, found)
                        } else if (found.startsWith("https://")) {
                            downloadAvatar(accountId, found)
                        }
                    }
                }
            }
        }
    }

    /**
     * The one page fix the native layout still needs: Muse's Settings
     * dialog anchors itself to the bottom-right in this WebView and
     * lands off-screen, and capping it at 640px clipped its two-column
     * layout on the right. This centres modal dialogs at their native
     * design width (widening only when inner content is clipped) and
     * scales a dialog down only when the viewport is narrower than it
     * needs. Menus/popovers are excluded. No polling, no observer:
     * one check after a click or resize, nothing while chatting.
     */
    private fun injectDialogFix(webView: WebView) {
        webView.evaluateJavascript(DIALOG_FIX_JS, null)
    }


    private fun buildUi() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        railSlot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        railSlot.addView(buildRail())
        railDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(themedColor(R.color.border_color))
        }
        container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        loadingOverlay = buildLoadingOverlay()
        settingsPanel = buildSettingsPanel()
        settingsPanel.visibility = View.GONE
        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            addView(container)
            addView(loadingOverlay)
            addView(settingsPanel)
        }

        rootLayout.addView(railSlot)
        rootLayout.addView(railDivider)
        rootLayout.addView(contentFrame)
        setContentView(rootLayout)
        refreshRail()
    }

    private fun buildRail(): LinearLayout {
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(0, dp(12), 0, dp(12))
            setBackgroundColor(themedColor(R.color.rail_bg))
        }

        val scroll = CappedScrollView(this, dp(340)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isVerticalScrollBarEnabled = false
        }
        railList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        scroll.addView(railList)
        rail.addView(scroll)

        rail.addView(circleRailButton(RailIconView.PLUS) { promptAddAccount() })

        val settingsButton = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(56))
                .apply { topMargin = dp(10) }
            background = RippleDrawable(
                ColorStateList.valueOf(themedColor(R.color.border_color)),
                roundedBg(R.color.button_bg, 14, R.color.border_color),
                roundedBg(android.R.color.white, 14)
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleSettingsPanel() }
        }
        val settingsInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        settingsInner.addView(RailIconView(this, RailIconView.MONITOR, themedColor(R.color.muted_color)).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        settingsInner.addView(TextView(this).apply {
            text = "设置"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(themedColor(R.color.muted_color))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        settingsButton.addView(settingsInner)
        settingsDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.END)
                .apply { topMargin = dp(7); rightMargin = dp(9) }
            background = circleBg(R.color.status_off)
        }
        settingsButton.addView(settingsDot)
        rail.addView(settingsButton)

        rail.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        })

        rail.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(1))
                .apply { topMargin = dp(2); bottomMargin = dp(2) }
            setBackgroundColor(themedColor(R.color.border_color))
        })

        backButton = circleRailButton(RailIconView.BACK) { activeWebView()?.goBack() }
        forwardButton = circleRailButton(RailIconView.FORWARD) { activeWebView()?.goForward() }
        rail.addView(backButton)
        rail.addView(forwardButton)
        val reloadButton = circleRailButton(RailIconView.RELOAD) { reloadActive() }
        reloadButton.setOnClickListener {
            val icon = reloadButton.getChildAt(0)
            icon.animate().cancel()
            icon.rotation = 0f
            icon.animate().rotationBy(360f).setDuration(600).start()
            reloadActive()
        }
        rail.addView(reloadButton)
        return rail
    }

    private fun buildLoadingOverlay(): FrameLayout = FrameLayout(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(themedColor(R.color.app_bg))
        isClickable = true
        isFocusable = true
        val center = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        }
        center.addView(ProgressBar(this@MainActivity).apply {
            isIndeterminate = true
            indeterminateTintList =
                ColorStateList.valueOf(themedColor(R.color.active_color))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        })
        center.addView(TextView(this@MainActivity).apply {
            text = "正在加载…"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(themedColor(R.color.muted_color))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        addView(center)
    }

    /** 42dp circular rail button with a drawn icon, like the desktop app. */
    private fun circleRailButton(kind: Int, onClick: () -> Unit): FrameLayout =
        FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                .apply { topMargin = dp(10) }
            background = RippleDrawable(
                ColorStateList.valueOf(themedColor(R.color.border_color)),
                circleBg(R.color.button_bg, R.color.border_color),
                circleBg(android.R.color.white)
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(RailIconView(this@MainActivity, kind, themedColor(R.color.muted_color)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER)
            })
        }

    private fun refreshRail() {
        railList.removeAllViews()
        railHolders.clear()
        val avatarColors = intArrayOf(R.color.avatar_bg_1, R.color.avatar_bg_2, R.color.avatar_bg_3)
        for ((index, account) in accounts.withIndex()) {
            val selected = account.id == activeId
            val fallbackColor = avatarColors[index % avatarColors.size]
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { if (index > 0) topMargin = dp(6) }
                setPadding(dp(2), dp(4), dp(2), dp(3))
                if (selected) {
                    background = roundedBg(R.color.button_bg, 12, R.color.border_color)
                }
                isClickable = true
                setOnClickListener { switchTo(account.id) }
                setOnLongClickListener {
                    showAccountMenu(account)
                    true
                }
            }
            val bitmap = if (ControlSettings.showUserAvatar) decodeAvatar(account) else null
            val avatar: View = if (bitmap != null) {
                FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                    background = circleBg(
                        R.color.button_bg,
                        if (selected) R.color.active_color else null, 2
                    )
                    addView(ImageView(this@MainActivity).apply {
                        setImageBitmap(bitmap)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        ).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
                        clipToOutline = true
                        outlineProvider = object : android.view.ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: android.graphics.Outline) {
                                outline.setOval(0, 0, view.width, view.height)
                            }
                        }
                    })
                }
            } else {
                TextView(this).apply {
                    text = account.name.trim().firstOrNull()?.uppercase() ?: "M"
                    textSize = 18f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#EEF1F4"))
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                    background = circleBg(
                        fallbackColor,
                        if (selected) R.color.active_color else null, 2
                    )
                }
            }
            val name = TextView(this).apply {
                text = account.name
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                if (selected) typeface = Typeface.DEFAULT_BOLD
                setTextColor(themedColor(if (selected) R.color.text_color else R.color.muted_color))
                layoutParams = LinearLayout.LayoutParams(
                    dp(60), ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            }
            item.addView(avatar)
            item.addView(name)
            railList.addView(item)
            railHolders[account.id] = RailItemHolder(item, avatar, name, bitmap != null, fallbackColor)
        }
        updateNavButtons()
    }

    /** Fast path for account switching: restyle only the two affected items. */
    private fun updateRailSelection(previousId: String?, newId: String) {
        if (railHolders.size != accounts.size || !railHolders.containsKey(newId)) {
            refreshRail()
            return
        }
        fun styleItem(id: String?, selected: Boolean) {
            val h = id?.let { railHolders[it] } ?: return
            h.root.background = if (selected) roundedBg(R.color.button_bg, 12, R.color.border_color) else null
            h.avatar.background = circleBg(
                if (h.hasBitmap) R.color.button_bg else h.fallbackColorRes,
                if (selected) R.color.active_color else null,
                2
            )
            h.name.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            h.name.setTextColor(themedColor(if (selected) R.color.text_color else R.color.muted_color))
        }
        if (previousId != newId) styleItem(previousId, false)
        styleItem(newId, true)
        updateNavButtons()
    }

    private fun updateNavButtons() {
        if (!::backButton.isInitialized) return
        val webView = activeWebView()
        val backAlpha = if (webView?.canGoBack() == true) 1f else 0.35f
        val fwdAlpha = if (webView?.canGoForward() == true) 1f else 0.35f
        (backButton as? ViewGroup)?.getChildAt(0)?.let {
            if (it.alpha != backAlpha) it.alpha = backAlpha
        }
        (forwardButton as? ViewGroup)?.getChildAt(0)?.let {
            if (it.alpha != fwdAlpha) it.alpha = fwdAlpha
        }
    }

    /** Show the loading cover if the active account is still loading. */
    private fun refreshLoadingOverlay() {
        if (!::loadingOverlay.isInitialized) return
        val loading = activeId?.let { accountLoading[it] } == true
        if (loading) {
            if (loadingOverlay.visibility != View.VISIBLE) {
                loadingOverlay.visibility = View.VISIBLE
            }
            // Never let the cover get stuck: hide after 15s regardless.
            overlayTimeout?.let { mainHandler.removeCallbacks(it) }
            val timeout = Runnable {
                activeId?.let { accountLoading[it] = false }
                loadingOverlay.visibility = View.GONE
            }
            overlayTimeout = timeout
            mainHandler.postDelayed(timeout, 15_000)
        } else {
            overlayTimeout?.let { mainHandler.removeCallbacks(it) }
            overlayTimeout = null
            loadingOverlay.visibility = View.GONE
        }
    }

    private fun setAccountLoading(accountId: String, loading: Boolean) {
        accountLoading[accountId] = loading
        if (accountId == activeId) refreshLoadingOverlay()
    }

    private fun reloadActive() {
        val id = activeId ?: return
        val webView = webViews[id] ?: run { switchTo(id); return }
        val client = webView.webViewClient as? AccountWebViewClient
        client?.resetErrorState()
        setAccountLoading(id, true)
        val url = webView.url
        if (client?.showingError == true || url.isNullOrEmpty() ||
            url.startsWith("about:") || url.startsWith("data:")
        ) {
            webView.loadUrl(HOME_URL)
        } else {
            webView.reload()
        }
    }

    // ------------------------------------------------------------- accounts

    private fun loadAccounts() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val raw = prefs.getString(KEY_ACCOUNTS, null)
        if (raw != null) {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                accounts.add(Account(
                    obj.getString("id"), obj.getString("name"),
                    obj.optString("avatar").takeIf { it.isNotEmpty() }
                ))
            }
        }
        if (accounts.isEmpty()) {
            accounts.add(Account(UUID.randomUUID().toString(), "账号 1"))
        }
        activeId = prefs.getString(KEY_ACTIVE, null)
    }

    private fun saveAccounts() {
        val array = JSONArray()
        for (account in accounts) {
            array.put(JSONObject().put("id", account.id).put("name", account.name)
                .put("avatar", account.avatarBase64 ?: ""))
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_ACCOUNTS, array.toString())
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    /** Switching accounts only persists the active ID, skipping big avatar JSON serialization. */
    private fun saveActiveId() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    /**
     * Wait for the active account to finish its first load (or 5s cap) before
     * preloading background accounts serially one by one, so launch never janks
     * while all accounts still end up online simultaneously.
     */
    private fun schedulePreloadStart() {
        if (!multiProfileSupported || preloadStarted) return
        val fallback = Runnable { startPreloadQueue() }
        preloadFallback = fallback
        mainHandler.postDelayed(fallback, 5_000L)
    }

    private fun startPreloadQueue() {
        if (!multiProfileSupported || preloadStarted) return
        preloadStarted = true
        preloadFallback?.let { mainHandler.removeCallbacks(it) }
        preloadFallback = null
        preloadQueue.clear()
        for (account in accounts) {
            if (account.id != activeId && !webViews.containsKey(account.id)) {
                preloadQueue.addLast(account.id)
            }
        }
        preloadNextAccount()
    }

    private fun preloadNextAccount() {
        if (!multiProfileSupported || isDestroyed) return
        preloadStepTimeout?.let { mainHandler.removeCallbacks(it) }
        preloadStepTimeout = null
        preloadingAccountId = null
        while (preloadQueue.isNotEmpty()) {
            val nextId = preloadQueue.removeFirst()
            if (accounts.none { it.id == nextId } || webViews.containsKey(nextId)) continue
            preloadingAccountId = nextId
            val webView = createWebView(nextId)
            webViews[nextId] = webView
            container.addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            placeAccountView(nextId, webView)
            val stepTimeout = Runnable { preloadNextAccount() }
            preloadStepTimeout = stepTimeout
            mainHandler.postDelayed(stepTimeout, 4_000L)
            return
        }
    }

    private fun onAccountPageSettled(accountId: String) {
        if (!multiProfileSupported) return
        if (!preloadStarted && accountId == activeId) {
            preloadFallback?.let { mainHandler.removeCallbacks(it) }
            preloadFallback = null
            mainHandler.postDelayed({ startPreloadQueue() }, 500L)
        } else if (preloadingAccountId == accountId) {
            preloadStepTimeout?.let { mainHandler.removeCallbacks(it) }
            preloadStepTimeout = null
            preloadingAccountId = null
            mainHandler.postDelayed({ preloadNextAccount() }, 600L)
        }
    }

    /**
     * Foreground account is VISIBLE with IMPORTANT renderer priority.
     * Background accounts in multi-profile mode are GONE (skipped during
     * Android measure/layout/draw) and BOUND priority without waiving,
     * keeping WebSockets/sessions alive while letting the active page run
     * smoothly. Cookie-jar fallback keeps GONE + onPause.
     */
    private fun placeAccountView(id: String, webView: WebView) {
        if (id == activeId) {
            if (webView.visibility != View.VISIBLE) webView.visibility = View.VISIBLE
            if (webView.translationX != 0f) webView.translationX = 0f
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
            webView.onResume()
            webView.bringToFront()
        } else if (multiProfileSupported) {
            if (webView.visibility != View.GONE) webView.visibility = View.GONE
            if (webView.translationX != 0f) webView.translationX = 0f
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
            }
        } else {
            if (webView.visibility != View.GONE) webView.visibility = View.GONE
            if (webView.translationX != 0f) webView.translationX = 0f
            webView.onPause()
        }
    }

    private fun switchTo(id: String) {
        closeSettingsPanel()
        val previousId = activeId
        activeId = id
        val needsCookieSwap = !multiProfileSupported && cookieJarOwnerId != id &&
            cookieSwapTargetId != id
        val isNewView = !webViews.containsKey(id)
        val webView = webViews.getOrPut(id) { createWebView(id, loadHome = !needsCookieSwap) }
        if (needsCookieSwap) {
            cookieSwapTargetId = id
            setAccountLoading(id, true)
            swapCookieJar(fromId = previousId, toId = id) {
                cookieSwapTargetId = null
                if (activeId == id) {
                    setAccountLoading(id, true)
                    webView.loadUrl(HOME_URL)
                }
            }
        }
        if (webView.parent == null) {
            container.addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        if (previousId != null && previousId != id) {
            webViews[previousId]?.let { placeAccountView(previousId, it) }
        }
        placeAccountView(id, webView)
        saveActiveId()
        updateRailSelection(previousId, id)
        refreshLoadingOverlay()
        accountThemes[id]?.let { (dark, source) ->
            applyFrameTheme(if (source == "system") systemDark() else dark)
        }
        // Only sync on existing views; new views sync after onPageFinished.
        if (!isNewView) {
            val account = accounts.firstOrNull { it.id == id }
            val now = android.os.SystemClock.elapsedRealtime()
            val needAvatar = ControlSettings.showUserAvatar &&
                (account?.avatarBase64 == null || now - (lastAvatarCheckAt[id] ?: 0L) >= 15_000L)
            mainHandler.postDelayed({
                if (activeId == id) syncPageState(id, includeAvatar = needAvatar)
            }, 350)
        }
    }

    private fun activeWebView(): WebView? = activeId?.let { webViews[it] }

    private fun promptAddAccount() {
        val input = EditText(this).apply {
            hint = "账号名称"
            setText("账号 ${accounts.size + 1}")
            setSelection(text.length)
        }
        showAppDialog(
            title = "添加账号",
            input = input,
            positiveText = "添加",
            onPositive = {
                val name = input.text.toString().trim()
                    .ifEmpty { "账号 ${accounts.size + 1}" }
                val account = Account(UUID.randomUUID().toString(), name)
                accounts.add(account)
                saveAccounts()
                refreshRail()
                switchTo(account.id)
            }
        )
    }

    private fun showAccountMenu(account: Account) {
        showAppDialog(
            title = account.name,
            items = arrayOf("改名", "删除账号"),
            negativeText = null,
            onItem = { which ->
                when (which) {
                    0 -> promptRename(account)
                    1 -> confirmDelete(account)
                }
            }
        )
    }

    private fun promptRename(account: Account) {
        val input = EditText(this).apply {
            setText(account.name)
            setSelection(text.length)
        }
        showAppDialog(
            title = "改名",
            input = input,
            positiveText = "保存",
            onPositive = {
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    account.name = name
                    saveAccounts()
                    refreshRail()
                }
            }
        )
    }

    private fun confirmDelete(account: Account) {
        if (accounts.size <= 1) {
            Toast.makeText(this, "至少保留一个账号", Toast.LENGTH_SHORT).show()
            return
        }
        showAppDialog(
            title = "删除账号",
            message = "删除「${account.name}」？该账号的登录状态会被清除。",
            positiveText = "删除",
            dangerPositive = true,
            onPositive = { deleteAccount(account) }
        )
    }

    private fun deleteAccount(account: Account) {
        accounts.remove(account)
        accountLoading.remove(account.id)
        accountThemes.remove(account.id)
        lastAvatarSourceHash.remove(account.id)
        lastAvatarCheckAt.remove(account.id)
        avatarBitmapCache.remove(account.id)
        webViews.remove(account.id)?.let { webView ->
            container.removeView(webView)
            webView.destroy()
        }
        if (multiProfileSupported) {
            ProfileStore.getInstance().deleteProfile(profileName(account.id))
        } else {
            lastSavedJar.remove(account.id)
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove(KEY_COOKIES_PREFIX + account.id).apply()
            if (cookieJarOwnerId == account.id) cookieJarOwnerId = null
        }
        saveAccounts()
        refreshRail()
        if (activeId == account.id) {
            switchTo(accounts.first().id)
        }
    }


    // ------------------------------------------- cookie-jar fallback mode
    //
    // Devices whose WebView lacks MULTI_PROFILE share one CookieManager
    // and one web storage across accounts, so switching used to keep the
    // previous account signed in. Fallback: each account owns a saved
    // cookie jar in SharedPreferences. A switch saves the outgoing
    // account's cookies, clears all cookies + web storage, restores the
    // target account's cookies, then reloads home — a brand-new account
    // has no saved cookies and lands on the login page, as it should.

    private fun saveCookieJar(accountId: String) {
        if (multiProfileSupported) return
        if (accounts.none { it.id == accountId }) return
        val manager = CookieManager.getInstance()
        val jar = JSONObject()
        for (host in CookieJar.HOSTS) {
            manager.getCookie("https://$host/")?.takeIf { it.isNotBlank() }
                ?.let { jar.put(host, it) }
        }
        val encoded = jar.toString()
        if (lastSavedJar[accountId] == encoded) return
        lastSavedJar[accountId] = encoded
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_COOKIES_PREFIX + accountId, encoded).apply()
    }

    private fun restoreCookieJar(accountId: String) {
        val raw = getSharedPreferences(PREFS, MODE_PRIVATE)
            .getString(KEY_COOKIES_PREFIX + accountId, null) ?: return
        val jar = try { JSONObject(raw) } catch (e: Exception) { return }
        val manager = CookieManager.getInstance()
        for (host in CookieJar.HOSTS) {
            val cookies = jar.optString(host)
            if (cookies.isBlank()) continue
            for ((url, value) in CookieJar.restoreCalls(host, cookies)) {
                manager.setCookie(url, value)
            }
        }
        manager.flush()
    }

    private fun swapCookieJar(fromId: String?, toId: String, done: () -> Unit) {
        // Only save when the jar really holds fromId's cookies; at process
        // start the owner is unknown and leftovers must not overwrite a
        // saved jar.
        if (fromId != null && cookieJarOwnerId == fromId) saveCookieJar(fromId)
        cookieJarOwnerId = null
        // localStorage / sessionStorage / IndexedDB are shared too and can
        // carry the previous account's state; login itself is cookie-based,
        // so wipe web storage wholesale. (HTTP cache is left alone.)
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            restoreCookieJar(toId)
            cookieJarOwnerId = toId
            done()
        }
    }

    private fun profileName(accountId: String): String = "account-$accountId"

    // -------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(accountId: String, loadHome: Boolean = true): WebView {
        val webView = WebView(this)
        if (multiProfileSupported) {
            // Must be set before the WebView is used so this account gets its
            // own cookie jar / storage, isolated from the other accounts.
            ProfileStore.getInstance().getOrCreateProfile(profileName(accountId))
            WebViewCompat.setProfile(webView, profileName(accountId))
        }
        webView.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Dark (or light, per system) before the first page frame, never
        // the WebView default white.
        webView.setBackgroundColor(themedColor(R.color.app_bg))
        accountLoading[accountId] = true
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            textZoom = 100
            // Native page: keep the device's own mobile UA (only the
            // WebView marker removed), so muse.ai serves its light
            // mobile layout instead of the heavy desktop page scaled
            // down to fit.
            userAgentString = userAgentString.replace("; wv", "")
        }
        with(webView.settings) {
            // Muse has its own dark appearance; algorithmic darkening on
            // the desktop page can mangle it, so keep it off.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, false)
            }
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            offscreenPreRaster = false
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            loadsImagesAutomatically = true
            blockNetworkLoads = false
            blockNetworkImage = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        // Downloads (APK, zip, ...) cannot be handled inside a WebView —
        // without this, tapping such a link silently does nothing.
        // Hand them to the system browser, which downloads the file.
        webView.setDownloadListener { url, _, _, _, _ ->
            openExternal(Uri.parse(url))
            Toast.makeText(this, "已交给浏览器下载", Toast.LENGTH_SHORT).show()
        }
        webView.webViewClient = AccountWebViewClient(accountId)
        webView.webChromeClient = AccountChromeClient()
        if (loadHome) webView.loadUrl(HOME_URL)
        return webView
    }

    /**
     * Apply (or clear) the optional local proxy for all WebViews.
     * ProxyController is global: it affects every WebView in the app.
     * Empty value restores the system default.
     */
    private fun applyProxy(proxy: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        try {
            val executor = Executor { runnable -> runnable.run() }
            if (proxy.isBlank()) {
                ProxyController.getInstance().clearProxyOverride(executor) {}
            } else {
                // No addDirect() fallback: with a proxy set, everything
                // (auth.muse.ai included) must go through it, never direct.
                val config = ProxyConfig.Builder()
                    .addProxyRule(proxy)
                    .build()
                ProxyController.getInstance().setProxyOverride(config, executor) {}
            }
        } catch (e: Exception) {
            // Bad proxy must never crash the app; page load will surface it.
        }
    }

    private fun isValidProxy(value: String): Boolean {
        val match = Regex("^(socks5://|socks://|http://|https://)?([A-Za-z0-9._-]+):([0-9]{1,5})$")
            .matchEntire(value.trim()) ?: return false
        val port = match.groupValues[3].toIntOrNull() ?: return false
        return port in 1..65535
    }

    private inner class AccountWebViewClient(
        private val accountId: String,
        private val isPopup: Boolean = false,
        /** Popup only: the tapped link went to the system browser. */
        private val onExternalOpened: (() -> Unit)? = null
    ) : WebViewClient() {
        private var retryCount = 0
        /** True while an in-app page (reconnecting / error) is displayed. */
        var showingError = false
            private set
        /**
         * True when the current main-frame load failed. The raw error page
         * also fires onPageFinished; without this flag that reset the retry
         * counter every time, so retries never ran out and the in-app error
         * page never appeared.
         */
        private var pageLoadFailed = false
        /** Invalidates pending retry/detect callbacks after a manual reload. */
        private var generation = 0
        /**
         * While the reconnect/error flow is showing its own in-app page,
         * keep the loading cover off so that page stays visible during
         * retries. Cleared on manual reload / proxy-detect success.
         */
        private var suppressOverlay = false
        /** Popup only: whether its first navigation already happened. */
        private var popupNavigated = false

        fun resetErrorState() {
            retryCount = 0
            showingError = false
            pageLoadFailed = false
            suppressOverlay = false
            generation++
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            val uri = request.url
            val scheme = uri.scheme?.lowercase()
            if (scheme == "about" || scheme == "data" || scheme == "blob" ||
                scheme == "javascript"
            ) {
                return false
            }
            if (scheme != "http" && scheme != "https") {
                openExternal(uri)
                return true
            }
            // A WebView cannot download files: an APK/zip/... link
            // tapped inside the page would silently do nothing. The
            // system browser downloads it instead.
            if (isDownloadUrl(uri)) {
                openExternal(uri)
                Toast.makeText(
                    this@MainActivity, "已交给浏览器下载", Toast.LENGTH_SHORT
                ).show()
                return true
            }
            // muse.ai and the sign-in providers stay inside the account
            // page, and so do redirects and page-initiated navigations
            // (the login flow depends on them). But a link the user
            // actually taps that leads elsewhere opens in the system
            // browser, like on desktop — it must not replace the chat
            // page or get trapped inside the app.
            val host = uri.host?.lowercase() ?: ""
            // In a popup (target=_blank / window.open) the first
            // navigation has no tap gesture of its own; if it leads
            // outside muse.ai and the sign-in providers it is an
            // external link, not a login window.
            val popupExternal = isPopup && !popupNavigated
            popupNavigated = true
            if (!isInternalHost(host) && !isAuthUrl(uri) &&
                !request.isRedirect && (request.hasGesture() || popupExternal)
            ) {
                openExternal(uri)
                onExternalOpened?.invoke()
                return true
            }
            if (showingError) resetErrorState() // user tapped 重新加载
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            // Only a real web navigation clears the failure flag; the
            // in-app reconnecting/error pages must not.
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                pageLoadFailed = false
                if (!isPopup && !suppressOverlay) setAccountLoading(accountId, true)
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            if (!request.isForMainFrame) return
            handleMainFrameFailure(view, request.url.toString())
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: android.webkit.WebResourceResponse
        ) {
            // A 5xx document is a failed load even though the network
            // worked; show the retry/error flow instead of a raw server
            // page. 4xx is left alone (the page may still be usable).
            if (!request.isForMainFrame) return
            if (errorResponse.statusCode < 500) return
            handleMainFrameFailure(view, request.url.toString())
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: android.webkit.SslErrorHandler,
            error: android.net.http.SslError
        ) {
            handler.cancel()
            handleMainFrameFailure(view, error.url ?: HOME_URL)
        }

        private fun handleMainFrameFailure(view: WebView, failedUrl: String) {
            if (failedUrl.startsWith("data:") || failedUrl.startsWith("about:")) return
            pageLoadFailed = true
            suppressOverlay = true
            if (!isPopup) setAccountLoading(accountId, false)
            if (showingError) return
            // Cover the raw ERR_ page right away with our own page.
            showInAppPage(view, reconnectingPageHtml())
            val gen = generation
            val canAutoDetect = !isPopup && ControlSettings.proxy.isBlank() &&
                !ControlSettings.proxyManual && !ControlSettings.autoProxyTried
            if (canAutoDetect) {
                // Likely the proxy/VPN rules miss auth.muse.ai and the direct
                // connection gets reset. Probe common local proxy ports once.
                autoDetectProxy { found ->
                    if (gen != generation) return@autoDetectProxy
                    if (found != null) {
                        resetErrorState()
                        view.loadUrl(HOME_URL)
                    } else {
                        scheduleRetryOrError(view, gen)
                    }
                }
            } else {
                scheduleRetryOrError(view, gen)
            }
        }

        private fun scheduleRetryOrError(view: WebView, gen: Int) {
            if (retryCount < 3) {
                val delay = 1000L shl retryCount // 1s, 2s, 4s
                retryCount++
                mainHandler.postDelayed({
                    if (gen != generation) return@postDelayed
                    showingError = false
                    pageLoadFailed = false
                    // Retry from home, not the stale auth URL that failed.
                    view.loadUrl(HOME_URL, mapOf("Cache-Control" to "no-cache"))
                }, delay)
            } else {
                showInAppPage(view, errorPageHtml())
            }
        }

        private fun showInAppPage(view: WebView, html: String) {
            showingError = true
            if (!isPopup) setAccountLoading(accountId, false)
            view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (!isPopup && accountId == activeId) updateNavButtons()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!multiProfileSupported) {
                CookieManager.getInstance().flush()
                if (!isPopup && accountId == activeId && cookieJarOwnerId == accountId) {
                    saveCookieJar(accountId)
                }
            }
            if (!isPopup && accountId == activeId) updateNavButtons()
            if (!pageLoadFailed && !showingError && url != null &&
                (url.startsWith("http://") || url.startsWith("https://"))
            ) {
                retryCount = 0
                suppressOverlay = false
                if (!isPopup) {
                    setAccountLoading(accountId, false)
                    onAccountPageSettled(accountId)
                }
            }
            if (showingError && !isPopup) {
                setAccountLoading(accountId, false)
                onAccountPageSettled(accountId)
            }
            if (!pageLoadFailed && url?.contains("muse.ai") == true) {
                injectDialogFix(view)
                if (!isPopup && accountId == activeId) {
                    mainHandler.postDelayed({
                        if (activeId == accountId) syncPageState(accountId, includeAvatar = true)
                    }, 1200)
                }
            }
        }
    }


    // ------------------------------------------------------ proxy detection

    /**
     * Probe common local proxy ports on 127.0.0.1 and apply the first one
     * that can CONNECT to auth.muse.ai:443. Runs on a background thread;
     * [onResult] is called on the main thread with the proxy rule applied
     * ("127.0.0.1:7890" or "socks5://127.0.0.1:10808"), or null.
     * Only loopback is contacted, and no user data is sent — just a CONNECT
     * handshake to check the proxy can reach the auth host.
     */
    private fun autoDetectProxy(onResult: (String?) -> Unit) {
        // Concurrent callers (error flow + Settings button) share one scan
        // and all get the real result, never a premature "not found".
        synchronized(proxyDetectCallbacks) {
            proxyDetectCallbacks.add(onResult)
            if (proxyDetecting) return
            proxyDetecting = true
        }
        ControlSettings.setAutoProxyTried()
        thread(name = "proxy-detect") {
            val found = try {
                detectLocalProxy()
            } catch (e: Exception) {
                null
            }
            mainHandler.post {
                val callbacks: List<(String?) -> Unit>
                synchronized(proxyDetectCallbacks) {
                    proxyDetecting = false
                    callbacks = proxyDetectCallbacks.toList()
                    proxyDetectCallbacks.clear()
                }
                if (found != null) {
                    ControlSettings.setProxy(found)
                    applyProxy(found)
                    proxyInputRef?.setText(found)
                    Toast.makeText(
                        this, "已自动使用本机代理 $found", Toast.LENGTH_LONG
                    ).show()
                }
                for (callback in callbacks) callback(found)
            }
        }
    }

    /** Scan ports in parallel; prefer the earliest port in the list. */
    private fun detectLocalProxy(): String? {
        val ports = listOf(
            7890, 7897, 10809, 10808, 2080, 1080,
            8080, 6152, 8118, 33210, 20171, 20172
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(ports.size)
        try {
            val futures = ports.map { port ->
                pool.submit<String?> {
                    when {
                        probeHttpProxy(port) -> "127.0.0.1:$port"
                        probeSocks5Proxy(port) -> "socks5://127.0.0.1:$port"
                        else -> null
                    }
                }
            }
            for (future in futures) {
                val result = try {
                    future.get(4, java.util.concurrent.TimeUnit.SECONDS)
                } catch (e: Exception) {
                    null
                }
                if (result != null) return result
            }
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeHttpProxy(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 700)
            socket.soTimeout = 900
            val out = socket.getOutputStream()
            out.write(
                ("CONNECT auth.muse.ai:443 HTTP/1.1\r\n" +
                    "Host: auth.muse.ai:443\r\n\r\n").toByteArray()
            )
            out.flush()
            val line = socket.getInputStream().bufferedReader().readLine() ?: ""
            line.contains(" 200")
        }
    } catch (e: Exception) {
        false
    }

    private fun probeSocks5Proxy(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 700)
            socket.soTimeout = 900
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())
            // Greeting: SOCKS5, one method, no authentication.
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = ByteArray(2)
            input.readFully(greeting)
            if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
                return@use false
            }
            // CONNECT auth.muse.ai:443 by domain name.
            val host = "auth.muse.ai".toByteArray()
            out.write(
                byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()) +
                    host + byteArrayOf(0x01, 0xBB.toByte())
            )
            out.flush()
            val head = ByteArray(4)
            input.readFully(head)
            if (head[0] != 0x05.toByte() || head[1] != 0x00.toByte()) {
                return@use false
            }
            // Drain the bound address so the handshake completes cleanly.
            val rest = when (head[3].toInt()) {
                0x01 -> 4 + 2
                0x03 -> input.readUnsignedByte() + 2
                0x04 -> 16 + 2
                else -> return@use false
            }
            input.readFully(ByteArray(rest))
            true
        }
    } catch (e: Exception) {
        false
    }

    /** In-app page shown while retrying / probing for a local proxy. */
    private fun reconnectingPageHtml(): String = inAppPageHtml(
        "正在重新连接…",
        "<p>页面没打开，正在自动重试，并检查本机有没有可用的代理。" +
            "稍等几秒，成功后会自动进入页面。</p>"
    )

    /** In-app error page in desktop colours; never show the raw ERR_ page. */
    private fun errorPageHtml(): String = inAppPageHtml(
        "连不上 muse.ai",
        "<p>页面加载失败，自动重试和本机代理探测都没成功。最常见的原因是" +
            "代理 / VPN 的规则没有覆盖 auth.muse.ai（直连会被重置）：" +
            "请把 *.muse.ai 加入代理规则，并把「Muse 多账号安卓版」加入" +
            "代理 / VPN 的应用列表；或者在软件的「设置」里填本机代理端口" +
            "（例如 127.0.0.1:7890），也可以点「自动探测」再试一次。</p>" +
            "<p>处理好后点下面按钮重新加载。</p>" +
            "<a href=\"$HOME_URL\">重新加载</a>"
    )

    private fun inAppPageHtml(title: String, bodyHtml: String): String {
        fun hex(res: Int) = String.format("#%06X", 0xFFFFFF and themedColor(res))
        return """
            <!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              body{margin:0;background:${hex(R.color.app_bg)};color:${hex(R.color.text_color)};
                   font-family:sans-serif;display:flex;align-items:center;justify-content:center;
                   min-height:100vh}
              .card{background:${hex(R.color.card_bg)};border:1px solid ${hex(R.color.border_color)};
                    border-radius:14px;padding:24px;max-width:520px;margin:20px}
              h1{font-size:20px;margin:0 0 10px}
              p{font-size:14px;line-height:1.7;color:${hex(R.color.muted_color)};margin:0 0 10px}
              a{display:inline-block;margin-top:8px;padding:9px 18px;border-radius:9px;
                background:${hex(R.color.primary_color)};color:#fff;text-decoration:none;font-size:14px}
            </style></head><body><div class="card">
            <h1>$title</h1>
            $bodyHtml
            </div></body></html>
        """.trimIndent()
    }

    private fun isInternalHost(host: String): Boolean =
        host == "muse.ai" || host.endsWith(".muse.ai")

    /** Sign-in providers whose pages must stay in the account WebView. */
    private fun isAuthUrl(uri: Uri): Boolean {
        val host = uri.host?.lowercase() ?: return false
        if (host in setOf(
                "accounts.google.com", "login.microsoftonline.com",
                "login.live.com", "appleid.apple.com", "idmsa.apple.com",
                "auth.openai.com", "auth.meta.com",
                "accountscenter.facebook.com"
            )
        ) {
            return true
        }
        // Only the login paths of these stay inside; a chat link to a
        // GitHub repo or a Facebook page is an external link.
        val path = uri.path?.lowercase() ?: ""
        return (host == "github.com" && path.startsWith("/login")) ||
            ((host == "www.facebook.com" || host == "facebook.com") &&
                (path.startsWith("/login") || path.startsWith("/dialog")))
    }

    private fun isDownloadUrl(uri: Uri): Boolean {
        val path = uri.path?.lowercase() ?: return false
        val extension = path.substringAfterLast('.', "")
        return extension in setOf(
            "apk", "zip", "rar", "7z", "tar", "gz", "exe", "msi", "dmg",
            "ipa", "pkg", "deb", "pdf", "doc", "docx", "xls", "xlsx",
            "ppt", "pptx", "mp4", "mp3", "wav", "mov", "iso"
        )
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            Toast.makeText(this, "没有可打开此链接的应用", Toast.LENGTH_SHORT).show()
        }
    }

    private inner class AccountChromeClient : WebChromeClient() {

        // OAuth / sign-in popups: open a child WebView in a dialog sharing
        // the same account profile, then close it when the flow finishes.
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message
        ): Boolean {
            val accountId = webViews.entries.firstOrNull { it.value == view }?.key
                ?: return false
            val popup = WebView(this@MainActivity)
            popup.setBackgroundColor(themedColor(R.color.app_bg))
            if (multiProfileSupported) {
                WebViewCompat.setProfile(popup, profileName(accountId))
            }
            @SuppressLint("SetJavaScriptEnabled")
            popup.settings.javaScriptEnabled = true
            popup.settings.domStorageEnabled = true
            popup.settings.loadWithOverviewMode = true
            popup.settings.useWideViewPort = true
            popup.settings.textZoom = 100
            popup.settings.mixedContentMode =
                android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(
                    popup.settings, false
                )
            }
            popup.settings.userAgentString = view.settings.userAgentString
            CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)

            var popupOpenedExternal = false
            val dialog = Dialog(
                this@MainActivity,
                android.R.style.Theme_Translucent_NoTitleBar
            )
            val popupCard = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(14))
                background = roundedBg(R.color.card_bg, 16, R.color.border_color)
            }
            val popupHeader = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            popupHeader.addView(panelText("登录", 16f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            popupHeader.addView(panelButton("关闭") { dialog.dismiss() })
            popupCard.addView(popupHeader)
            popup.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            popupCard.addView(popup)
            dialog.setContentView(popupCard)
            popup.setDownloadListener { url, _, _, _, _ ->
                popupOpenedExternal = true
                openExternal(Uri.parse(url))
                Toast.makeText(
                    this@MainActivity, "已交给浏览器下载", Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
            popup.webViewClient = AccountWebViewClient(
                accountId, isPopup = true,
                onExternalOpened = {
                    // The link opened in the system browser; close the
                    // popup without reloading the chat page behind it.
                    popupOpenedExternal = true
                    dialog.dismiss()
                }
            )
            popup.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView) {
                    // Dismiss listener destroys the popup and reloads.
                    dialog.dismiss()
                }
            }
            dialog.setOnDismissListener {
                CookieManager.getInstance().flush()
                // Destroy the popup WebView so it cannot keep running (or
                // leak) after the sign-in flow closes.
                popup.stopLoading()
                popup.destroy()
                // After a sign-in flow the account page reloads to pick
                // up the new login; after an external link it must not.
                if (!popupOpenedExternal) view.reload()
            }
            dialog.show()
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setDimAmount(0.55f)
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setLayout(
                    (resources.displayMetrics.widthPixels * 0.96).toInt(),
                    (resources.displayMetrics.heightPixels * 0.92).toInt()
                )
                setGravity(Gravity.CENTER)
            }
            val transport = resultMsg.obj as WebView.WebViewTransport
            transport.webView = popup
            resultMsg.sendToTarget()
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            val needed = mutableListOf<String>()
            for (resource in request.resources) {
                when (resource) {
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                            needed.add(Manifest.permission.RECORD_AUDIO)
                        }
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                        if (!hasPermission(Manifest.permission.CAMERA)) {
                            needed.add(Manifest.permission.CAMERA)
                        }
                }
            }
            if (needed.isEmpty()) {
                request.grant(request.resources)
            } else {
                pendingPermissionRequest?.deny()
                pendingPermissionRequest = request
                requestPermissions(needed.toTypedArray(), REQUEST_MEDIA)
            }
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams
        ): Boolean {
            this@MainActivity.filePathCallback?.onReceiveValue(null)
            this@MainActivity.filePathCallback = filePathCallback
            val intent = fileChooserParams.createIntent()
            return try {
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_FILE)
                true
            } catch (e: Exception) {
                this@MainActivity.filePathCallback = null
                false
            }
        }
    }

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MEDIA) return
        val request = pendingPermissionRequest ?: return
        pendingPermissionRequest = null
        val granted = request.resources.filter { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    hasPermission(Manifest.permission.RECORD_AUDIO)
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    hasPermission(Manifest.permission.CAMERA)
                else -> true
            }
        }
        if (granted.isEmpty()) {
            request.deny()
        } else {
            request.grant(granted.toTypedArray())
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE) return
        val callback = filePathCallback ?: return
        filePathCallback = null
        callback.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (panelOpen) {
            closeSettingsPanel()
            return
        }
        val webView = activeWebView()
        if (webView != null && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation changes the WebView width; system night-mode changes
        // matter when Muse follows the system. Re-check both. (uiMode and
        // orientation are in configChanges, so the activity is not
        // recreated and WebViews/logins survive.)
        if (panelOpen) {
            val scrollY = settingsPanel.scrollY
            openSettingsPanel()
            settingsPanel.post { settingsPanel.scrollTo(0, scrollY) }
        }
        container.post {
            for ((otherId, other) in webViews) placeAccountView(otherId, other)
        }
        activeId?.let { accountId ->
            mainHandler.postDelayed({
                if (ControlSettings.lastFrameThemeSource == "system" ||
                    ControlSettings.lastFrameTheme == null
                ) {
                    applyFrameTheme(systemDark())
                }
                syncPageState(accountId)
            }, 300)
        }
    }

    override fun onResume() {
        super.onResume()
        // Only resume the active WebView; multi-profile background views
        // are never paused, and cookie-jar background views must stay paused.
        activeWebView()?.onResume()
        updateSettingsDot()
        if (panelOpen && ::settingsPanel.isInitialized &&
            lastAccessEnabled != PhoneAccessibilityService.isEnabled
        ) {
            val scrollY = settingsPanel.scrollY
            openSettingsPanel()
            settingsPanel.post { settingsPanel.scrollTo(0, scrollY) }
        }
        lastAccessEnabled = PhoneAccessibilityService.isEnabled
    }

    override fun onPause() {
        // Deliberately no WebView.onPause(): accounts keep their live
        // connection while the app is in the background, so coming back
        // is seamless. Android may still kill the process under memory
        // pressure; logins are persisted either way.
        activeId?.let { if (cookieJarOwnerId == it) saveCookieJar(it) }
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        for (webView in webViews.values) webView.destroy()
        webViews.clear()
        super.onDestroy()
    }


    // --------------------------------------------------------- settings UI

    private fun toggleSettingsPanel() {
        if (panelOpen) closeSettingsPanel() else openSettingsPanel()
    }

    private fun openSettingsPanel() {
        panelOpen = true
        // Rebuilding the content (toggle flip, status refresh, coming
        // back from system settings) must not jump the scroll to top.
        val scrollY = if (::settingsPanel.isInitialized) settingsPanel.scrollY else 0
        lastAccessEnabled = PhoneAccessibilityService.isEnabled
        settingsPanel.removeAllViews()
        settingsPanel.addView(settingsContent())
        settingsPanel.visibility = View.VISIBLE
        if (scrollY > 0) settingsPanel.post { settingsPanel.scrollTo(0, scrollY) }
        updateSettingsDot()
    }

    private fun closeSettingsPanel() {
        panelOpen = false
        if (::settingsPanel.isInitialized) settingsPanel.visibility = View.GONE
    }

    private fun updateSettingsDot() {
        if (!::settingsDot.isInitialized) return
        val on = ControlSettings.allowControl && PhoneAccessibilityService.isEnabled
        (settingsDot.background as? GradientDrawable)?.setColor(
            themedColor(if (on) R.color.status_on else R.color.status_off)
        )
    }

    private fun buildSettingsPanel(): ScrollView = ScrollView(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(themedColor(R.color.app_bg))
        isVerticalScrollBarEnabled = false
    }

    private fun panelText(
        text: String, size: Float, bold: Boolean = false, muted: Boolean = false
    ): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setTextColor(themedColor(if (muted) R.color.muted_color else R.color.text_color))
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun panelCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = roundedBg(R.color.card_bg, 14, R.color.border_color)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, dp(14)) }
    }

    private fun switchRow(
        title: String,
        description: String,
        checked: Boolean,
        registerSwitch: ((Switch) -> Unit)? = null,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(panelText(title, 14f, bold = true))
        texts.addView(panelText(description, 12f, muted = true))
        val toggle = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }
        registerSwitch?.invoke(toggle)
        row.addView(texts)
        row.addView(toggle)
        return row
    }

    private fun panelButton(
        label: String, danger: Boolean = false, onClick: () -> Unit
    ): Button =
        Button(this).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            setTextColor(themedColor(if (danger) R.color.danger_color else R.color.text_color))
            background = roundedBg(R.color.button_bg, 9, R.color.border_color)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), dp(8), dp(4)) }
        }

    private fun buttonRow(vararg buttons: Button): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for (button in buttons) addView(button)
        }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }

    private fun settingsStatusText(): String = when {
        !McpServer.running ->
            "服务没起来${McpServer.lastError?.let { "（$it）" } ?: ""}，重启软件再试。"
        ControlSettings.allowControl && PhoneAccessibilityService.isEnabled ->
            "运行中 · 允许操控"
        ControlSettings.allowControl ->
            "运行中 · 操控开关已开，但无障碍服务未开启，还不能动手机"
        else -> "运行中 · 只看不动"
    }

    private fun settingsContent(): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(22), dp(26), dp(32))
            layoutParams = FrameLayout.LayoutParams(
                minOf(
                    dp(640) + dp(52),
                    resources.displayMetrics.widthPixels - dp(77)
                ),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        content.addView(panelText("设置", 20f, bold = true))
        val subtitle = panelText(
            "让每个账号的 Muse 看这台手机的屏幕、读界面内容，并操控点按和输入。" +
                "所有账号共用同一条通道和同一份令牌，不是只有某一个 Muse。点头像回到对话。",
            13f, muted = true
        )
        subtitle.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) }
        content.addView(subtitle)

        // Service status
        val statusCard = panelCard()
        statusCard.addView(panelText("服务状态", 14f, bold = true))
        statusTextView = panelText(settingsStatusText(), 14f)
        statusCard.addView(statusTextView)
        statusCard.addView(panelText(
            "服务在手机本机运行（端口 8765）。使用时保持软件打开；软件被系统清掉后服务会停，重新打开即可。",
            13f
        ))
        statusCard.addView(panelText(
            if (multiProfileSupported)
                "账号隔离：独立 profile（全部账号同时在线，切换不刷新、不掉线）"
            else
                "账号隔离：cookie 罐（这台设备的 WebView 不支持独立 profile，" +
                    "切换时换登录状态并重新加载，无法全部同时在线）",
            13f, muted = true
        ))
        content.addView(statusCard)

        // Control switches + emergency stop
        val controlCard = panelCard()
        controlCard.addView(switchRow(
            "允许 Muse 操控",
            "打开后，每个账号的 Muse 都能点按、滑动、输入。关掉后只能看，不能动。",
            ControlSettings.allowControl,
            registerSwitch = { allowControlSwitch = it }
        ) { value ->
            ControlSettings.setAllowControl(value)
            updateSettingsDot()
            statusTextView?.text = settingsStatusText()
        })
        controlCard.addView(switchRow(
            "每次操控前确认",
            "每一步都先弹窗问你。默认关，Muse 干活更连贯。",
            ControlSettings.confirmEach
        ) { value -> ControlSettings.setConfirmEach(value) })
        controlCard.addView(buttonRow(panelButton("立即急停", danger = true) {
            ControlSettings.emergencyStop()
            allowControlSwitch?.isChecked = false
            updateSettingsDot()
            statusTextView?.text = settingsStatusText()
            Toast.makeText(this, "已急停：操控开关已关", Toast.LENGTH_SHORT).show()
        }))
        content.addView(controlCard)

        // Accessibility
        val accessCard = panelCard()
        accessCard.addView(panelText("无障碍服务", 14f, bold = true))
        accessCard.addView(panelText(
            if (PhoneAccessibilityService.isEnabled) "已开启，Muse 可以看屏幕和操控。"
            else "未开启。操控手机需要它：点下面按钮去系统设置，打开「Muse 多账号安卓版」。",
            14f
        ))
        accessCard.addView(buttonRow(
            panelButton("开启无障碍服务") {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) {
                    Toast.makeText(this, "打不开系统设置", Toast.LENGTH_SHORT).show()
                }
            },
            panelButton("刷新状态") { openSettingsPanel() }
        ))
        content.addView(accessCard)

        // Avatar switch
        val avatarCard = panelCard()
        avatarCard.addView(switchRow(
            "头像显示用户头像",
            "打开时左侧显示每个账号的用户头像（抓不到时显示首字母）。关掉后左侧只显示首字母，已抓到的头像不会被删。",
            ControlSettings.showUserAvatar
        ) { value ->
            ControlSettings.setShowUserAvatar(value)
            refreshRail()
            if (value) activeId?.let { syncPageState(it) }
        })
        content.addView(avatarCard)

        // Local proxy (optional): for networks where muse.ai only works
        // through a proxy/VPN that does not cover this app.
        val proxyCard = panelCard()
        proxyCard.addView(panelText("本机代理", 14f, bold = true))
        proxyCard.addView(panelText(
            "网页打不开时，软件会自动探测本机常见代理端口并填到这里。" +
                "也可以自己填本机代理地址（例如 127.0.0.1:7890，SOCKS5 填 " +
                "socks5://127.0.0.1:10808）。保存后对软件里所有账号页面生效，" +
                "全部流量都走代理；清空则恢复系统默认，之后不再自动填。",
            13f, muted = true
        ))
        val proxyInput = EditText(this).apply {
            hint = "127.0.0.1:7890"
            setText(ControlSettings.proxy)
            setSingleLine(true)
            textSize = 14f
            setTextColor(themedColor(R.color.text_color))
            setHintTextColor(themedColor(R.color.muted_color))
            background = roundedBg(R.color.app_bg, 9, R.color.border_color)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(4) }
        }
        proxyInputRef = proxyInput
        proxyCard.addView(proxyInput)
        proxyCard.addView(buttonRow(
            panelButton("保存代理") {
                val value = proxyInput.text.toString().trim()
                when {
                    value.isEmpty() -> {
                        ControlSettings.setProxy("", manual = true)
                        applyProxy("")
                        Toast.makeText(this, "已清空代理，恢复系统默认", Toast.LENGTH_SHORT).show()
                        reloadActive()
                    }
                    !isValidProxy(value) ->
                        Toast.makeText(
                            this, "格式不对：填 host:port，例如 127.0.0.1:7890，" +
                                "SOCKS5 填 socks5://127.0.0.1:10808",
                            Toast.LENGTH_LONG
                        ).show()
                    else -> {
                        ControlSettings.setProxy(value, manual = true)
                        applyProxy(value)
                        Toast.makeText(this, "代理已保存", Toast.LENGTH_SHORT).show()
                        reloadActive()
                    }
                }
            },
            panelButton("自动探测") {
                Toast.makeText(this, "正在探测本机代理…", Toast.LENGTH_SHORT).show()
                autoDetectProxy { found ->
                    if (found != null) {
                        proxyInput.setText(found)
                        reloadActive()
                    } else {
                        Toast.makeText(
                            this,
                            "没探测到能连 auth.muse.ai 的本机代理：" +
                                "确认代理软件已打开，或手动填端口",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            },
            panelButton("清空") {
                proxyInput.setText("")
                ControlSettings.setProxy("", manual = true)
                applyProxy("")
                Toast.makeText(this, "已清空代理，恢复系统默认", Toast.LENGTH_SHORT).show()
                reloadActive()
            }
        ))
        content.addView(proxyCard)

        // Connection info
        val connectCard = panelCard()
        connectCard.addView(panelText("连接信息", 14f, bold = true))
        connectCard.addView(panelText(
            "令牌就是连接密码：没有它，谁都连不上这个服务。把地址和令牌一起给 Muse，" +
                "每个账号的 Muse 用同一份。不要发给别人。手机装 Tailscale 并登录同一账号后，" +
                "用它的 100.x 地址；没装时用同一局域网的地址。",
            13f
        ))
        val addresses = McpServer.localAddresses()
        if (addresses.isEmpty()) {
            connectCard.addView(panelText("还没拿到本机地址：连上 Wi-Fi 或 Tailscale 后点「刷新状态」。", 14f))
        } else {
            for (address in addresses) {
                connectCard.addView(panelText(address, 14f))
            }
        }
        connectCard.addView(buttonRow(
            panelButton("复制连接令牌") { copyToClipboard("令牌", ControlSettings.token) },
            panelButton("复制地址") {
                addresses.firstOrNull()?.let { copyToClipboard("地址", it) }
                    ?: Toast.makeText(this, "还没有地址", Toast.LENGTH_SHORT).show()
            },
            panelButton("更换令牌") {
                ControlSettings.rotateToken()
                Toast.makeText(this, "令牌已更换，旧令牌失效", Toast.LENGTH_SHORT).show()
            }
        ))
        content.addView(connectCard)
        return content
    }

    // -------------------------------------------------------------- avatar

    private fun decodeAvatar(account: Account): Bitmap? {
        val data = account.avatarBase64 ?: return null
        val hash = data.hashCode()
        avatarBitmapCache[account.id]?.let { (cachedHash, bitmap) ->
            if (cachedHash == hash) return bitmap
        }
        return try {
            val bytes = Base64.decode(data, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also {
                avatarBitmapCache[account.id] = hash to it
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun saveAvatarDataUrl(accountId: String, dataUrl: String) {
        val base64 = dataUrl.substringAfter(",", "")
        if (base64.isEmpty()) return
        thread(isDaemon = true) {
            try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@thread
                storeAvatar(accountId, bitmap)
            } catch (e: Exception) {
                // keep the previous avatar / initial letter
            }
        }
    }

    private fun downloadAvatar(accountId: String, url: String) {
        thread(isDaemon = true) {
            try {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                CookieManager.getInstance().getCookie("https://muse.ai/")?.let {
                    connection.setRequestProperty("Cookie", it)
                }
                connection.inputStream.use { stream ->
                    val bitmap = BitmapFactory.decodeStream(stream) ?: return@thread
                    storeAvatar(accountId, bitmap)
                }
            } catch (e: Exception) {
                // keep the previous avatar / initial letter
            }
        }
    }

    private fun storeAvatar(accountId: String, source: Bitmap) {
        val size = minOf(source.width, source.height)
        if (size <= 0) return
        val square = Bitmap.createBitmap(
            source, (source.width - size) / 2, (source.height - size) / 2, size, size
        )
        val scaled = Bitmap.createScaledBitmap(square, 128, 128, true)
        if (square !== source && square !== scaled) square.recycle()
        val stream = ByteArrayOutputStream()
        val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        scaled.compress(format, 85, stream)
        scaled.recycle()
        val encoded = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        mainHandler.post {
            val account = accounts.firstOrNull { it.id == accountId } ?: return@post
            if (account.avatarBase64 != encoded) {
                account.avatarBase64 = encoded
                saveAccounts()
                refreshRail()
            }
        }
    }

    companion object {
        const val DIALOG_FIX_JS = """
(function() {
  if (window.__museDlgFixV3) {
    window.__museDlgFixV3.schedule(true);
    return;
  }

  var STYLE_ID = '__muse_dlg_fix_v3_css';
  var CSS_TEXT = [
    '[role="dialog"]:not([data-side]):not([data-radix-popper-content-wrapper] *):not([data-floating-ui-portal] *),',
    '[aria-modal="true"]:not([role="menu"]):not([role="listbox"]):not([role="tooltip"]):not([data-side]){',
      'position:fixed!important;left:50%!important;top:50%!important;',
      'right:auto!important;bottom:auto!important;margin:0!important;',
      'translate:none!important;transform-origin:center center!important;',
      'transform:translate(-50%,-50%) scale(var(--muse-dlg-scale,1))!important;',
      'min-height:0!important;',
      'height:var(--muse-dlg-h,auto)!important;',
      'max-height:var(--muse-dlg-maxh,88dvh)!important;',
      'box-sizing:border-box!important;overscroll-behavior:contain!important;',
    '}',
    '.muse-dlg-managed,.muse-dlg-managed *{box-sizing:border-box;}',
    '.muse-dlg-managed div,.muse-dlg-managed main,.muse-dlg-managed section,.muse-dlg-managed article{min-width:0;}',
    '.muse-dlg-scaled{',
      'width:var(--muse-dlg-w)!important;',
      'max-width:none!important;',
    '}',
    '.muse-dlg-single{',
      'overflow-y:auto!important;overflow-x:hidden!important;',
      '-webkit-overflow-scrolling:touch;',
    '}',
    '.muse-dlg-has-twocol{',
      'overflow:hidden!important;',
    '}',
    '.muse-dlg-vroot{',
      'display:flex!important;flex-direction:column!important;',
    '}',
    '.muse-dlg-vchain{',
      'display:flex!important;flex-direction:column!important;',
      'flex:1 1 auto!important;min-height:0!important;height:100%!important;',
      'max-height:var(--muse-dlg-maxh,88dvh)!important;overflow:hidden!important;',
    '}',
    '.muse-dlg-twocol{',
      'min-height:0!important;',
      'max-height:var(--muse-dlg-pane-maxh,var(--muse-dlg-maxh,88dvh))!important;',
      'overflow:hidden!important;',
    '}',
    '.muse-dlg-twocol:not(.muse-dlg-managed){',
      'flex:1 1 auto!important;height:100%!important;',
    '}',
    '.muse-dlg-twocol>*{',
      'min-height:0!important;',
      'max-height:var(--muse-dlg-pane-maxh,var(--muse-dlg-maxh,88dvh))!important;',
      'overflow-y:auto!important;overscroll-behavior:contain!important;',
      '-webkit-overflow-scrolling:touch;',
    '}',
    '.muse-dlg-unclamp{',
      'min-height:0!important;height:auto!important;',
    '}',
    '[role="alertdialog"],dialog[open]{',
      'max-width:94vw;min-height:0!important;max-height:var(--muse-dlg-maxh,88dvh)!important;',
      'overflow:auto!important;box-sizing:border-box!important;',
    '}'
  ].join('');

  var oldSt = document.getElementById('__muse_dlg_fix_v2_css');
  if (oldSt) oldSt.remove();
  if (!document.getElementById(STYLE_ID)) {
    var st = document.createElement('style');
    st.id = STYLE_ID;
    st.textContent = CSS_TEXT;
    (document.head || document.documentElement).appendChild(st);
  }

  var DLG_SEL = '[role="dialog"],[aria-modal="true"],[role="alertdialog"],dialog[open]';
  var MANAGED_CLS = [
    'muse-dlg-scaled', 'muse-dlg-single', 'muse-dlg-has-twocol',
    'muse-dlg-vroot', 'muse-dlg-twocol'
  ];

  function isExcluded(el) {
    var role = (el.getAttribute('role') || '').toLowerCase();
    if (role === 'menu' || role === 'listbox' || role === 'tooltip' || role === 'combobox') return true;
    if (el.hasAttribute('data-side')) return true;
    if (el.closest('[data-radix-popper-content-wrapper],[data-floating-ui-portal]')) return true;
    if (el.querySelector('[role="dialog"],[aria-modal="true"]')) return true;
    return false;
  }

  function clearSubMarks(dlg) {
    for (var i = 0; i < MANAGED_CLS.length; i++) dlg.classList.remove(MANAGED_CLS[i]);
    var marked = dlg.querySelectorAll('.muse-dlg-vchain,.muse-dlg-twocol,.muse-dlg-unclamp');
    for (var j = 0; j < marked.length; j++) {
      marked[j].classList.remove('muse-dlg-vchain', 'muse-dlg-twocol', 'muse-dlg-unclamp');
    }
    dlg.style.removeProperty('--muse-dlg-scale');
    dlg.style.removeProperty('--muse-dlg-w');
    dlg.style.removeProperty('--muse-dlg-h');
    dlg.style.removeProperty('--muse-dlg-maxh');
    dlg.style.removeProperty('--muse-dlg-pane-maxh');
  }

  /** Neutralize viewport-height traps (min-height/height: 100dvh/100vh) inside dialog. */
  function unclampTallContainers(root, vh, skipEl) {
    var threshold = Math.floor(vh * 0.85);
    var queue = [];
    for (var k = 0; k < root.children.length; k++) queue.push({ el: root.children[k], d: 1 });
    var head = 0;
    while (head < queue.length && head < 80) {
      var cur = queue[head++];
      var el = cur.el;
      if (el.nodeType !== 1 || el === skipEl) continue;
      if (el.offsetHeight >= threshold) {
        var cs = getComputedStyle(el);
        var mh = parseFloat(cs.minHeight) || 0;
        var h = parseFloat(cs.height) || 0;
        if (mh >= threshold || (cs.overflowY === 'visible' && h >= threshold && el.scrollHeight <= h + 4)) {
          el.classList.add('muse-dlg-unclamp');
        }
      }
      if (cur.d < 4) {
        for (var c = 0; c < el.children.length; c++) {
          queue.push({ el: el.children[c], d: cur.d + 1 });
        }
      }
    }
  }

  function findTwoCol(dlg) {
    var queue = [{ el: dlg, d: 0 }];
    var head = 0;
    while (head < queue.length && head < 40) {
      var cur = queue[head++];
      var el = cur.el;
      if (el.children.length >= 2) {
        var cols = [];
        for (var j = 0; j < el.children.length && cols.length < 3; j++) {
          var ch = el.children[j];
          if (ch.nodeType !== 1) continue;
          var chCs = getComputedStyle(ch);
          if (chCs.display === 'none' || chCs.position === 'absolute' || chCs.position === 'fixed') continue;
          var cr = ch.getBoundingClientRect();
          if (cr.height >= 120 && cr.width > 0) cols.push({ el: ch, r: cr });
        }
        if (cols.length >= 2 && cols[0].r.width >= 100 && cols[0].r.right <= cols[1].r.left + 8) {
          return { container: el, left: cols[0] };
        }
      }
      if (cur.d < 4) {
        for (var i = 0; i < el.children.length; i++) {
          var child = el.children[i];
          if (child.nodeType === 1) queue.push({ el: child, d: cur.d + 1 });
        }
      }
    }
    return null;
  }

  function fitDialog(dlg, force) {
    if (!dlg || !dlg.isConnected || isExcluded(dlg)) return false;
    var cs = getComputedStyle(dlg);
    if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) === 0) return false;

    var vw = document.documentElement.clientWidth || window.innerWidth;
    var vh = document.documentElement.clientHeight || window.innerHeight;
    var vpKey = vw + 'x' + vh;

    /* Fast path: already fitted for this viewport and still inside bounds. */
    if (!force && dlg.__museVp === vpKey && dlg.classList.contains('muse-dlg-managed')) {
      var curRect = dlg.getBoundingClientRect();
      var inBounds = curRect.top >= -1 && curRect.bottom <= vh + 1 &&
        curRect.left >= -1 && curRect.right <= vw + 1;
      var tw = dlg.__museTwoCol;
      var twAlive = !tw || (tw.isConnected && tw.classList.contains('muse-dlg-twocol'));
      if (inBounds && twAlive && dlg.scrollWidth <= dlg.clientWidth + 2) {
        if (tw) unclampTallContainers(tw, vh, null);
        return false;
      }
    }

    var wasManaged = dlg.classList.contains('muse-dlg-managed');
    clearSubMarks(dlg);
    dlg.classList.add('muse-dlg-managed');

    var availW = Math.max(200, Math.floor(vw * 0.94));
    var availH = Math.max(240, Math.floor(vh * 0.88));

    /* Clear 100dvh traps before measuring natural layout size. */
    unclampTallContainers(dlg, vh, null);

    var dRect = dlg.getBoundingClientRect();
    if (dRect.width < 40 || dRect.height < 40) return false;

    var twoColInfo = findTwoCol(dlg);
    var hasTwoCol = !!twoColInfo;
    var leftColW = hasTwoCol ? Math.round(twoColInfo.left.r.width) : 0;

    var maxRight = dRect.right;
    var maxInnerW = Math.max(dRect.width, dlg.scrollWidth);

    /* Measure width overflow on structural containers & tables without thrashing leaf divs. */
    var queue = [{ el: dlg, d: 0 }];
    var head = 0;
    while (head < queue.length && head < 120) {
      var item = queue[head++];
      var el = item.el;
      if (item.d > 0) {
        var r = el.getBoundingClientRect();
        if (r.width >= 1 && r.height >= 1) {
          var sw = el.scrollWidth;
          var effW = r.width;
          if (sw > r.width + 2) {
            var ecs = getComputedStyle(el);
            if (ecs.overflowX !== 'auto' && ecs.overflowX !== 'scroll') effW = sw;
          }
          var rightEdge = r.left + effW;
          if (rightEdge > maxRight) maxRight = rightEdge;
          if (effW > maxInnerW) maxInnerW = effW;
        }
      }
      if (item.d < 5) {
        for (var i = 0; i < el.children.length; i++) {
          var ch = el.children[i];
          if (ch.nodeType === 1) queue.push({ el: ch, d: item.d + 1 });
        }
      }
    }
    var tables = dlg.querySelectorAll('table,form');
    for (var t = 0; t < tables.length; t++) {
      var tr = tables[t].getBoundingClientRect();
      var twW = Math.max(tr.width, tables[t].scrollWidth);
      if (tr.left + twW > maxRight) maxRight = tr.left + twW;
      if (twW > maxInnerW) maxInnerW = twW;
    }

    var needW = Math.ceil(Math.max(maxInnerW, maxRight - dRect.left));
    if (hasTwoCol) {
      var minTwoColW = Math.min(840, Math.max(720, leftColW + 500));
      if (needW < minTwoColW) needW = minTwoColW;
    }
    needW = Math.min(needW, 960);

    var scale = 1;
    if (needW > availW) {
      scale = Math.max(0.32, Math.min(1, +(availW / needW).toFixed(4)));
      dlg.style.setProperty('--muse-dlg-w', needW + 'px');
      dlg.classList.add('muse-dlg-scaled');
    } else if (needW > dRect.width + 2) {
      dlg.style.setProperty('--muse-dlg-w', needW + 'px');
      dlg.classList.add('muse-dlg-scaled');
    }

    var unscaledMaxH = Math.floor(availH / scale);
    dlg.style.setProperty('--muse-dlg-scale', String(scale));
    dlg.style.setProperty('--muse-dlg-maxh', unscaledMaxH + 'px');

    if (hasTwoCol) {
      var twEl = twoColInfo.container;
      var leftEl = twoColInfo.left.el;
      var leftNaturalH = Math.max(Math.ceil(leftEl.scrollHeight), Math.ceil(twoColInfo.left.r.height));
      var chromeH = twEl === dlg ? 0 : Math.max(0, Math.round(twEl.getBoundingClientRect().top - dRect.top));

      dlg.classList.add('muse-dlg-has-twocol');
      if (twEl !== dlg) {
        dlg.classList.add('muse-dlg-vroot');
        var p = twEl.parentElement;
        while (p && p !== dlg) {
          p.classList.add('muse-dlg-vchain');
          p = p.parentElement;
        }
      }
      twEl.classList.add('muse-dlg-twocol');
      unclampTallContainers(twEl, vh, null);

      if (scale === 1) {
        /* Lock two-column Settings height on wide screens so tab switches never jump. */
        var targetH = Math.min(availH, Math.max(leftNaturalH + chromeH + 16, Math.min(680, availH)));
        dlg.style.setProperty('--muse-dlg-h', targetH + 'px');
        dlg.style.setProperty('--muse-dlg-pane-maxh', Math.max(180, targetH - chromeH) + 'px');
      } else {
        dlg.style.setProperty('--muse-dlg-pane-maxh', Math.max(180, unscaledMaxH - chromeH) + 'px');
      }
      dlg.__museTwoCol = twEl;
    } else {
      dlg.classList.add('muse-dlg-single');
      dlg.__museTwoCol = null;
    }

    dlg.__museVp = vpKey;
    return !wasManaged;
  }

  function fitAll(force) {
    var first = document.querySelector(DLG_SEL);
    if (!first) return false;
    var list = document.querySelectorAll(DLG_SEL);
    var foundNew = false;
    for (var i = 0; i < list.length; i++) {
      if (fitDialog(list[i], force)) foundNew = true;
    }
    return foundNew;
  }

  var rafId = 0, timerId = 0, pendingForce = false;
  function schedule(force) {
    if (force) pendingForce = true;
    if (!rafId) {
      rafId = requestAnimationFrame(function() {
        var doForce = pendingForce;
        rafId = 0;
        pendingForce = false;
        var foundNew = fitAll(doForce);
        /* Only run the 180ms settle pass on newly mounted dialogs or resize. */
        if (foundNew || doForce) {
          clearTimeout(timerId);
          timerId = setTimeout(function() { fitAll(false); }, 180);
        }
      });
    }
  }

  document.addEventListener('click', function() { schedule(false); }, { capture: true, passive: true });
  window.addEventListener('resize', function() { schedule(true); }, { passive: true });

  window.__museDlgFixV3 = { fitAll: fitAll, schedule: schedule };
  schedule(true);
})();
"""

        private const val HOME_URL = "https://muse.ai/"
        private const val PREFS = "accounts"
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE = "active_id"
        private const val KEY_COOKIES_PREFIX = "cookies_"
        private const val REQUEST_FILE = 1001
        private const val REQUEST_MEDIA = 1002

        // Desktop palettes, same values as res/values(-night)/colors.xml.
        // Kept in code because the frame follows the Muse page appearance,
        // which can differ from the system night mode the resources use.
        private val LIGHT_PALETTE = Palette(
            appBg = Color.parseColor("#F3F4F6"),
            railBg = Color.parseColor("#ECEEF1"),
            cardBg = Color.parseColor("#FFFFFF"),
            border = Color.parseColor("#D7DBE0"),
            text = Color.parseColor("#2B2F36"),
            muted = Color.parseColor("#6B7280"),
            buttonBg = Color.parseColor("#FFFFFF"),
            buttonHover = Color.parseColor("#EEF1F4"),
            primary = Color.parseColor("#41627F"),
            active = Color.parseColor("#5F84A3"),
            danger = Color.parseColor("#B07070")
        )
        private val DARK_PALETTE = Palette(
            appBg = Color.parseColor("#202124"),
            railBg = Color.parseColor("#24262A"),
            cardBg = Color.parseColor("#2B2D31"),
            border = Color.parseColor("#3A3D42"),
            text = Color.parseColor("#E8EAED"),
            muted = Color.parseColor("#A8ADB5"),
            buttonBg = Color.parseColor("#303338"),
            buttonHover = Color.parseColor("#383B41"),
            primary = Color.parseColor("#41627F"),
            active = Color.parseColor("#7D9DB8"),
            danger = Color.parseColor("#C08A8A")
        )

        // Muse appearance detection, ported from the desktop app:
        // localStorage theme/appearance/color-mode keys first, then
        // class/data markers, computed color-scheme, background luminance.
        // Returns "theme|stored", e.g. "light|light" or "dark|system".
        private val THEME_SCRIPT = """
            (() => {
              let stored = null;
              try {
                for (let i = 0; i < localStorage.length; i += 1) {
                  const key = localStorage.key(i) || '';
                  if (!/theme|appearance|color[-_ ]?mode/i.test(key)) continue;
                  const value = String(localStorage.getItem(key) || '').toLowerCase();
                  if (value.includes('system')) stored = 'system';
                  else if (value.includes('dark')) stored = 'dark';
                  else if (value.includes('light')) stored = 'light';
                  if (stored) break;
                }
              } catch (e) {}
              if (stored === 'dark' || stored === 'light') return stored + '|' + stored;
              const root = document.documentElement;
              const body = document.body;
              const marker = [
                root.className, (body && body.className) || '',
                root.dataset.theme || '', root.dataset.mode || '',
                root.dataset.appearance || '',
                (body && body.dataset.theme) || '',
                (body && body.dataset.mode) || '',
                (body && body.dataset.appearance) || ''
              ].join(' ').toLowerCase();
              if (/(^|\s)(dark|theme-dark|dark-mode)(\s|$)/.test(marker)) {
                return 'dark|' + (stored || '');
              }
              if (/(^|\s)(light|theme-light|light-mode)(\s|$)/.test(marker)) {
                return 'light|' + (stored || '');
              }
              const scheme = getComputedStyle(root).colorScheme || '';
              if (scheme.includes('dark') && !scheme.includes('light')) {
                return 'dark|' + (stored || '');
              }
              if (scheme.includes('light') && !scheme.includes('dark')) {
                return 'light|' + (stored || '');
              }
              const parse = (value) => {
                const match = String(value || '')
                  .match(/rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/);
                if (!match || Number(match[4] == null ? 1 : match[4]) === 0) return null;
                const r = Number(match[1]), g = Number(match[2]), b = Number(match[3]);
                return (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255;
              };
              let luminance = parse(getComputedStyle(body || root).backgroundColor);
              if (luminance === null) {
                luminance = parse(getComputedStyle(root).backgroundColor);
              }
              if (luminance === null) return '|' + (stored || '');
              return (luminance < 0.45 ? 'dark' : 'light') + '|' + (stored || '');
            })()
        """.trimIndent()

        // Simplified port of the desktop avatar detector (v4 evidence rules),
        // filtering cheap attributes before getBoundingClientRect() and caching
        // the last source URL in JS to avoid repeated Canvas PNG encodes.
        private fun buildAvatarScript(force: Boolean): String = """
            (() => {
              const bad = /logo|favicon|emoji|sticker|badge|space-icon|game-icon|github|octocat/i;
              const candidates = [];
              const consider = (el, src) => {
                if (!src || bad.test(src)) return;
                if (el.tagName === 'IMG' && (!el.complete || el.naturalWidth === 0)) return;
                let ancestorText = '';
                let node = el;
                for (let i = 0; i < 6 && node; i++) {
                  ancestorText += ' ' + (node.className || '') + ' ' +
                    (node.getAttribute && (node.getAttribute('aria-label') || '')) + ' ' +
                    (node.getAttribute && (node.getAttribute('data-testid') || ''));
                  node = node.parentElement;
                }
                if (/message|conversation|chat-bubble|markdown|prose/i.test(ancestorText)) return;
                const text = (src + ' ' + (el.alt || '') + ' ' + ancestorText).toLowerCase();
                if (bad.test(text)) return;
                const accountContext = /profile|account|settings|personal|个人|账户|账号|设置|我的/.test(text);
                const knownHost = /googleusercontent|fbcdn|gravatar|cloudfront|amazonaws/.test(text);
                const avatarPath = ['/avatar/','/profile/','/photo/','/user/','/avatars/','/profiles/','/picture/']
                  .some(p => src.toLowerCase().includes(p));
                if (!accountContext && !knownHost && !avatarPath) return;
                if (el.closest && el.closest('[class*="message"],[class*="conversation"],[role="article"],[role="log"]')) return;
                const r = el.getBoundingClientRect();
                if (r.width < 20 || r.width > 96 || r.height < 20 || r.height > 96) return;
                if (Math.abs(r.width - r.height) > r.width * 0.35) return;
                if (r.bottom < 0 || r.top > innerHeight || r.right < 0 || r.left > innerWidth) return;
                let score = 0;
                if (accountContext) score += 70;
                if (knownHost) score += 60;
                if (avatarPath) score += 45;
                if (/avatar|profile|headshot|user[-_ ]?(photo|picture|image)/.test(text)) score += 40;
                if (r.left < innerWidth * 0.25 || r.top < 100 || r.bottom > innerHeight - 130) score += 25;
                else score -= 30;
                candidates.push({ el, src, score });
              };
              const imgs = document.querySelectorAll('img');
              for (let i = 0; i < imgs.length; i++) {
                consider(imgs[i], imgs[i].currentSrc || imgs[i].src);
              }
              const bgs = document.querySelectorAll('[style*="background"]');
              for (let i = 0; i < bgs.length; i++) {
                const bg = bgs[i].style.backgroundImage || '';
                const m = bg.match(/url\\(["']?(https:[^"')]+)["']?\\)/);
                if (m) consider(bgs[i], m[1]);
              }
              candidates.sort((a, b) => b.score - a.score);
              const best = candidates[0];
              if (!best || best.score < 60) return JSON.stringify({ url: '' });
              if (!${if (force) "true" else "false"} && window.__museLastAvatarSrc === best.src) {
                return JSON.stringify({ url: '' });
              }
              window.__museLastAvatarSrc = best.src;
              if (best.el.tagName === 'IMG') {
                try {
                  const c = document.createElement('canvas');
                  c.width = 128; c.height = 128;
                  c.getContext('2d').drawImage(best.el, 0, 0, 128, 128);
                  return JSON.stringify({ url: c.toDataURL('image/png') });
                } catch (e) { /* cross-origin: fall back to URL download */ }
              }
              return JSON.stringify({ url: best.src });
            })()
        """.trimIndent()

        private val THEME_ONLY_SCRIPT =
            "(() => JSON.stringify({t: " + THEME_SCRIPT + ", a: ''}))()"

        private val PAGE_STATE_SCRIPT =
            "(() => JSON.stringify({t: " + THEME_SCRIPT +
                ", a: " + buildAvatarScript(force = false) + "}))()"

        private val PAGE_STATE_FORCE_AVATAR_SCRIPT =
            "(() => JSON.stringify({t: " + THEME_SCRIPT +
                ", a: " + buildAvatarScript(force = true) + "}))()"
    }
}


/** Drawn rail icons (plus / chevrons / reload / monitor), no glyph fonts. */
private class RailIconView(
    context: Context,
    private val kind: Int,
    private val color: Int
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        paint.strokeWidth = w * 0.09f
        when (kind) {
            PLUS -> {
                canvas.drawLine(w * 0.5f, h * 0.22f, w * 0.5f, h * 0.78f, paint)
                canvas.drawLine(w * 0.22f, h * 0.5f, w * 0.78f, h * 0.5f, paint)
            }
            BACK -> drawChevron(canvas, w, h, forward = false)
            FORWARD -> drawChevron(canvas, w, h, forward = true)
            RELOAD -> {
                val rect = RectF(w * 0.2f, h * 0.2f, w * 0.8f, h * 0.8f)
                canvas.drawArc(rect, -60f, 300f, false, paint)
                val path = Path().apply {
                    moveTo(w * 0.82f, h * 0.12f)
                    lineTo(w * 0.8f, h * 0.34f)
                    lineTo(w * 0.6f, h * 0.24f)
                }
                canvas.drawPath(path, paint)
            }
            MONITOR -> {
                val rect = RectF(w * 0.08f, h * 0.16f, w * 0.92f, h * 0.74f)
                canvas.drawRoundRect(rect, w * 0.08f, w * 0.08f, paint)
                canvas.drawLine(w * 0.5f, h * 0.74f, w * 0.5f, h * 0.88f, paint)
                canvas.drawLine(w * 0.3f, h * 0.9f, w * 0.7f, h * 0.9f, paint)
            }
        }
    }

    private fun drawChevron(canvas: Canvas, w: Float, h: Float, forward: Boolean) {
        val path = Path()
        if (forward) {
            path.moveTo(w * 0.38f, h * 0.22f)
            path.lineTo(w * 0.64f, h * 0.5f)
            path.lineTo(w * 0.38f, h * 0.78f)
        } else {
            path.moveTo(w * 0.62f, h * 0.22f)
            path.lineTo(w * 0.36f, h * 0.5f)
            path.lineTo(w * 0.62f, h * 0.78f)
        }
        canvas.drawPath(path, paint)
    }

    companion object {
        const val PLUS = 0
        const val BACK = 1
        const val FORWARD = 2
        const val RELOAD = 3
        const val MONITOR = 4
    }
}

/** ScrollView that leaves room for the fixed rail buttons below it. */
private class CappedScrollView(
    context: Context,
    private val reservedPx: Int
) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = MeasureSpec.getSize(heightMeasureSpec)
        // On short landscape screens reserving the full button column
        // would leave the account list almost no height; cap the reserve.
        val reserve = minOf(reservedPx, (height * 0.45f).toInt())
        val available = height - reserve
        val capped = if (available > 0) {
            MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
        } else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, capped)
    }
}
