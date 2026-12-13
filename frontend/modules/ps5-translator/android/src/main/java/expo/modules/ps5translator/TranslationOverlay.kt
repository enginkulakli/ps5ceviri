package expo.modules.ps5translator

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/** Touch-through, screen-positioned translated text blocks. */
internal object TranslationOverlay {
  internal data class Block(
    val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val frameWidth: Int, val frameHeight: Int, val bubble: expo.modules.ps5translator.core.Bubble? = null
  )

  private var root: FrameLayout? = null
  private var manager: WindowManager? = null
  private var lastBlocks: List<Block> = emptyList()

  fun show(context: Context, text: String) {
    if (text.isBlank()) {
      showBlocks(context, emptyList())
      return
    }
    // Backwards-compatible manual caption path.
    val metrics = context.resources.displayMetrics
    showBlocks(context, listOf(Block(text, 20, (metrics.heightPixels * .78f).toInt(),
      metrics.widthPixels - 20, (metrics.heightPixels * .9f).toInt(),
      metrics.widthPixels, metrics.heightPixels)))
  }

  fun showBlocks(context: Context, blocks: List<Block>) {
    if (!Settings.canDrawOverlays(context)) throw IllegalStateException("Overlay permission required")
    val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    if (blocks.isEmpty()) {
      lastBlocks = emptyList()
      root?.let { runCatching { (manager ?: wm).removeView(it) } }
      root = null
      manager = null
      return
    }
    if (root != null && blocks.size == lastBlocks.size && blocks.indices.all { index ->
      val old = lastBlocks[index]
      val next = blocks[index]
      old.text == next.text && old.bubble?.lane == next.bubble?.lane && old.bubble?.darkInk == next.bubble?.darkInk && old.frameWidth == next.frameWidth && old.frameHeight == next.frameHeight &&
        kotlin.math.abs(old.left - next.left) <= 4 && kotlin.math.abs(old.top - next.top) <= 4 &&
        kotlin.math.abs(old.right - next.right) <= 4 && kotlin.math.abs(old.bottom - next.bottom) <= 4
    }) return
    lastBlocks = blocks.toList()
    val layer = root ?: FrameLayout(context).also { container ->
      val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
          WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
          WindowManager.LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT
      )
      params.gravity = Gravity.TOP or Gravity.START
      wm.addView(container, params)
      manager = wm
      root = container
    }
    var used = 0
    val metrics = context.resources.displayMetrics
    val screenW = metrics.widthPixels
    val screenH = metrics.heightPixels
    val density = metrics.density
    for (block in blocks.take(32)) {
      if (block.text.isBlank() || block.frameWidth <= 0 || block.frameHeight <= 0) continue
      val scaleX = screenW.toFloat() / block.frameWidth
      val scaleY = screenH.toFloat() / block.frameHeight
      val x = (block.left * scaleX).toInt().coerceIn(0, screenW - 1)
      val y = (block.top * scaleY).toInt().coerceIn(0, screenH - 1)
      val bubble = block.bubble
      val width = ((block.right - block.left) * scaleX).toInt()
        .coerceAtLeast(if (bubble == null) (90 * density).toInt() else 1).coerceAtMost(screenW - x)
      val height = ((block.bottom - block.top) * scaleY).toInt()
        .coerceAtLeast(if (bubble == null) (32 * density).toInt() else 1).coerceAtMost(screenH - y)
      val label = (layer.getChildAt(used) as? TextView ?: TextView(context)).apply {
        if (text.toString() != block.text) text = block.text
        setTextColor(if (bubble?.darkInk == true) Color.BLACK else Color.WHITE)
        setBackgroundColor(bubble?.let { it.rgb or Color.BLACK } ?: Color.argb(235, 12, 12, 12))
        textSize = 14f
        gravity = when (bubble?.lane) {
          expo.modules.ps5translator.core.Lane.LEFT -> Gravity.START or Gravity.CENTER_VERTICAL
          expo.modules.ps5translator.core.Lane.RIGHT -> Gravity.END or Gravity.CENTER_VERTICAL
          else -> Gravity.CENTER
        }
        includeFontPadding = bubble == null
        ellipsize = if (bubble != null) android.text.TextUtils.TruncateAt.END else null
        setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
        maxLines = if (bubble == null) 5 else (height / (9*density)).toInt().coerceIn(1,20)
      }
      if (Build.VERSION.SDK_INT >= 26) label.setAutoSizeTextTypeUniformWithConfiguration(
        8, 16, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
      val layout = FrameLayout.LayoutParams(width, height).apply {
        leftMargin = x
        topMargin = y
      }
      if (label.parent == null) layer.addView(label, layout) else label.layoutParams = layout
      used++
    }
    while (layer.childCount > used) layer.removeViewAt(layer.childCount - 1)
  }
}
