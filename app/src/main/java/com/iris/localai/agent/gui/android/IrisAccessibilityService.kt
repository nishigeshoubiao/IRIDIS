package com.iris.localai.agent.gui.android

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.iris.localai.agent.gui.GuiObservation
import com.iris.localai.agent.gui.PxRect
import com.iris.localai.agent.gui.UiNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * 只读识屏服务：悬浮窗的屏幕翻译 / 识屏（问 AI）用它读取当前窗口文字和截图。
 * 不执行任何手势、不点击、不输入、不操控其他 App。
 */
class IrisAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        const val TAG = "IrisScreenRead"

        @Volatile var instance: IrisAccessibilityService? = null
            private set

        val connected: Boolean get() = instance != null

        fun enabledInSettings(context: Context): Boolean {
            val me = ComponentName(context, IrisAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return enabled.split(':').any { it.equals(me, ignoreCase = true) }
        }

        fun openSettings(context: Context) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}

/** 只读读取当前屏幕：无障碍文字树 + 系统截图（API 30+，无需 MediaProjection 弹窗）。 */
class AccessibilityGuiDevice(
    private val context: Context,
    private val shotDir: File = File(context.cacheDir, "gui"),
    private val maxSide: Int = 1280,
) {
    private var shotNo = 0

    private fun svc(): IrisAccessibilityService =
        IrisAccessibilityService.instance ?: throw IllegalStateException("识屏服务未开启：系统设置 › 无障碍 › IRIDIS 识屏")

    suspend fun observe(): GuiObservation {
        val s = svc()
        val (w, h) = screenSize(s)
        val shot = runCatching { screenshot(s) }.onFailure { Log.w(IrisAccessibilityService.TAG, "screenshot failed: ${it.message}") }.getOrNull()
        val root = withContext(Dispatchers.Default) { s.rootInActiveWindow?.let { NodeCopy.copy(it) } }
        return GuiObservation(shot, w, h, root, root?.pkg?.takeIf { it.isNotEmpty() })
    }

    private fun screenSize(s: IrisAccessibilityService): Pair<Int, Int> {
        val wm = s.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val b = wm.maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    private suspend fun screenshot(s: IrisAccessibilityService): String? {
        delay(40)
        var bmp: Bitmap? = null
        for (attempt in 0..1) {
            bmp = capture(s)
            if (bmp != null) break
            delay(400)
        }
        val b = bmp ?: return null
        return withContext(Dispatchers.IO) {
            val scaled = scale(b)
            shotDir.mkdirs()
            shotDir.listFiles()?.filter { it.name.startsWith("shot-") }?.sortedBy { it.lastModified() }?.dropLast(2)?.forEach { it.delete() }
            val f = File(shotDir, "shot-${System.currentTimeMillis()}-${shotNo++}.jpg")
            f.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (scaled !== b) scaled.recycle()
            b.recycle()
            f.absolutePath
        }
    }

    private suspend fun capture(s: IrisAccessibilityService): Bitmap? = suspendCancellableCoroutine { cont ->
        s.takeScreenshot(Display.DEFAULT_DISPLAY, s.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                hw?.recycle()
                result.hardwareBuffer.close()
                if (cont.isActive) cont.resume(soft)
            }

            override fun onFailure(errorCode: Int) {
                Log.w(IrisAccessibilityService.TAG, "takeScreenshot error $errorCode")
                if (cont.isActive) cont.resume(null)
            }
        })
    }

    private fun scale(b: Bitmap): Bitmap {
        val longest = maxOf(b.width, b.height)
        if (longest <= maxSide) return b
        val r = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(b, (b.width * r).toInt().coerceAtLeast(1), (b.height * r).toInt().coerceAtLeast(1), true)
    }
}

internal object NodeCopy {
    private const val MAX_DEPTH = 40
    private const val MAX_NODES = 1500

    fun copy(root: AccessibilityNodeInfo): UiNode {
        var count = 0
        val r = Rect()
        fun go(n: AccessibilityNodeInfo, depth: Int): UiNode {
            count++
            n.getBoundsInScreen(r)
            val kids = if (depth >= MAX_DEPTH) emptyList() else buildList {
                for (i in 0 until n.childCount) {
                    if (count >= MAX_NODES) break
                    val c = n.getChild(i) ?: continue
                    add(go(c, depth + 1))
                }
            }
            n.getBoundsInScreen(r)
            return UiNode(
                cls = n.className?.toString().orEmpty(),
                text = n.text?.toString().orEmpty(),
                desc = n.contentDescription?.toString().orEmpty(),
                viewId = n.viewIdResourceName.orEmpty(),
                bounds = PxRect(r.left, r.top, r.right, r.bottom),
                clickable = n.isClickable,
                longClickable = n.isLongClickable,
                editable = n.isEditable,
                scrollable = n.isScrollable,
                checkable = n.isCheckable,
                checked = n.isChecked,
                focused = n.isFocused,
                password = n.isPassword,
                enabled = n.isEnabled,
                visible = n.isVisibleToUser,
                pkg = n.packageName?.toString().orEmpty(),
                hint = n.hintText?.toString().orEmpty(),
                selected = n.isSelected,
                children = kids,
            )
        }
        return go(root, 0)
    }
}
