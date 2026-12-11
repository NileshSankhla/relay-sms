package `in`.relaysms.v2.receiver

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.concurrent.atomic.AtomicBoolean

object QrCodeSupport {
    private val decodeHints = mapOf(
        DecodeHintType.CHARACTER_SET to "UTF-8",
        DecodeHintType.TRY_HARDER to true
    )

    fun generateQrBitmap(payloadBytes: ByteArray, sizePx: Int = 512): Bitmap {
        val text = String(payloadBytes, Charsets.UTF_8)
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val offset = y * w
            for (x in 0 until w) {
                pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    fun decodeQrFromBitmap(bitmap: Bitmap): ByteArray? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)
        val binary = BinaryBitmap(HybridBinarizer(source))
        return try {
            val res = QRCodeReader().decode(binary, decodeHints)
            res.text.toByteArray(Charsets.UTF_8)
        } catch (_: NotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    class CameraQrAnalyzer(
        private val onBytesDecoded: (ByteArray) -> Unit
    ) : ImageAnalysis.Analyzer {
        private val reader = QRCodeReader()
        private val delivered = AtomicBoolean(false)

        fun reset() {
            delivered.set(false)
        }

        override fun analyze(image: ImageProxy) {
            try {
                if (delivered.get()) return
                val fmt = image.format
                if (fmt != ImageFormat.YUV_420_888 && fmt != ImageFormat.YUV_422_888 && fmt != ImageFormat.YUV_444_888) {
                    return
                }
                val yPlane = image.planes[0]
                val buf = yPlane.buffer
                val rowStride = yPlane.rowStride
                val w = image.width
                val h = image.height
                val yBytes = ByteArray(buf.remaining())
                buf.get(yBytes)
                val dataWidth = if (rowStride >= w) rowStride else w
                if (yBytes.size < dataWidth * h) return
                val source = PlanarYUVLuminanceSource(
                    yBytes,
                    dataWidth,
                    h,
                    0,
                    0,
                    w,
                    h,
                    false
                )
                val binary = BinaryBitmap(HybridBinarizer(source))
                val res = try {
                    reader.decode(binary, decodeHints)
                } catch (_: NotFoundException) {
                    null
                } finally {
                    reader.reset()
                }
                if (res != null && delivered.compareAndSet(false, true)) {
                    onBytesDecoded(res.text.toByteArray(Charsets.UTF_8))
                }
            } finally {
                image.close()
            }
        }
    }
}
