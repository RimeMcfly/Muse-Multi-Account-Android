package com.rimemcfly.musemultiaccountandroid

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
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
 * account keeps its own cookies/storage and stays signed in. On WebViews
 * without multi-profile support all accounts share one profile and only one
 * Muse login can be kept at a time (see README).
 */
class MainActivity : Activity() {

    private data class Account(val id: String, var name: String, var avatarBase64: String? = null)

    private val accounts = mutableListOf<Account>()
    private val webViews = mutableMapOf<String, WebView>()
    private var activeId: String? = null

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
    private val avatarRefresh = object : Runnable {
        override fun run() {
            activeId?.let { captureAvatar(it) }
            mainHandler.postDelayed(this, 30_000)
        }
    }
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
    private var themeSyncInFlight = false
    private val themeSync = object : Runnable {
        override fun run() {
            activeId?.let { accountId ->
                webViews[accountId]?.let { injectPageFix(it) }
                detectFrameTheme(accountId)
            }
            mainHandler.postDelayed(this, 2_000)
        }
    }

    @Volatile private var proxyDetecting = false
    private val proxyDetectCallbacks = mutableListOf<(String?) -> Unit>()
    private var proxyInputRef: EditText? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null

    private val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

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
        mainHandler.postDelayed(avatarRefresh, 30_000)
        mainHandler.postDelayed(themeSync, 2_000)
    }

    /** AlertDialog in the frame's current (Muse) appearance. */
    private fun dialogBuilder(): AlertDialog.Builder = AlertDialog.Builder(
        this,
        if (frameDark) android.R.style.Theme_Material_Dialog_NoActionBar
        else android.R.style.Theme_Material_Light_Dialog_NoActionBar
    )

    /** Per-action confirmation dialog, called from the MCP server thread. */
    private fun confirmControlAction(action: String): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        var allowed = false
        var dialog: AlertDialog? = null
        mainHandler.post {
            dialog = dialogBuilder()
                .setTitle("Muse 想操控手机")
                .setMessage("$action\n\n每个账号的 Muse 共用同一条通道。允许吗？")
                .setPositiveButton("允许") { _, _ -> allowed = true; latch.countDown() }
                .setNegativeButton("拒绝") { _, _ -> latch.countDown() }
                .setOnCancelListener { latch.countDown() }
                .show()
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
        window.setBackgroundDrawable(ColorDrawable(palette.railBg))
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
     * Switch the whole frame (rail, cards, buttons, settings panel, loading
     * cover, status bar) to the given appearance. Only the native chrome is
     * rebuilt: WebViews are detached and re-attached untouched, so pages do
     * not reload and logins are kept.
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
        val detached = webViews.values.toList()
        for (webView in detached) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.setBackgroundColor(palette.appBg)
        }
        buildUi()
        for ((id, webView) in webViews) {
            webView.visibility = if (id == activeId) View.VISIBLE else View.GONE
            container.addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        applyWindowColors()
        refreshLoadingOverlay()
        if (wasPanelOpen) {
            openSettingsPanel()
            if (proxyDraft != null) proxyInputRef?.setText(proxyDraft)
            settingsPanel.post { settingsPanel.scrollTo(0, panelScrollY) }
        }
    }

    /**
     * Detect the active account's Muse appearance (same logic as the
     * desktop app) and sync the frame to it. An explicit Muse light/dark
     * choice wins over the system; "system" in Muse means follow Android.
     */
    private fun detectFrameTheme(accountId: String) {
        if (themeSyncInFlight || accountId != activeId) return
        val webView = webViews[accountId] ?: return
        val url = webView.url ?: return
        if (!url.contains("muse.ai")) return
        themeSyncInFlight = true
        webView.evaluateJavascript(THEME_SCRIPT) { result ->
            themeSyncInFlight = false
            if (accountId != activeId) return@evaluateJavascript
            val parts = (result ?: "").trim().trim('"').split("|")
            val theme = parts.getOrNull(0)?.takeIf { it == "dark" || it == "light" }
            val stored = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
            val source: String
            val dark: Boolean
            if (stored == "system") {
                source = "system"
                dark = systemDark()
            } else {
                if (theme == null) return@evaluateJavascript
                source = theme
                dark = theme == "dark"
            }
            accountThemes[accountId] = dark to source
            ControlSettings.setLastFrameTheme(
                theme ?: if (dark) "dark" else "light", source
            )
            applyFrameTheme(dark)
        }
    }

    /**
     * Make muse.ai lay out as a desktop page and keep its dialogs (the
     * in-page Settings sheet especially) fully on screen.
     *
     * Viewport: force a desktop layout width, scaled to fit the WebView.
     *  - WebView at least 1280dp wide: already desktop width, leave the
     *    page at device-width / scale 1 (no shrinking).
     *  - 600dp and up (landscape tablet/phone): width=1280 with
     *    initial-scale = widthDp/1280, so the full desktop layout fits;
     *    on the reported ~1200dp-wide screen that is scale ~0.94, text
     *    stays readable.
     *  - Under 600dp (portrait phone): width=1024 instead, so text does
     *    not shrink to a quarter; the dialog CSS below still keeps
     *    Settings complete and scrollable.
     * A MutationObserver on <head> plus a 1s re-check re-applies the meta
     * if the SPA rewrites it. The CSS caps dialog size to the viewport
     * with internal scrolling, so no dialog is cut off at the bottom.
     */
    private fun injectPageFix(webView: WebView) {
        val url = webView.url ?: return
        if (!url.contains("muse.ai")) return
        val density = resources.displayMetrics.density
        val widthDp = if (webView.width > 0) {
            webView.width / density
        } else {
            resources.displayMetrics.widthPixels / density - 76f
        }
        val viewport = when {
            widthDp >= 1280f -> "width=device-width, initial-scale=1"
            widthDp >= 600f ->
                "width=1280, initial-scale=${widthDp / 1280f}, " +
                    "maximum-scale=5, user-scalable=yes"
            else ->
                "width=1024, initial-scale=${widthDp / 1024f}, " +
                    "maximum-scale=5, user-scalable=yes"
        }
        webView.evaluateJavascript(pageFixScript(viewport), null)
    }

    private fun pageFixScript(viewport: String): String = """
        (() => {
          const content = '$viewport';
          const apply = () => {
            let meta = document.querySelector('meta[name="viewport"]');
            if (!meta) {
              meta = document.createElement('meta');
              meta.name = 'viewport';
              (document.head || document.documentElement).appendChild(meta);
            }
            if (meta.getAttribute('content') !== content) {
              meta.setAttribute('content', content);
            }
            if (!document.getElementById('muse-multiaccount-dialog-fix')) {
              const style = document.createElement('style');
              style.id = 'muse-multiaccount-dialog-fix';
              style.textContent =
                '[role="dialog"],[role="alertdialog"],[aria-modal="true"],dialog{' +
                'max-width:96vw!important;max-height:92vh!important;' +
                'overflow:auto!important;overscroll-behavior:contain!important;' +
                'box-sizing:border-box!important;-webkit-overflow-scrolling:touch}';
              (document.head || document.documentElement).appendChild(style);
            }
          };
          apply();
          if (!window.__museMultiAccountFix) {
            window.__museMultiAccountFix = true;
            const start = () => {
              if (document.head) {
                new MutationObserver(apply).observe(document.head, {
                  childList: true, subtree: true, attributes: true,
                  attributeFilter: ['content']
                });
              }
            };
            start();
            setInterval(apply, 1000);
          }
        })()
    """.trimIndent()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(themedColor(R.color.app_bg))
        }

        // Rail: 76dp wide, 12dp vertical padding, 10dp gaps, 1dp right
        // border — same metrics as the desktop app.
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.MATCH_PARENT)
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

        // Settings entry: 58x56dp rounded button, drawn monitor icon,
        // 11sp label, status dot top-right (desktop "桌面" button shape).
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

        container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(themedColor(R.color.app_bg))
        }
        // Loading cover over the web area: app_bg + spinner, so the page
        // area never flashes white before the first frame. Sits below the
        // settings panel, above the WebViews.
        loadingOverlay = FrameLayout(this).apply {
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
        settingsPanel = buildSettingsPanel()
        settingsPanel.visibility = View.GONE
        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            setBackgroundColor(themedColor(R.color.app_bg))
            addView(container)
            addView(loadingOverlay)
            addView(settingsPanel)
        }

        root.addView(rail)
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(themedColor(R.color.border_color))
        })
        root.addView(content)
        setContentView(root)
        refreshRail()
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
        val avatarColors = intArrayOf(R.color.avatar_bg_1, R.color.avatar_bg_2, R.color.avatar_bg_3)
        for ((index, account) in accounts.withIndex()) {
            val selected = account.id == activeId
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
                        avatarColors[index % avatarColors.size],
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
        }
        updateNavButtons()
    }

    private fun updateNavButtons() {
        if (!::backButton.isInitialized) return
        val webView = activeWebView()
        (backButton as? ViewGroup)?.getChildAt(0)?.alpha =
            if (webView?.canGoBack() == true) 1f else 0.35f
        (forwardButton as? ViewGroup)?.getChildAt(0)?.alpha =
            if (webView?.canGoForward() == true) 1f else 0.35f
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

    private fun switchTo(id: String) {
        closeSettingsPanel()
        activeId = id
        val webView = webViews.getOrPut(id) { createWebView(id) }
        for ((otherId, other) in webViews) {
            other.visibility = if (otherId == id) View.VISIBLE else View.GONE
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
        saveAccounts()
        refreshRail()
        refreshLoadingOverlay()
        // Frame follows the new account's Muse appearance: apply what we
        // already know about it, then re-detect from its page.
        accountThemes[id]?.let { (dark, source) ->
            applyFrameTheme(if (source == "system") systemDark() else dark)
        }
        mainHandler.postDelayed({
            if (activeId == id) {
                webViews[id]?.let { injectPageFix(it) }
                detectFrameTheme(id)
            }
        }, 400)
    }

    private fun activeWebView(): WebView? = activeId?.let { webViews[it] }

    private fun promptAddAccount() {
        val input = EditText(this).apply {
            hint = "账号名称"
            setText("账号 ${accounts.size + 1}")
            setSelection(text.length)
        }
        dialogBuilder()
            .setTitle("添加账号")
            .setView(input)
            .setPositiveButton("添加") { _, _ ->
                val name = input.text.toString().trim()
                    .ifEmpty { "账号 ${accounts.size + 1}" }
                val account = Account(UUID.randomUUID().toString(), name)
                accounts.add(account)
                switchTo(account.id)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAccountMenu(account: Account) {
        dialogBuilder()
            .setTitle(account.name)
            .setItems(arrayOf("改名", "删除账号")) { _, which ->
                when (which) {
                    0 -> promptRename(account)
                    1 -> confirmDelete(account)
                }
            }
            .show()
    }

    private fun promptRename(account: Account) {
        val input = EditText(this).apply {
            setText(account.name)
            setSelection(text.length)
        }
        dialogBuilder()
            .setTitle("改名")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    account.name = name
                    saveAccounts()
                    refreshRail()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete(account: Account) {
        if (accounts.size <= 1) {
            Toast.makeText(this, "至少保留一个账号", Toast.LENGTH_SHORT).show()
            return
        }
        dialogBuilder()
            .setTitle("删除账号")
            .setMessage("删除「${account.name}」？该账号的登录状态会被清除。")
            .setPositiveButton("删除") { _, _ -> deleteAccount(account) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteAccount(account: Account) {
        accounts.remove(account)
        accountLoading.remove(account.id)
        accountThemes.remove(account.id)
        webViews.remove(account.id)?.let { webView ->
            container.removeView(webView)
            webView.destroy()
        }
        if (multiProfileSupported) {
            // Removing the profile wipes that account's cookies and storage.
            ProfileStore.getInstance().deleteProfile(profileName(account.id))
        }
        if (activeId == account.id) {
            switchTo(accounts.first().id)
        } else {
            saveAccounts()
            refreshRail()
        }
    }

    private fun profileName(accountId: String): String = "account-$accountId"

    // -------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(accountId: String): WebView {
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
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            textZoom = 100
            // Desktop Chrome UA, same as the desktop app, so muse.ai
            // serves the desktop page instead of the mobile one.
            userAgentString = desktopUserAgent(userAgentString)
        }
        with(webView.settings) {
            // Muse has its own dark appearance; algorithmic darkening on
            // the desktop page can mangle it, so keep it off.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, false)
            }
            // Safe Browsing can block/stall auth redirects in WebView.
            if (android.os.Build.VERSION.SDK_INT >= 26) safeBrowsingEnabled = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            loadsImagesAutomatically = true
            blockNetworkLoads = false
            blockNetworkImage = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.webViewClient = AccountWebViewClient(accountId)
        webView.webChromeClient = AccountChromeClient()
        webView.loadUrl(HOME_URL)
        return webView
    }

    private fun desktopUserAgent(defaultUa: String): String {
        val version = Regex("Chrome/([0-9.]+)").find(defaultUa)?.groupValues?.get(1)
            ?: "140.0.0.0"
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$version Safari/537.36"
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
        private val isPopup: Boolean = false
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
            // Every http/https navigation stays inside the account WebView —
            // muse.ai, sign-in redirects and any link — so opening and
            // logging in never jumps to the system browser. Only non-web
            // schemes (tel:, mailto:, intent:, ...) go to other apps.
            val scheme = request.url.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                openExternal(request.url)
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
            updateNavButtons()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            CookieManager.getInstance().flush()
            updateNavButtons()
            if (!pageLoadFailed && !showingError && url != null &&
                (url.startsWith("http://") || url.startsWith("https://"))
            ) {
                retryCount = 0
                suppressOverlay = false
                if (!isPopup) setAccountLoading(accountId, false)
            }
            if (showingError && !isPopup) setAccountLoading(accountId, false)
            if (!pageLoadFailed && url?.contains("muse.ai") == true) {
                injectPageFix(view)
                if (!isPopup) {
                    detectFrameTheme(accountId)
                    mainHandler.postDelayed({ captureAvatar(accountId) }, 1500)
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
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                popup.settings.safeBrowsingEnabled = false
            }
            popup.settings.mixedContentMode =
                android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(
                    popup.settings, false
                )
            }
            popup.settings.userAgentString = view.settings.userAgentString
            CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)

            val dialog = dialogBuilder()
                .setView(popup)
                .setNegativeButton("关闭", null)
                .create()
            popup.webViewClient = AccountWebViewClient(accountId, isPopup = true)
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
                view.reload()
            }
            dialog.show()
            dialog.window?.setBackgroundDrawable(
                ColorDrawable(themedColor(R.color.app_bg))
            )
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.9).toInt()
            )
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
        activeId?.let { accountId ->
            mainHandler.postDelayed({
                webViews[accountId]?.let { injectPageFix(it) }
                if (ControlSettings.lastFrameThemeSource == "system" ||
                    ControlSettings.lastFrameTheme == null
                ) {
                    applyFrameTheme(systemDark())
                }
                detectFrameTheme(accountId)
            }, 300)
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(avatarRefresh)
        mainHandler.removeCallbacks(themeSync)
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
        settingsPanel.removeAllViews()
        settingsPanel.addView(settingsContent())
        settingsPanel.visibility = View.VISIBLE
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
        val statusText = when {
            !McpServer.running ->
                "服务没起来${McpServer.lastError?.let { "（$it）" } ?: ""}，重启软件再试。"
            ControlSettings.allowControl && PhoneAccessibilityService.isEnabled ->
                "运行中 · 允许操控"
            ControlSettings.allowControl ->
                "运行中 · 操控开关已开，但无障碍服务未开启，还不能动手机"
            else -> "运行中 · 只看不动"
        }
        statusCard.addView(panelText(statusText, 14f))
        statusCard.addView(panelText(
            "服务在手机本机运行（端口 8765）。使用时保持软件打开；软件被系统清掉后服务会停，重新打开即可。",
            13f
        ))
        content.addView(statusCard)

        // Control switches + emergency stop
        val controlCard = panelCard()
        controlCard.addView(switchRow(
            "允许 Muse 操控",
            "打开后，每个账号的 Muse 都能点按、滑动、输入。关掉后只能看，不能动。",
            ControlSettings.allowControl
        ) { value ->
            ControlSettings.setAllowControl(value)
            updateSettingsDot()
            openSettingsPanel()
        })
        controlCard.addView(switchRow(
            "每次操控前确认",
            "每一步都先弹窗问你。默认关，Muse 干活更连贯。",
            ControlSettings.confirmEach
        ) { value -> ControlSettings.setConfirmEach(value) })
        controlCard.addView(buttonRow(panelButton("立即急停", danger = true) {
            ControlSettings.emergencyStop()
            updateSettingsDot()
            Toast.makeText(this, "已急停：操控开关已关", Toast.LENGTH_SHORT).show()
            openSettingsPanel()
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
            if (value) activeId?.let { captureAvatar(it) }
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
        return try {
            val bytes = Base64.decode(data, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Read the signed-in user's avatar from the Muse page (same evidence
     * rules as the desktop app, simplified): account-area context, a known
     * avatar host, or an avatar URL path is required; logos, GitHub marks
     * and chat-area images are excluded. Falls back to the initial letter.
     */
    private fun captureAvatar(accountId: String) {
        val webView = webViews[accountId] ?: return
        if (accountId != activeId) return
        val url = webView.url ?: return
        if (!url.contains("muse.ai")) return
        webView.evaluateJavascript(AVATAR_SCRIPT) { result ->
            // evaluateJavascript JSON-encodes the JS string result, so it
            // arrives quoted/escaped: unwrap one level before parsing.
            val found = try {
                val unwrapped = JSONArray("[" + (result ?: "\"\"") + "]")
                    .optString(0, "{}")
                JSONObject(unwrapped).optString("url")
            } catch (e: Exception) {
                ""
            }
            if (found.isEmpty()) return@evaluateJavascript
            if (found.startsWith("data:image")) {
                saveAvatarDataUrl(accountId, found)
            } else if (found.startsWith("https://")) {
                downloadAvatar(accountId, found)
            }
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
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, stream)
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
        private const val HOME_URL = "https://muse.ai/"
        private const val PREFS = "accounts"
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE = "active_id"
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

        // Simplified port of the desktop avatar detector (v4 evidence rules).
        private val AVATAR_SCRIPT = """
            (() => {
              const bad = /logo|favicon|emoji|sticker|badge|space-icon|game-icon|github|octocat/i;
              const candidates = [];
              const consider = (el, src) => {
                if (!src || bad.test(src)) return;
                const r = el.getBoundingClientRect();
                if (r.width < 20 || r.width > 96 || r.height < 20 || r.height > 96) return;
                if (Math.abs(r.width - r.height) > r.width * 0.35) return;
                if (r.bottom < 0 || r.top > innerHeight || r.right < 0 || r.left > innerWidth) return;
                let ancestorText = '';
                let node = el;
                for (let i = 0; i < 6 && node; i++) {
                  ancestorText += ' ' + (node.className || '') + ' ' +
                    (node.getAttribute && (node.getAttribute('aria-label') || '')) + ' ' +
                    (node.getAttribute && (node.getAttribute('data-testid') || ''));
                  node = node.parentElement;
                }
                if (/message|conversation|chat-bubble|markdown|prose/i.test(ancestorText)) return;
                if (el.closest && el.closest('[class*="message"],[class*="conversation"],[role="article"],[role="log"]')) return;
                const text = (src + ' ' + (el.alt || '') + ' ' + ancestorText).toLowerCase();
                if (bad.test(text)) return;
                const accountContext = /profile|account|settings|personal|个人|账户|账号|设置|我的/.test(text);
                const knownHost = /googleusercontent|fbcdn|gravatar|cloudfront|amazonaws/.test(text);
                const avatarPath = ['/avatar/','/profile/','/photo/','/user/','/avatars/','/profiles/','/picture/']
                  .some(p => src.toLowerCase().includes(p));
                if (!accountContext && !knownHost && !avatarPath) return;
                let score = 0;
                if (accountContext) score += 70;
                if (knownHost) score += 60;
                if (avatarPath) score += 45;
                if (/avatar|profile|headshot|user[-_ ]?(photo|picture|image)/.test(text)) score += 40;
                if (r.left < innerWidth * 0.25 || r.top < 100 || r.bottom > innerHeight - 130) score += 25;
                else score -= 30;
                candidates.push({ el, src, score });
              };
              document.querySelectorAll('img').forEach(img => consider(img, img.currentSrc || img.src));
              document.querySelectorAll('*').forEach(el => {
                const bg = getComputedStyle(el).backgroundImage || '';
                const m = bg.match(/url\(["']?(https:[^"')]+)["']?\)/);
                if (m) consider(el, m[1]);
              });
              candidates.sort((a, b) => b.score - a.score);
              const best = candidates[0];
              if (!best || best.score < 60) return JSON.stringify({ url: '' });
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
