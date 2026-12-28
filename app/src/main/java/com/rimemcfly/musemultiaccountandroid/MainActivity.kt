package com.rimemcfly.musemultiaccountandroid

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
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
import android.widget.EditText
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
import java.util.UUID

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

    private data class Account(val id: String, var name: String)

    private val accounts = mutableListOf<Account>()
    private val webViews = mutableMapOf<String, WebView>()
    private var activeId: String? = null

    private lateinit var railList: LinearLayout
    private lateinit var container: FrameLayout
    private lateinit var backButton: TextView
    private lateinit var forwardButton: TextView

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null

    private val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadAccounts()
        buildUi()
        val startId = activeId?.takeIf { id -> accounts.any { it.id == id } }
            ?: accounts.first().id
        switchTo(startId)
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
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
        }

        root.addView(rail)
        root.addView(container)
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
            val avatar = TextView(this).apply {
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
                accounts.add(Account(obj.getString("id"), obj.getString("name")))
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
            array.put(JSONObject().put("id", account.id).put("name", account.name))
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_ACCOUNTS, array.toString())
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    private fun switchTo(id: String) {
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
        webView.webViewClient = AccountWebViewClient()
        webView.webChromeClient = AccountChromeClient()
        webView.loadUrl(HOME_URL)
        return webView
    }

    private inner class AccountWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            val url = request.url
            val scheme = url.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                openExternal(url)
                return true
            }
            val host = url.host?.lowercase() ?: return false
            if (isInternalHost(host)) return false
            // Anything else (help pages, downloads, social links) goes to the
            // system browser so the account view stays on Muse.
            openExternal(url)
            return true
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            updateNavButtons()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            CookieManager.getInstance().flush()
            updateNavButtons()
        }
    }

    private fun isInternalHost(host: String): Boolean =
        host == "muse.ai" || host.endsWith(".muse.ai") ||
            host in AUTH_HOSTS || AUTH_SUFFIXES.any { host.endsWith(it) }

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
        for (webView in webViews.values) webView.destroy()
        webViews.clear()
        super.onDestroy()
    }

    companion object {
        private const val HOME_URL = "https://muse.ai/"
        private const val PREFS = "accounts"
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE = "active_id"
        private const val REQUEST_FILE = 1001
        private const val REQUEST_MEDIA = 1002

        // Sign-in providers that must stay inside the account WebView so the
        // session cookie lands in the right profile.
        private val AUTH_HOSTS = setOf(
            "accounts.google.com",
            "login.microsoftonline.com",
            "appleid.apple.com",
            "auth.openai.com",
            "accountscenter.facebook.com",
            "www.facebook.com",
            "auth.meta.com"
        )
        private val AUTH_SUFFIXES = listOf(".auth0.com", ".okta.com")
    }
}
