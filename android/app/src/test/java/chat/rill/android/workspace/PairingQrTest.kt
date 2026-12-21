package chat.rill.android.workspace

import chat.rill.server.OpenCode
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test

class PairingQrTest {
    @Test fun `decode padded rotated camera frames and preview only valid HTTPS pairing origins`() {
        val href = "https://example.org:8443/auth/connect/qr-demo"
        val size = 320
        val stride = size + 8
        val pixels = ByteArray(stride * size)
        assertNull(readPairingQr(pixels, size, size, stride))
        for (text in listOf(href, href.replace("https", "http"), "not a pairing link")) {
            val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
            for (y in 0 until size) for (x in 0 until size) {
                pixels[y * stride + x] = if (code[y, size - x - 1]) 0 else -1
            }
            val decoded = readPairingQr(pixels, size, size, stride)
            assertEquals(text, decoded)
            assertEquals(if (text == href) "https://example.org:8443" else null, OpenCode.pairingOrigin(decoded!!))
        }
    }
}
