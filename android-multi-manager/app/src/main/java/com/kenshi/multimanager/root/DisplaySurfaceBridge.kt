package com.kenshi.multimanager.root

import android.os.IBinder
import android.os.Parcel
import android.view.Surface
import com.kenshi.multimanager.session.InstanceScreenController
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * High-speed surface & input bridge:
 * - Surfaces attach directly in-process to InstanceScreenController's VirtualDisplay (zero IPC, zero JPEG).
 * - Touch and key input route via UID-1000 Daemon Binder (or Root/ADB shell fallback) to that VirtualDisplay.
 */
object DisplaySurfaceBridge {

    const val DESCRIPTOR = "kenshi.v1.IDisplayBridge"
    const val TRANSACTION_SET_SURFACE = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TRANSACTION_INJECT_TOUCH = IBinder.FIRST_CALL_TRANSACTION + 2
    const val TRANSACTION_INJECT_KEY_TEXT = IBinder.FIRST_CALL_TRANSACTION + 3

    private val bridgeExecutor = Executors.newSingleThreadExecutor()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    private data class FpsCounter(
        var windowStartMs: Long = 0L,
        var framesInWindow: Int = 0,
        var currentFps: Int = 0
    )

    private val uiFpsMap = ConcurrentHashMap<String, FpsCounter>()

    @Volatile
    private var daemonBinder: IBinder? = null

    fun setDaemonBinder(binder: IBinder?) {
        daemonBinder = binder
        if (binder != null) {
            runCatching {
                binder.linkToDeath({
                    if (daemonBinder === binder) {
                        daemonBinder = null
                    }
                }, 0)
            }
            for (cb in listeners) {
                runCatching { cb() }
            }
        }
    }

    fun isConnected(): Boolean =
        InstanceScreenController.hasAnyDisplay() || (daemonBinder?.let { it.isBinderAlive && it.pingBinder() } == true)

    fun addConnectedListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeConnectedListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun recordUiFrame(instanceId: String) {
        val now = System.currentTimeMillis()
        val counter = uiFpsMap.getOrPut(instanceId) { FpsCounter(windowStartMs = now) }
        synchronized(counter) {
            counter.framesInWindow += 1
            val elapsed = now - counter.windowStartMs
            if (elapsed >= 1000L) {
                counter.currentFps = ((counter.framesInWindow * 1000L) / elapsed.coerceAtLeast(1L)).toInt()
                counter.framesInWindow = 0
                counter.windowStartMs = now
            }
        }
    }

    fun getMeasuredUiFps(instanceId: String): Int {
        val counter = uiFpsMap[instanceId] ?: return 0
        val now = System.currentTimeMillis()
        synchronized(counter) {
            if (now - counter.windowStartMs > 2500L) return 0
            return counter.currentFps
        }
    }

    fun clearUiFps(instanceId: String) {
        uiFpsMap.remove(instanceId)
    }

    fun attachSurface(instanceId: String, surface: Surface) {
        if (!surface.isValid) return
        // Prefer direct in-process BlackBox VirtualDisplay attachment (zero IPC)
        if (InstanceScreenController.attachUiSurface(instanceId, surface)) {
            return
        }
        bridgeExecutor.execute {
            val b = daemonBinder ?: return@execute
            if (!surface.isValid) return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(instanceId)
                data.writeInt(1)
                surface.writeToParcel(data, 0)
                b.transact(TRANSACTION_SET_SURFACE, data, reply, 0)
                reply.readException()
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun detachSurface(instanceId: String) {
        InstanceScreenController.detachUiSurface(instanceId)
        bridgeExecutor.execute {
            val b = daemonBinder ?: return@execute
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(instanceId)
                data.writeInt(0)
                b.transact(TRANSACTION_SET_SURFACE, data, reply, 0)
                reply.readException()
            } catch (_: Throwable) {
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun injectTouch(displayId: Int, action: String, x: Float, y: Float, downTime: Long) {
        if (displayId <= 0) return
        bridgeExecutor.execute {
            val b = daemonBinder
            if (b != null && b.isBinderAlive) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(displayId)
                    data.writeString(action)
                    data.writeFloat(x)
                    data.writeFloat(y)
                    data.writeLong(downTime)
                    if (b.transact(TRANSACTION_INJECT_TOUCH, data, reply, 0)) {
                        reply.readException()
                        return@execute
                    }
                } catch (_: Throwable) {
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
            if (DaemonClient.injectTouch(displayId, action, x, y, downTime)) {
                return@execute
            }
            if (action == "tap" || action == "down") {
                RootShell.sendExactTap(displayId, x.toInt(), y.toInt())
            }
        }
    }

    fun sendTextOrKey(displayId: Int, text: String = "", keyCode: Int = 0) {
        if (displayId <= 0) return
        bridgeExecutor.execute {
            val b = daemonBinder
            if (b != null && b.isBinderAlive) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(displayId)
                    data.writeInt(if (text.isNotEmpty()) 0 else 1)
                    data.writeString(text)
                    data.writeInt(keyCode)
                    if (b.transact(TRANSACTION_INJECT_KEY_TEXT, data, reply, 0)) {
                        reply.readException()
                        return@execute
                    }
                } catch (_: Throwable) {
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
            RootShell.sendDisplayTextOrKey(displayId, text.ifEmpty { null }, keyCode)
        }
    }
}
