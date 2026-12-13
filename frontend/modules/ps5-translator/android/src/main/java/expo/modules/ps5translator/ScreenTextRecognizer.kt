package expo.modules.ps5translator

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * Device-local OCR engine. Accepts a JPEG/PNG frame (base64), returns text blocks
 * with screen-space rectangles. The caller owns MediaProjection consent/capture.
 */
internal object ScreenTextRecognizer {
  private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

  fun recognize(base64Frame: String, smart: Boolean = false): ArrayList<android.os.Bundle> {
    val encoded = base64Frame.substringAfter("base64,", base64Frame)
    val bytes = Base64.decode(encoded, Base64.DEFAULT)
    require(bytes.size <= 12 * 1024 * 1024) { "Frame exceeds 12 MB" }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
      ?: throw IllegalArgumentException("Invalid image frame")
    try {
      val image = InputImage.fromBitmap(bitmap, 0)
      val result = Tasks.await(recognizer.process(image), 15, TimeUnit.SECONDS)
      if (smart) {
        val w = bitmap.width
        val h = bitmap.height
        val reader = expo.modules.ps5translator.core.BubbleReader(w,h) { x,y -> bitmap.getPixel(x,y) }
        val lines = result.textBlocks.flatMapIndexed { i, block ->
          block.lines.mapNotNull { line ->
            val r = line.boundingBox ?: return@mapNotNull null
            if (!r.intersect(0,0,w,h)) return@mapNotNull null
            expo.modules.ps5translator.core.OcrLine(line.text, expo.modules.ps5translator.core.FrameRect(
              r.left.toDouble()/w,r.top.toDouble()/h,r.width().toDouble()/w,r.height().toDouble()/h),i)
          }
        }
        val messages = reader.messages(lines)
        if (messages.any { it.bubble != null }) return ArrayList(messages.map { m ->
          android.os.Bundle().apply {
            putString("text",m.text)
            putInt("frameWidth",w)
            putInt("frameHeight",h)
            putInt("left",(m.rect.x*w).toInt())
            putInt("top",(m.rect.y*h).toInt())
            putInt("right",((m.rect.x+m.rect.w)*w).toInt())
            putInt("bottom",((m.rect.y+m.rect.h)*h).toInt())
            m.bubble?.let { putInt("rgb",it.rgb); putString("lane",it.lane.name) }
          }
        })
      }
      return ArrayList(result.textBlocks.mapNotNull { block ->
        val rect = block.boundingBox?.takeUnless { it.isEmpty } ?: Rect().apply {
          block.lines.forEach { line -> line.boundingBox?.let { union(it) } }
        }
        if (!rect.intersect(0, 0, bitmap.width, bitmap.height)) return@mapNotNull null
        android.os.Bundle().apply {
          putString("text", block.text)
          putInt("left", rect.left)
          putInt("top", rect.top)
          putInt("right", rect.right)
          putInt("bottom", rect.bottom)
          putInt("frameWidth", bitmap.width)
          putInt("frameHeight", bitmap.height)
        }
      })
    } finally {
      bitmap.recycle()
    }
  }
}
