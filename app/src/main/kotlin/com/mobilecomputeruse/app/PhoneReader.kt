package com.mobilecomputeruse.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.max
import kotlin.math.roundToInt

private const val MAX_NODES = 3000
private const val MAX_DEPTH = 150
private const val MAX_READ_MS = 4000
private const val RANGE_INDETERMINATE = 3 // RangeInfo.RANGE_TYPE_INDETERMINATE, from API 36
private const val PREFETCH = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID

/** Turns the live screen into the plain model of Screen.kt. Never call it on the main thread. */
class PhoneReader(private val service: AccessibilityService, private val overlay: Overlay) {
    fun size(): Box = service.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.toBox()

    /** The windows, front to back. Without [nodes] only whose they are, which is quick. */
    fun panes(size: Box, nodes: Boolean): List<Pane> {
        service.clearCache() // apps do not announce every change, so never trust old nodes
        var panes = emptyList<Pair<Pane, AccessibilityNodeInfo?>>()
        for (attempt in 1..3) { // a window that is just opening has no content for a moment
            panes = service.windows.mapNotNull { window(it, size) }
            if (!hasUnknownApp(panes.map { it.first }, size)) break
            SystemClock.sleep(100)
        }
        if (!nodes) return panes.map { it.first }
        val budget = Budget()
        return panes.map { (p, root) ->
            if (p.kind == Kind.KEYBOARD || root == null) p else Pane(p.pkg, p.box, p.kind, node(root, budget, 0))
        }
    }

    private fun window(w: AccessibilityWindowInfo, size: Box): Pair<Pane, AccessibilityNodeInfo?>? {
        val box = Rect().also(w::getBoundsInScreen).toBox().clip(size)
        val kind = when (w.type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> Kind.APP
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> Kind.KEYBOARD
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> return null
            else -> Kind.OTHER
        }
        if (box.isEmpty || (kind != Kind.APP && isBar(box, size))) return null
        val root = w.getRoot(PREFETCH)
        return Pane(root?.packageName?.toString(), box, kind) to root
    }

    private class Budget(var nodes: Int = MAX_NODES, val until: Long = SystemClock.uptimeMillis() + MAX_READ_MS)

    private fun node(n: AccessibilityNodeInfo, budget: Budget, depth: Int): Node {
        val children = ArrayList<Node>()
        for (i in 0 until if (depth < MAX_DEPTH) n.childCount else 0) {
            if (--budget.nodes < 0 || SystemClock.uptimeMillis() > budget.until) break
            children += node(n.getChild(i, PREFETCH) ?: continue, budget, depth + 1)
        }
        val cls = n.className?.toString().orEmpty()
        return Node(
            box = Rect().also(n::getBoundsInScreen).toBox(),
            cls = cls,
            text = (n.text?.takeIf { it.isNotEmpty() } ?: n.contentDescription)?.toString().orEmpty(),
            resId = n.viewIdResourceName.orEmpty(),
            pkg = n.packageName?.toString().orEmpty(),
            clickable = n.isClickable,
            editable = n.isEditable || cls.endsWith("EditText"),
            password = isSecret(n),
            checked = isChecked(n),
            focused = n.isFocused,
            enabled = n.isEnabled,
            // Web pages can have invisible containers with visible children, so these are kept but not shown.
            visible = n.isVisibleToUser,
            spinner = cls.endsWith("ProgressBar") && n.rangeInfo.let { it == null || it.type == RANGE_INDETERMINATE },
            checkable = n.isCheckable,
            selected = n.isSelected,
            order = n.drawingOrder,
            children = children,
        )
    }

    @Suppress("DEPRECATION") // getChecked() needs API 36
    private fun isChecked(n: AccessibilityNodeInfo) = n.isChecked

    fun isSecret(n: AccessibilityNodeInfo) = n.isPassword || isSecretField(n.inputType)

    fun screenshot(grid: Boolean): Shot = encode(capture(), grid)

    /** How much of this part of the screen has such a colour, 0 to 1. */
    fun share(box: Box, wanted: (Int) -> Boolean): Double {
        val bitmap = capture()
        val b = box.clip(Box(0, 0, bitmap.width, bitmap.height))
        val hits = (b.top until b.bottom step 2).sumOf { y -> (b.left until b.right step 2).count { x -> wanted(bitmap.getPixel(x, y)) } }
        bitmap.recycle()
        return if (b.isEmpty) 0.0 else hits * 4.0 / b.area
    }

    private fun capture(): Bitmap = overlay.hidden(::captureScreen)

    private fun captureScreen(): Bitmap {
        repeat(4) {
            try {
                return copy(takeScreenshot() ?: return@repeat)
            } catch (_: TimeoutException) {
                throw PhoneError("The phone did not take the screenshot in time.")
            }
        }
        throw PhoneError("Android allows only a few screenshots a second. Try again.")
    }

    /** Null when it is too soon after the last one. */
    private fun takeScreenshot(): ScreenshotResult? {
        val done = CompletableFuture<ScreenshotResult?>()
        service.takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                if (!done.complete(result)) result.hardwareBuffer.close() // too late, nobody is waiting
            }

            override fun onFailure(code: Int) {
                when (code) {
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> done.complete(null)
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                        done.completeExceptionally(PhoneError("This app does not allow screenshots."))
                    else -> done.completeExceptionally(PhoneError("The phone could not take a screenshot (error $code)."))
                }
            }
        })
        val result = try {
            done.get(5, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            if (done.cancel(false)) throw e
            done.join()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        if (result == null) SystemClock.sleep(350)
        return result
    }

    private fun copy(result: ScreenshotResult): Bitmap = result.hardwareBuffer.use { buffer ->
        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
        hardware?.copy(Bitmap.Config.ARGB_8888, false).also { hardware?.recycle() }
    } ?: throw PhoneError("The phone could not take a screenshot.")

    private fun encode(full: Bitmap, grid: Boolean): Shot {
        val scale = max(1f, max(full.width, full.height) / SHOT_MAX.toFloat())
        val small = Bitmap.createScaledBitmap(full, (full.width / scale).roundToInt(), (full.height / scale).roundToInt(), true)
        if (small !== full) full.recycle()
        // Android blacks out windows that forbid screenshots instead of failing.
        val black = (1..15).all { y -> (1..15).all { x -> small.getPixel(small.width * x / 16, small.height * y / 16) == Color.BLACK } }
        val shown = if (grid && !black) small.copy(Bitmap.Config.ARGB_8888, true).also { drawGrid(it); if (small !== it) small.recycle() } else small
        val jpeg = ByteArrayOutputStream().also { shown.compress(Bitmap.CompressFormat.JPEG, 75, it) }.toByteArray()
        return Shot(jpeg, shown.width, shown.height, black, grid && !black).also { shown.recycle() }
    }

    /** Lines every GRID px with "x,y" where they cross, in light on dark so that they show on any screen. */
    private fun drawGrid(b: Bitmap) {
        val canvas = Canvas(b)
        val line = Paint().apply { strokeWidth = 1f }
        fun lines(color: Int, shift: Float) {
            line.color = color
            for (x in GRID until b.width step GRID) canvas.drawLine(x + shift, 0f, x + shift, b.height.toFloat(), line)
            for (y in GRID until b.height step GRID) canvas.drawLine(0f, y + shift, b.width.toFloat(), y + shift, line)
        }
        lines(Color.argb(70, 0, 0, 0), 1f)
        lines(Color.argb(150, 255, 0, 200), 0f)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f; typeface = Typeface.DEFAULT_BOLD; color = Color.WHITE }
        val back = Paint().apply { color = Color.argb(110, 120, 0, 90) }
        for (y in GRID until b.height step GRID) for (x in GRID until b.width step GRID) {
            val label = "$x,$y"
            canvas.drawRect(x + 1f, y + 1f, x + 4f + text.measureText(label), y + 13f, back)
            canvas.drawText(label, x + 3f, y + 11f, text)
        }
    }

    private fun Rect.toBox() = Box(left, top, right, bottom)
}
