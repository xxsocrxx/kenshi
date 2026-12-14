package com.kenshi.multimanager.root

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Root helper daemon launched via `app_process` so KenshiMultiManager can allocate
 * real VirtualDisplays, capture live frames via ImageReader, and inject per-display
 * touch events across Android 8–12.
 */
object RootDisplayDaemon {

    private data class DisplaySlot(
        val id: String,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val displayId: Int,
        val virtualDisplay: VirtualDisplay,
        val imageReader: ImageReader,
        @Volatile var lastJpeg: ByteArray? = null
    )

    private val slots = ConcurrentHashMap<String, DisplaySlot>()
    private var mainHandler: Handler? = null
    private var systemContext: Context? = null
    private var authToken: String = ""

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull() ?: 27183
        authToken = args.getOrNull(1).orEmpty()

        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        mainHandler = Handler(Looper.getMainLooper())
        initSystemContext()

        val serverThread = Thread({
            runHttpServer(port)
        }, "KenshiDaemonHttp")
        serverThread.isDaemon = false
        serverThread.start()

        Looper.loop()
    }

    @SuppressLint("PrivateApi")
    private fun initSystemContext() {
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val systemMain = atClass.getMethod("systemMain")
            val at = systemMain.invoke(null)
            val getSystemCtx = atClass.getMethod("getSystemContext")
            systemContext = getSystemCtx.invoke(at) as? Context
        }
    }

    private fun runHttpServer(port: Int) {
        val server = ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"))
        while (true) {
            val client = runCatching { server.accept() }.getOrNull() ?: continue
            Thread {
                handleClient(client)
            }.start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val fullTarget = parts[1]
            // Drain headers
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
            }

            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) parseQuery(fullTarget.substring(qIdx + 1)) else emptyMap()

            if (authToken.isNotEmpty() && query["token"] != authToken) {
                writeJson(s.getOutputStream(), 403, JSONObject().put("ok", false).put("error", "forbidden"))
                return
            }

            when (path) {
                "/ping" -> {
                    val displaysObj = JSONObject()
                    for ((k, v) in slots) {
                        displaysObj.put(k, v.displayId)
                    }
                    val resp = JSONObject()
                        .put("ok", true)
                        .put("hasContext", systemContext != null)
                        .put("displays", displaysObj)
                    writeJson(s.getOutputStream(), 200, resp)
                }

                "/ensure" -> {
                    val id = query["id"].orEmpty().ifBlank { "default" }
                    val w = (query["w"]?.toIntOrNull() ?: 640).coerceIn(240, 1280)
                    val h = (query["h"]?.toIntOrNull() ?: 360).coerceIn(180, 1280)
                    val dpi = (query["dpi"]?.toIntOrNull() ?: 140).coerceIn(80, 320)
                    val res = ensureDisplayOnMainThread(id, w, h, dpi)
                    writeJson(s.getOutputStream(), if (res.optBoolean("ok")) 200 else 500, res)
                }

                "/release" -> {
                    val id = query["id"].orEmpty()
                    releaseDisplay(id)
                    writeJson(s.getOutputStream(), 200, JSONObject().put("ok", true))
                }

                "/frame" -> {
                    val id = query["id"].orEmpty()
                    val jpeg = captureFrameJpeg(id)
                    if (jpeg != null) {
                        writeBytes(s.getOutputStream(), 200, "image/jpeg", jpeg)
                    } else {
                        writeJson(s.getOutputStream(), 404, JSONObject().put("ok", false).put("error", "no_frame"))
                    }
                }

                "/tap" -> {
                    val displayId = query["displayId"]?.toIntOrNull() ?: 0
                    val x = query["x"]?.toFloatOrNull() ?: 100f
                    val y = query["y"]?.toFloatOrNull() ?: 100f
                    val ok = injectTapEvent(displayId, x, y)
                    writeJson(s.getOutputStream(), if (ok) 200 else 500, JSONObject().put("ok", ok))
                }

                else -> {
                    writeJson(s.getOutputStream(), 404, JSONObject().put("ok", false).put("error", "not_found"))
                }
            }
        }
    }

    private fun ensureDisplayOnMainThread(id: String, w: Int, h: Int, dpi: Int): JSONObject {
        val existing = slots[id]
        if (existing != null && existing.width == w && existing.height == h && existing.dpi == dpi) {
            return JSONObject().put("ok", true).put("displayId", existing.displayId)
        }

        val resultObj = JSONObject()
        val latch = CountDownLatch(1)
        mainHandler?.post {
            try {
                if (existing != null) {
                    releaseDisplayInternal(id)
                }
                val ctx = systemContext ?: throw IllegalStateException("SystemContext unavailable")
                val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    ?: throw IllegalStateException("DisplayManager unavailable")

                val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                val vd = createVirtualDisplayProgressive(dm, "kenshi_$id", w, h, dpi, reader.surface)
                val displayId = vd.display?.displayId ?: -1
                val slot = DisplaySlot(id, w, h, dpi, displayId, vd, reader)
                slots[id] = slot
                resultObj.put("ok", displayId > 0)
                resultObj.put("displayId", displayId)
            } catch (t: Throwable) {
                resultObj.put("ok", false)
                resultObj.put("error", "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                latch.countDown()
            }
        } ?: return JSONObject().put("ok", false).put("error", "MainHandler unavailable")

        latch.await(5, TimeUnit.SECONDS)
        return resultObj
    }

    private fun createVirtualDisplayProgressive(
        dm: DisplayManager,
        name: String,
        w: Int,
        h: Int,
        dpi: Int,
        surface: Surface
    ): VirtualDisplay {
        val flagAttempts = intArrayOf(
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                (1 shl 8) or // VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
                (1 shl 10),  // VIRTUAL_DISPLAY_FLAG_TRUSTED
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                (1 shl 6),   // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        )
        var lastErr: Throwable? = null
        for (flags in flagAttempts) {
            try {
                val vd = dm.createVirtualDisplay(name, w, h, dpi, surface, flags, null, mainHandler)
                if (vd != null) return vd
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw lastErr ?: IllegalStateException("Unable to create VirtualDisplay")
    }

    private fun releaseDisplay(id: String) {
        val latch = CountDownLatch(1)
        mainHandler?.post {
            releaseDisplayInternal(id)
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun releaseDisplayInternal(id: String) {
        val old = slots.remove(id) ?: return
        runCatching { old.virtualDisplay.release() }
        runCatching { old.imageReader.close() }
    }

    private fun captureFrameJpeg(id: String): ByteArray? {
        val slot = slots[id] ?: return null
        val image = runCatching { slot.imageReader.acquireLatestImage() }.getOrNull()
        if (image == null) {
            return slot.lastJpeg
        }
        return try {
            val plane = image.planes.firstOrNull() ?: return slot.lastJpeg
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val rowPadding = rowStride - pixelStride * width
            val bmpWidth = width + (if (pixelStride > 0) rowPadding / pixelStride else 0)
            val fullBmp = Bitmap.createBitmap(bmpWidth.coerceAtLeast(width), height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            fullBmp.copyPixelsFromBuffer(buffer)
            val cropped = if (bmpWidth != width) {
                Bitmap.createBitmap(fullBmp, 0, 0, width, height).also { fullBmp.recycle() }
            } else {
                fullBmp
            }
            val baos = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            cropped.recycle()
            val bytes = baos.toByteArray()
            slot.lastJpeg = bytes
            bytes
        } catch (_: Throwable) {
            slot.lastJpeg
        } finally {
            runCatching { image.close() }
        }
    }

    @SuppressLint("PrivateApi")
    private fun injectTapEvent(displayId: Int, x: Float, y: Float): Boolean {
        return try {
            val imClass = InputManager::class.java
            val getInstance = imClass.getMethod("getInstance")
            val im = getInstance.invoke(null)
            val injectMethod = imClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val setDisplayId = runCatching {
                MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            }.getOrNull()

            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
                if (displayId > 0) setDisplayId?.invoke(this, displayId)
            }
            val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
                if (displayId > 0) setDisplayId?.invoke(this, displayId)
            }

            injectMethod.invoke(im, down, 0)
            Thread.sleep(45L)
            injectMethod.invoke(im, up, 0)
            down.recycle()
            up.recycle()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (pair in qs.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun writeJson(out: OutputStream, status: Int, obj: JSONObject) {
        writeBytes(out, status, "application/json", obj.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val statusText = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val headers = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }
}
