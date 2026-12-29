package com.rimemcfly.musemultiaccountandroid

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * In-app MCP server (Streamable HTTP, JSON-RPC) on port 8765, mirroring the
 * desktop app's desktop-control service. Bearer token required. Read tools
 * work whenever the service runs; control tools additionally require the
 * "允许 Muse 操控" switch. Runs on a plain thread while the app process is
 * alive — keep the app open (see README).
 */
object McpServer {

    const val PORT = 8765

    @Volatile var running: Boolean = false
        private set
    @Volatile var lastError: String? = null
        private set

    /** Set by MainActivity: ask the user to confirm one control action. */
    @Volatile var confirmHandler: ((String) -> Boolean)? = null

    private var serverSocket: ServerSocket? = null
    @Volatile private var starting: Boolean = false
    private lateinit var appContext: Context

    private val READ_TOOLS = setOf("get_status", "list_windows", "get_ui_tree", "capture_screen", "wait")
    private val CONTROL_TOOLS = setOf("focus_window", "click", "drag", "scroll", "type_text", "hotkey")
    private val ALL_TOOLS = listOf(
        "get_status", "list_windows", "get_ui_tree", "capture_screen",
        "focus_window", "click", "drag", "scroll", "type_text", "hotkey", "wait"
    )

    fun start(context: Context) {
        appContext = context.applicationContext
        synchronized(this) {
            if (running || starting) return
            starting = true
        }
        thread(name = "mcp-server", isDaemon = true) {
            try {
                val socket = ServerSocket(PORT)
                serverSocket = socket
                running = true
                lastError = null
                while (!socket.isClosed) {
                    val client = socket.accept()
                    thread(isDaemon = true) { handleClient(client) }
                }
            } catch (e: Exception) {
                running = false
                lastError = e.message
            } finally {
                starting = false
            }
        }
    }

    /** Local addresses a Muse can connect to (LAN + Tailscale 100.x). */
    fun localAddresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        result.add("http://${address.hostAddress}:$PORT/mcp")
                    }
                }
            }
        } catch (e: Exception) {
            // fall through with whatever we have
        }
        return result
    }

    // ------------------------------------------------------------------ HTTP

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: ""
            val path = parts.getOrNull(1) ?: ""
            var contentLength = 0
            var authorization: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                when (name) {
                    "content-length" -> contentLength = value.toIntOrNull() ?: 0
                    "authorization" -> authorization = value
                }
            }
            val body = if (contentLength > 0) {
                val buffer = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buffer, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                String(buffer, 0, read)
            } else ""

            val output = client.getOutputStream()
            fun respond(code: Int, text: String, contentType: String = "application/json") {
                val bytes = text.toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 $code\r\nContent-Type: $contentType\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.UTF_8))
                output.write(bytes)
                output.flush()
            }

            if (!path.startsWith("/mcp")) {
                respond(404, """{"error":"not found"}""")
                return
            }
            if (method != "POST") {
                respond(405, """{"error":"method not allowed"}""")
                return
            }
            val expected = "Bearer ${ControlSettings.token}"
            val given = authorization ?: ""
            val authorized = MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                given.toByteArray(Charsets.UTF_8)
            )
            if (!authorized) {
                respond(401, """{"error":"unauthorized"}""")
                return
            }
            val response = handleJsonRpc(body)
            if (response == null) {
                // Notification: no response body.
                respond(202, "")
            } else {
                respond(200, response)
            }
        } catch (e: Exception) {
            // Client went away or sent garbage; nothing to do.
        } finally {
            try { client.close() } catch (e: Exception) {}
        }
    }

    // -------------------------------------------------------------- JSON-RPC

    private fun handleJsonRpc(body: String): String? {
        val request = try {
            JSONObject(body)
        } catch (e: Exception) {
            return errorResponse(null, -32700, "parse error")
        }
        val id = if (request.has("id")) request.get("id") else null
        val method = request.optString("method")
        if (id == null) return null // notification
        return when (method) {
            "initialize" -> {
                val params = request.optJSONObject("params")
                val requested = params?.optString("protocolVersion") ?: ""
                val version = if (requested in SUPPORTED_PROTOCOLS) requested else "2025-03-26"
                resultResponse(id, JSONObject()
                    .put("protocolVersion", version)
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("serverInfo", JSONObject()
                        .put("name", "muse-multi-account-android")
                        .put("version", "1.0.0")))
            }
            "ping" -> resultResponse(id, JSONObject())
            "tools/list" -> resultResponse(id, JSONObject().put("tools", toolDefinitions()))
            "tools/call" -> {
                val params = request.optJSONObject("params") ?: JSONObject()
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                resultResponse(id, callTool(name, args))
            }
            else -> errorResponse(id, -32601, "method not found: $method")
        }
    }

    private fun resultResponse(id: Any, result: JSONObject): String =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()

    private fun errorResponse(id: Any?, code: Int, message: String): String =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message)).toString()

    private fun toolDefinitions(): JSONArray {
        fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject {
            val schema = JSONObject().put("type", "object").put("properties", properties)
            if (required.isNotEmpty()) schema.put("required", JSONArray(required))
            return JSONObject().put("name", name).put("description", description)
                .put("inputSchema", schema)
        }
        fun num(desc: String) = JSONObject().put("type", "number").put("description", desc)
        fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
        fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
        return JSONArray()
            .put(tool("get_status", "Phone status: screen size, foreground app, control switch, accessibility state.", JSONObject(), emptyList()))
            .put(tool("list_windows", "List visible windows with package names and bounds.", JSONObject(), emptyList()))
            .put(tool("get_ui_tree", "Accessibility node tree of the active window (password values omitted).", JSONObject(), emptyList()))
            .put(tool("capture_screen", "Screenshot of the phone screen as a JPEG image (needs Android 11+ and the accessibility service).", JSONObject(), emptyList()))
            .put(tool("focus_window", "Bring an app to the front by package name (e.g. com.android.settings), or \"self\" for this app.",
                JSONObject().put("package", str("Android package name, or \"self\"")), listOf("package")))
            .put(tool("click", "Tap at physical pixel coordinates.",
                JSONObject().put("x", num("x")).put("y", num("y")), listOf("x", "y")))
            .put(tool("drag", "Drag/swipe from one point to another.",
                JSONObject().put("x1", num("start x")).put("y1", num("start y"))
                    .put("x2", num("end x")).put("y2", num("end y")), listOf("x1", "y1", "x2", "y2")))
            .put(tool("scroll", "Scroll at a point; positive delta_y scrolls content up (like a wheel down).",
                JSONObject().put("x", num("x")).put("y", num("y"))
                    .put("delta_y", num("vertical amount in pixels")), listOf("x", "y", "delta_y")))
            .put(tool("type_text", "Type text into the focused input field.",
                JSONObject().put("text", str("text to type"))
                    .put("press_enter", bool("press IME enter after typing")), listOf("text")))
            .put(tool("hotkey", "System action: back, home, recents, notifications, quick_settings, lock.",
                JSONObject().put("keys", JSONArray().put("back").let { JSONObject().put("type", "array").put("description", "e.g. [\"back\"]") }),
                listOf("keys")))
            .put(tool("wait", "Wait a few seconds.",
                JSONObject().put("seconds", num("0-10")), listOf("seconds")))
    }

    // ----------------------------------------------------------------- tools

    private fun textResult(text: String, isError: Boolean = false): JSONObject =
        JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("isError", isError)

    private fun callTool(name: String, args: JSONObject): JSONObject {
        if (name !in ALL_TOOLS) return textResult("unknown tool: $name", true)
        if (name in CONTROL_TOOLS) {
            if (!ControlSettings.allowControl) {
                return textResult("操控开关未打开：请用户在软件设置里打开「允许 Muse 操控」", true)
            }
            if (ControlSettings.confirmEach) {
                val handler = confirmHandler
                    ?: return textResult("逐次确认已开启，但软件界面不在前台，无法确认", true)
                if (!handler(describeAction(name, args))) {
                    return textResult("用户拒绝了这一步操控", true)
                }
            }
        }
        return try {
            when (name) {
                "get_status" -> textResult(statusJson().toString())
                "list_windows" -> {
                    val service = PhoneAccessibilityService.instance
                    if (service == null) textResult(accessibilityHint(), true)
                    else textResult(service.windowList().toString())
                }
                "get_ui_tree" -> {
                    val service = PhoneAccessibilityService.instance
                    if (service == null) textResult(accessibilityHint(), true)
                    else textResult(service.uiTree().toString())
                }
                "capture_screen" -> captureScreen()
                "focus_window" -> focusWindow(args.optString("package"))
                "click" -> withService { service ->
                    val ok = service.tap(args.optInt("x"), args.optInt("y"))
                    if (ok) textResult("clicked (${args.optInt("x")}, ${args.optInt("y")})")
                    else textResult("点击手势被系统取消", true)
                }
                "drag" -> withService { service ->
                    val ok = service.swipe(
                        args.optInt("x1"), args.optInt("y1"),
                        args.optInt("x2"), args.optInt("y2")
                    )
                    if (ok) textResult("dragged") else textResult("拖拽手势被系统取消", true)
                }
                "scroll" -> withService { service ->
                    val x = args.optInt("x"); val y = args.optInt("y")
                    val delta = args.optInt("delta_y")
                    val ok = service.swipe(x, y, x, y - delta, 300)
                    if (ok) textResult("scrolled") else textResult("滚动手势被系统取消", true)
                }
                "type_text" -> withService { service ->
                    val error = service.typeText(
                        args.optString("text"), args.optBoolean("press_enter", false)
                    )
                    if (error == null) textResult("typed") else textResult(error, true)
                }
                "hotkey" -> withService { service ->
                    val keys = args.optJSONArray("keys")
                    val key = keys?.optString(keys.length() - 1) ?: ""
                    val error = service.globalAction(key)
                    if (error == null) textResult("done: $key") else textResult(error, true)
                }
                "wait" -> {
                    val seconds = args.optDouble("seconds", 0.0)
                    if (seconds < 0 || seconds > 10) {
                        textResult("seconds must be between 0 and 10", true)
                    } else {
                        Thread.sleep((seconds * 1000).toLong())
                        textResult("waited ${seconds}s")
                    }
                }
                else -> textResult("unknown tool: $name", true)
            }
        } catch (e: Exception) {
            textResult("tool failed: ${e.message}", true)
        }
    }

    private fun describeAction(name: String, args: JSONObject): String = when (name) {
        "click" -> "点击屏幕 (${args.optInt("x")}, ${args.optInt("y")})"
        "drag" -> "拖拽屏幕"
        "scroll" -> "滚动屏幕"
        "type_text" -> "输入文字「${args.optString("text").take(40)}」"
        "hotkey" -> "系统动作 ${args.optJSONArray("keys")}"
        "focus_window" -> "打开应用 ${args.optString("package")}"
        else -> name
    }

    private fun accessibilityHint(): String =
        "无障碍服务未开启：请用户在软件设置里点「开启无障碍服务」，在系统设置中打开 Muse 多账号安卓版"

    private fun withService(block: (PhoneAccessibilityService) -> JSONObject): JSONObject {
        val service = PhoneAccessibilityService.instance
            ?: return textResult(accessibilityHint(), true)
        return block(service)
    }

    private fun statusJson(): JSONObject {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
        return JSONObject()
            .put("platform", "android")
            .put("screen", JSONObject()
                .put("width", metrics.widthPixels)
                .put("height", metrics.heightPixels)
                .put("density", metrics.density.toDouble()))
            .put("foreground_package",
                PhoneAccessibilityService.foregroundPackage ?: JSONObject.NULL)
            .put("service", JSONObject()
                .put("running", running)
                .put("allow_control", ControlSettings.allowControl)
                .put("confirm_each_action", ControlSettings.confirmEach)
                .put("accessibility_enabled", PhoneAccessibilityService.isEnabled))
    }

    private fun captureScreen(): JSONObject {
        val service = PhoneAccessibilityService.instance
            ?: return textResult(accessibilityHint(), true)
        val bitmap = service.screenshot()
            ?: return textResult("截图失败：需要 Android 11 或更高版本且无障碍服务已开启", true)
        val maxWidth = 1080
        val scaled = if (bitmap.width > maxWidth) {
            val height = (bitmap.height.toFloat() * maxWidth / bitmap.width).toInt()
            Bitmap.createScaledBitmap(bitmap, maxWidth, height, true)
        } else bitmap
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)
        val base64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        val note = JSONObject()
            .put("capture_width", bitmap.width)
            .put("capture_height", bitmap.height)
            .put("image_width", scaled.width)
            .put("image_height", scaled.height)
            .put("note", "click coordinates are physical pixels; scale image coordinates by capture/image ratio")
        return JSONObject()
            .put("content", JSONArray()
                .put(JSONObject().put("type", "image").put("data", base64).put("mimeType", "image/jpeg"))
                .put(JSONObject().put("type", "text").put("text", note.toString())))
            .put("isError", false)
    }

    private fun focusWindow(pkg: String): JSONObject {
        if (pkg.isEmpty()) return textResult("package is required", true)
        val intent = if (pkg == "self" || pkg == appContext.packageName) {
            Intent(appContext, MainActivity::class.java)
        } else {
            appContext.packageManager.getLaunchIntentForPackage(pkg)
                ?: return textResult("找不到这个应用（包名不对或没有启动入口）：$pkg", true)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(intent)
            textResult("opened $pkg")
        } catch (e: Exception) {
            textResult("打开失败：${e.message}", true)
        }
    }

    private val SUPPORTED_PROTOCOLS = setOf("2025-11-25", "2025-06-18", "2025-03-26")
}
