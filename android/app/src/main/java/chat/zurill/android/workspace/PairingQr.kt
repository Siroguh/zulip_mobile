package chat.zurill.android.workspace

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** CameraX YUV_420_888 has one byte per luma pixel, with possible padding at each row end. */
internal fun readPairingQr(luma: ByteArray, width: Int, height: Int, rowStride: Int): String? {
    val image = PlanarYUVLuminanceSource(luma, rowStride, height, 0, 0, width, height, false)
    fun decode(source: LuminanceSource) = try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
    // The CLI draws its QR using the terminal's foreground and background colors.
    return decode(image) ?: decode(image.invert())
}
