package com.wdtt.client.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** QR-код с картинки из галереи (2.2.60, план п. 43). */
object QrImage {
    private const val MAX_SIDE = 2000

    suspend fun read(context: Context, uri: Uri): String? = withContext(Dispatchers.Default) {
        runCatching {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val side = maxOf(info.size.width, info.size.height)
                if (side > MAX_SIDE) d.setTargetSize(
                    (info.size.width * MAX_SIDE / side).coerceAtLeast(1),
                    (info.size.height * MAX_SIDE / side).coerceAtLeast(1),
                )
            }
            decode(bitmap)
        }.getOrNull()
    }

    internal fun decode(bitmap: Bitmap): String? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        val source = RGBLuminanceSource(w, h, pixels)
        val hints = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
        )
        // Второй проход — светлый код на тёмном фоне.
        return listOf(source, source.invert()).firstNotNullOfOrNull {
            runCatching { MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(it)), hints).text }.getOrNull()
        }
    }
}
