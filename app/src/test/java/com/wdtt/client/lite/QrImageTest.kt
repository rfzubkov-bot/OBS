package com.wdtt.client.lite

import android.graphics.Bitmap
import android.graphics.Color
import com.wdtt.client.ui.components.surface.encodeQrMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrImageTest {
    /** Снимок экрана: код не на весь кадр, вокруг фон. */
    private fun picture(text: String, dark: Int, light: Int): Bitmap {
        val m = encodeQrMatrix(text)
        val scale = 7
        val b = Bitmap.createBitmap(900, 1400, Bitmap.Config.ARGB_8888)
        b.eraseColor(light)
        for (y in 0 until m.height * scale) for (x in 0 until m.width * scale) {
            if (m[x / scale, y / scale]) b.setPixel(120 + x, 500 + y, dark)
        }
        return b
    }

    @Test fun readsFromPicture() {
        val text = "wdtt://example.org:56000?password=abc#Тест"
        assertEquals(text, QrImage.decode(picture(text, Color.BLACK, Color.WHITE)))
        assertEquals(text, QrImage.decode(picture(text, Color.WHITE, Color.BLACK)))
        assertNull(QrImage.decode(Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }))
    }
}
