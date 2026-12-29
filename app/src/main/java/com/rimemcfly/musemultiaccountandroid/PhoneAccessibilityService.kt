package com.rimemcfly.musemultiaccountandroid

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Phone control backend: gestures, screenshot, node tree and text input via
 * the accessibility API. Only acts when the user has enabled this service in
 * system settings AND turned on "允许 Muse 操控" in the app (the MCP server
 * enforces the switch before calling control actions).
 */
class PhoneAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrEmpty()) foregroundPackage = pkg
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------- gestures

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(g: GestureDescription?) { latch.countDown() }
        }, null)
        if (!dispatched) return false
        latch.await(5, TimeUnit.SECONDS)
        return ok
    }

    fun tap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return gesture(path, 80)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 350): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return gesture(path, durationMs)
    }

    // ------------------------------------------------------------ screenshot

    /** Returns a bitmap of the screen, or null (API < 30 or failure). */
    fun screenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer: HardwareBuffer = result.hardwareBuffer
                try {
                    val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                } catch (e: Exception) {
                    bitmap = null
                } finally {
                    buffer.close()
                    latch.countDown()
                }
            }

            override fun onFailure(errorCode: Int) {
                latch.countDown()
            }
        })
        latch.await(8, TimeUnit.SECONDS)
        return bitmap
    }

    // -------------------------------------------------------------- UI tree

    fun windowList(): JSONArray {
        val array = JSONArray()
        try {
            for (window in windows) {
                val root = window.root
                val bounds = Rect()
                window.getBoundsInScreen(bounds)
                array.put(JSONObject()
                    .put("id", window.id)
                    .put("title", window.title?.toString() ?: JSONObject.NULL)
                    .put("package", root?.packageName?.toString() ?: JSONObject.NULL)
                    .put("active", window.isActive)
                    .put("focused", window.isFocused)
                    .put("bounds", rectJson(bounds)))
                root?.recycle()
            }
        } catch (e: Exception) {
            // windows may be unavailable; return what we have
        }
        if (array.length() == 0) {
            array.put(JSONObject()
                .put("package", foregroundPackage ?: JSONObject.NULL)
                .put("active", true))
        }
        return array
    }

    fun uiTree(maxNodes: Int = 400): JSONObject {
        val root = rootInActiveWindow
            ?: return JSONObject().put("error", "没有可读取的窗口（无障碍服务未开启或当前窗口不可读）")
        val counter = intArrayOf(0)
        val tree = nodeJson(root, 0, counter, maxNodes)
        return JSONObject()
            .put("package", root.packageName?.toString() ?: JSONObject.NULL)
            .put("node_count", counter[0])
            .put("truncated", counter[0] >= maxNodes)
            .put("tree", tree)
    }

    private fun nodeJson(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
        maxNodes: Int
    ): JSONObject {
        counter[0]++
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val obj = JSONObject()
            .put("class", node.className?.toString()?.substringAfterLast('.') ?: JSONObject.NULL)
            .put("bounds", rectJson(bounds))
            .put("clickable", node.isClickable)
            .put("editable", node.isEditable)
            .put("focused", node.isFocused)
            .put("password", node.isPassword)
        node.viewIdResourceName?.let { obj.put("id", it) }
        node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }
            ?.let { obj.put("description", it.take(200)) }
        // Never return password field values.
        if (!node.isPassword) {
            node.text?.toString()?.takeIf { it.isNotEmpty() }
                ?.let { obj.put("text", it.take(200)) }
        }
        if (depth < 24 && counter[0] < maxNodes && node.childCount > 0) {
            val children = JSONArray()
            for (i in 0 until node.childCount) {
                if (counter[0] >= maxNodes) break
                val child = node.getChild(i) ?: continue
                children.put(nodeJson(child, depth + 1, counter, maxNodes))
            }
            if (children.length() > 0) obj.put("children", children)
        }
        return obj
    }

    private fun rectJson(r: Rect): JSONObject = JSONObject()
        .put("left", r.left).put("top", r.top)
        .put("right", r.right).put("bottom", r.bottom)

    // ---------------------------------------------------------------- input

    /** Type into the focused editable field (appending to existing text). */
    fun typeText(text: String, pressEnter: Boolean): String? {
        val root = rootInActiveWindow ?: return "没有可读取的窗口"
        var target: AccessibilityNodeInfo? = null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            target = focused
        } else {
            target = findEditable(root, 0)
        }
        val node = target ?: return "当前页面没有可输入的文本框，请先点击输入框"
        if (node.isPassword) return "目标是密码框，不代填密码"
        val existing = node.text?.toString() ?: ""
        // Hint text is reported as text on some fields; if it equals the hint
        // and the field is not focused with real content, replacing is safer
        // only when existing is empty. Append otherwise (desktop behaviour).
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                existing + text
            )
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return "输入失败（该输入框不支持无障碍填字）"
        if (pressEnter) {
            // IME enter action where supported (API 30+).
            if (Build.VERSION.SDK_INT >= 30) {
                node.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
            }
        }
        return null
    }

    private fun findEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 24) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditable(child, depth + 1)?.let { return it }
        }
        return null
    }

    fun globalAction(name: String): String? {
        val action = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications", "notification" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock", "lock_screen" ->
                if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return "此系统版本不支持锁屏动作"
            else -> return "安卓不支持这个系统动作：$name（支持 back/home/recents/notifications/quick_settings/lock）"
        }
        return if (performGlobalAction(action)) null else "动作执行失败：$name"
    }

    companion object {
        @Volatile var instance: PhoneAccessibilityService? = null
            private set
        @Volatile var foregroundPackage: String? = null
            private set

        val isEnabled: Boolean get() = instance != null
    }
}
