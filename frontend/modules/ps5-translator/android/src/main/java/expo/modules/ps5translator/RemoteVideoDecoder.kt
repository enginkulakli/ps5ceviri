package expo.modules.ps5translator

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer
import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.OcrFrame
import expo.modules.ps5translator.core.PhoneSignature
import expo.modules.ps5translator.core.pixelCrop
import expo.modules.ps5translator.core.copyLuma

/** The transport thread feeds compressed samples. The service worker drains decoded frames. */
internal class RemoteVideoDecoder {
  private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
    try {
      configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
      }, null, null, 0)
      start()
    } catch (error: Exception) {
      release()
      throw error
    }
  }
  private val outputInfo = MediaCodec.BufferInfo()
  private var parameterSets: ByteArray? = null
  private var lastPresentationUs = 0L

  /** The input ByteBuffer is valid only during this call. */
  fun queue(sample: ByteBuffer): Boolean {
    if (isCodecConfig(sample)) {
      if (sample.remaining() > 64 * 1024) return false
      parameterSets = ByteArray(sample.remaining()).also(sample::get)
      return true
    }
    parameterSets?.let { pending ->
      if (!queueInput(ByteBuffer.wrap(pending), MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) return false
      parameterSets = null
    }
    return queueInput(sample, 0)
  }

  private fun isCodecConfig(sample: ByteBuffer): Boolean {
    var offset = sample.position()
    var hasParameterSet = false
    while (offset + 3 < sample.limit()) {
      if (sample.get(offset).toInt() == 0 && sample.get(offset + 1).toInt() == 0 &&
        sample.get(offset + 2).toInt() == 1) {
        val type = sample.get(offset + 3).toInt() and 0x1f
        if (type in 1..5) return false // This access unit also contains a picture.
        if (type == 7 || type == 8) hasParameterSet = true
        offset += 4
      } else offset++
    }
    return hasParameterSet
  }

  private fun queueInput(sample: ByteBuffer, flags: Int): Boolean {
    val index = codec.dequeueInputBuffer(0)
    if (index < 0) return false
    val size = sample.remaining()
    val input = codec.getInputBuffer(index)
    if (input == null || size > input.remaining()) {
      codec.queueInputBuffer(index, 0, 0, lastPresentationUs, 0)
      return false
    }
    input.put(sample)
    lastPresentationUs = maxOf(lastPresentationUs + 1, SystemClock.elapsedRealtimeNanos() / 1000)
    codec.queueInputBuffer(index, 0, size, lastPresentationUs, flags)
    return true
  }

  fun drain(needImage: () -> Boolean, onFrame: (Image?) -> Unit) {
    repeat(12) {
      val index = codec.dequeueOutputBuffer(outputInfo, 0)
      if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
      if (index < 0) return@repeat
      try {
        if (outputInfo.size > 0 && outputInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
          val image = if (needImage()) {
            checkNotNull(codec.getOutputImage(index)) { "H.264 çözücüsü okunabilir YUV karesi vermedi." }
          } else null
          image.use { onFrame(it) }
        }
      } finally {
        codec.releaseOutputBuffer(index, false)
      }
    }
  }

  /** Called after the transport has stopped invoking queue(). */
  fun close() = codec.release()
}

internal data class SubtitleRegion(val x: Double, val y: Double, val width: Double, val height: Double) {
  fun crop(image: Image, exclusions: List<FrameRect> = emptyList()): OcrFrame {
    check(image.format == ImageFormat.YUV_420_888) { "Video decoder did not return YUV_420_888" }
    val bounds = image.cropRect
    val crop = FrameRect(x, y, width, height).pixelCrop(bounds.width(), bounds.height())
    val left = bounds.left + crop.left
    val top = bounds.top + crop.top
    val w = crop.width
    val h = crop.height
    val plane = image.planes[0]
    val bytes = ByteArray(w * h * 3 / 2)
    crop.copy(left = left, top = top).copyLuma(plane.buffer, plane.rowStride, plane.pixelStride, bytes)
    for (excluded in exclusions) {
      val fromX = (bounds.left + (excluded.x * bounds.width()).toInt() - left).coerceIn(0, w)
      val toX = (bounds.left + ((excluded.x + excluded.w) * bounds.width()).toInt() - left).coerceIn(0, w)
      val fromY = (bounds.top + (excluded.y * bounds.height()).toInt() - top).coerceIn(0, h)
      val toY = (bounds.top + ((excluded.y + excluded.h) * bounds.height()).toInt() - top).coerceIn(0, h)
      for (row in fromY until toY) bytes.fill(16, row * w + fromX, row * w + toX)
    }
    bytes.fill(128.toByte(), w * h)
    return OcrFrame(bytes, w, h)
  }
}

internal fun Image.phoneSignature(screen: FrameRect? = null): PhoneSignature {
  val bounds = cropRect
  val plane = planes[0]
  val bytes = plane.buffer
  val crop = screen?.pixelCrop(bounds.width(), bounds.height())
  val origin = bytes.position() + (bounds.top + (crop?.top ?: 0)) * plane.rowStride +
    (bounds.left + (crop?.left ?: 0)) * plane.pixelStride
  return PhoneSignature.sample(crop?.width ?: bounds.width(), crop?.height ?: bounds.height()) { x, y ->
    bytes.get(origin + y * plane.rowStride + x * plane.pixelStride).toInt() and 255
  }
}

/** The OCR crop is greyscale. Keep a separate compact chroma-aware grid for chat boundaries. */
internal fun Image.chatGrid(screen: FrameRect? = null): expo.modules.ps5translator.core.BubbleReader {
  val bounds = android.graphics.Rect(cropRect)
  if (screen != null) {
    val crop = screen.pixelCrop(bounds.width(), bounds.height())
    val x = bounds.left + crop.left
    val y = bounds.top + crop.top
    bounds.set(x, y, x+crop.width, y+crop.height)
  }
  val step = maxOf(1, (bounds.width()+799)/800)
  val w = bounds.width()/step
  val h = bounds.height()/step
  val planes = this.planes
  val bytes = planes.map { it.buffer.duplicate() }
  fun sample(index: Int, x: Int, y: Int): Int {
    val p = planes[index]
    val b = bytes[index]
    return b.get(b.position()+y*p.rowStride+x*p.pixelStride).toInt() and 255
  }
  val colors = IntArray(w*h) { i ->
    val x = bounds.left+i%w*step
    val y = bounds.top+i/w*step
    val light = (sample(0,x,y)-16)*298
    val u = sample(1,x/2,y/2)-128
    val v = sample(2,x/2,y/2)-128
    val r = ((light+409*v+128) shr 8).coerceIn(0,255)
    val g = ((light-100*u-208*v+128) shr 8).coerceIn(0,255)
    val b = ((light+516*u+128) shr 8).coerceIn(0,255)
    (r shl 16) or (g shl 8) or b
  }
  return expo.modules.ps5translator.core.BubbleReader(w,h, handsetCrop = screen != null) { x,y -> colors[y*w+x] }
}
