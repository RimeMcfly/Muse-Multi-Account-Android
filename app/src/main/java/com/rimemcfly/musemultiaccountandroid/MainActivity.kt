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
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Switch
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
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
    private lateinit var settingsPanel: ScrollView
    private lateinit var settingsDot: View
    private var panelOpen = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val avatarRefresh = object : Runnable {
        override fun run() {
            activeId?.let { captureAvatar(it) }
            mainHandler.postDelayed(this, 30_000)
        }
    }
    private lateinit var backButton: TextView
    private lateinit var forwardButton: TextView

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null

    private val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ControlSettings.init(this)
        McpServer.confirmHandler = { action -> confirmControlAction(action) }
        McpServer.start(this)
        loadAccounts()
        buildUi()
        val startId = activeId?.takeIf { id -> accounts.any { it.id == id } }
            ?: accounts.first().id
        switchTo(startId)
        mainHandler.postDelayed(avatarRefresh, 30_000)
    }

    /** Per-action confirmation dialog, called from the MCP server thread. */
    private fun confirmControlAction(action: String): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        var allowed = false
        mainHandler.post {
            AlertDialog.Builder(this)
                .setTitle("Muse 想操控手机")
                .setMessage("$action\n\n每个账号的 Muse 共用同一条通道。允许吗？")
                .setPositiveButton("允许") { _, _ -> allowed = true; latch.countDown() }
                .setNegativeButton("拒绝") { _, _ -> latch.countDown() }
                .setOnCancelListener { latch.countDown() }
                .show()
        }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        return allowed
    }

    // ------------------------------------------------------------------ UI

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(getColor(R.color.rail_background))
        }

        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.MATCH_PARENT)
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isVerticalScrollBarEnabled = false
        }
        railList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(railList)
        rail.addView(scroll)

        rail.addView(railButton("+") { promptAddAccount() })

        val settingsButton = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
            setOnClickListener { toggleSettingsPanel() }
        }
        val settingsIcon = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(28))
        }
        settingsIcon.addView(TextView(this).apply {
            text = "▭"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.rail_text))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        })
        settingsDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.END)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.status_off))
            }
        }
        settingsIcon.addView(settingsDot)
        settingsButton.addView(settingsIcon)
        settingsButton.addView(TextView(this).apply {
            text = "设置"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.rail_text))
        })
        rail.addView(settingsButton)

        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) }
            setBackgroundColor(getColor(R.color.rail_divider))
        }
        rail.addView(divider)

        backButton = railButton("‹") { activeWebView()?.goBack() }
        forwardButton = railButton("›") { activeWebView()?.goForward() }
        rail.addView(backButton)
        rail.addView(forwardButton)
        rail.addView(railButton("↻") { activeWebView()?.reload() })

        container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        settingsPanel = buildSettingsPanel()
        settingsPanel.visibility = View.GONE
        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            addView(container)
            addView(settingsPanel)
        }

        root.addView(rail)
        root.addView(content)
        setContentView(root)
        refreshRail()
    }

    private fun railButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.rail_text))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            )
            setOnClickListener { onClick() }
        }

    private fun refreshRail() {
        railList.removeAllViews()
        for (account in accounts) {
            val selected = account.id == activeId
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(4), 0, dp(6))
                setOnClickListener { switchTo(account.id) }
                setOnLongClickListener {
                    showAccountMenu(account)
                    true
                }
            }
            val bitmap = if (ControlSettings.showUserAvatar) decodeAvatar(account) else null
            val avatar: View = if (bitmap != null) {
                ImageView(this).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        if (selected) setStroke(dp(3), getColor(R.color.avatar_selected_ring))
                    }
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setOval(0, 0, view.width, view.height)
                        }
                    }
                }
            } else {
                TextView(this).apply {
                    text = account.name.trim().firstOrNull()?.uppercase() ?: "M"
                    textSize = 18f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(getColor(R.color.avatar_background))
                        if (selected) {
                            setStroke(dp(3), getColor(R.color.avatar_selected_ring))
                        }
                    }
                }
            }
            val name = TextView(this).apply {
                text = account.name
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(getColor(R.color.rail_text))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            }
            item.addView(avatar)
            item.addView(name)
            railList.addView(item)
        }
        updateNavButtons()
    }

    private fun updateNavButtons() {
        val webView = activeWebView()
        backButton.alpha = if (webView?.canGoBack() == true) 1f else 0.35f
        forwardButton.alpha = if (webView?.canGoForward() == true) 1f else 0.35f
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
    }

    private fun activeWebView(): WebView? = activeId?.let { webViews[it] }

    private fun promptAddAccount() {
        val input = EditText(this).apply {
            hint = "账号名称"
            setText("账号 ${accounts.size + 1}")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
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
        AlertDialog.Builder(this)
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
        AlertDialog.Builder(this)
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
        AlertDialog.Builder(this)
            .setTitle("删除账号")
            .setMessage("删除「${account.name}」？该账号的登录状态会被清除。")
            .setPositiveButton("删除") { _, _ -> deleteAccount(account) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteAccount(account: Account) {
        accounts.remove(account)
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
            // Present as a normal mobile Chrome so muse.ai serves its
            // regular sign-in flow instead of blocking the WebView.
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex("Version/\\d+\\.\\d+ "), "")
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            // Let the page follow the system dark mode like the desktop app
            // frame follows Muse's appearance.
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, true)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.webViewClient = AccountWebViewClient(accountId)
        webView.webChromeClient = AccountChromeClient()
        webView.loadUrl(HOME_URL)
        return webView
    }

    private inner class AccountWebViewClient(
        private val accountId: String
    ) : WebViewClient() {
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
            return false
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            updateNavButtons()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            CookieManager.getInstance().flush()
            updateNavButtons()
            if (url?.contains("muse.ai") == true) {
                mainHandler.postDelayed({ captureAvatar(accountId) }, 1500)
            }
        }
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
            if (multiProfileSupported) {
                WebViewCompat.setProfile(popup, profileName(accountId))
            }
            @SuppressLint("SetJavaScriptEnabled")
            popup.settings.javaScriptEnabled = true
            popup.settings.domStorageEnabled = true
            popup.settings.userAgentString = view.settings.userAgentString
            CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)

            val dialog = AlertDialog.Builder(this@MainActivity)
                .setView(popup)
                .setNegativeButton("关闭", null)
                .create()
            popup.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    popupView: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val scheme = request.url.scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") {
                        openExternal(request.url)
                        return true
                    }
                    return false
                }
            }
            popup.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView) {
                    dialog.dismiss()
                    window.destroy()
                }
            }
            dialog.setOnDismissListener {
                CookieManager.getInstance().flush()
                view.reload()
            }
            dialog.show()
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

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(avatarRefresh)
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
            getColor(if (on) R.color.status_on else R.color.status_off)
        )
    }

    private fun buildSettingsPanel(): ScrollView = ScrollView(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(getColor(R.color.panel_background))
        isVerticalScrollBarEnabled = false
    }

    private fun panelText(text: String, size: Float, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.rail_text))
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun panelCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(getColor(R.color.card_background))
            setStroke(dp(1), getColor(R.color.rail_divider))
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, dp(12)) }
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
        texts.addView(panelText(title, 16f, bold = true))
        texts.addView(panelText(description, 13f))
        val toggle = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }
        row.addView(texts)
        row.addView(toggle)
        return row
    }

    private fun panelButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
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
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        content.addView(panelText("设置", 22f, bold = true))
        content.addView(panelText(
            "让每个账号的 Muse 看这台手机的屏幕、读界面内容，并操控点按和输入。" +
                "所有账号共用同一条通道和同一份令牌，不是只有某一个 Muse。点头像回到对话。",
            14f
        ))

        // Service status
        val statusCard = panelCard()
        statusCard.addView(panelText("服务状态", 16f, bold = true))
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
        controlCard.addView(buttonRow(panelButton("立即急停") {
            ControlSettings.emergencyStop()
            updateSettingsDot()
            Toast.makeText(this, "已急停：操控开关已关", Toast.LENGTH_SHORT).show()
            openSettingsPanel()
        }))
        content.addView(controlCard)

        // Accessibility
        val accessCard = panelCard()
        accessCard.addView(panelText("无障碍服务", 16f, bold = true))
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

        // Connection info
        val connectCard = panelCard()
        connectCard.addView(panelText("连接信息", 16f, bold = true))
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
            val found = try {
                JSONObject(result ?: "{}").optString("url")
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
