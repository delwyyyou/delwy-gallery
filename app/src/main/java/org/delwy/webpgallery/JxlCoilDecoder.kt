package org.delwy.webpgallery

import android.graphics.drawable.BitmapDrawable
import coil.ImageLoader
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.decode.ImageSource
import coil.fetch.SourceResult
import coil.request.Options
import coil.size.Dimension
import com.awxkee.jxlcoder.JxlCoder
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString

/** Показ .jxl в Coil: Android сам JPEG XL не декодирует */
class JxlCoilDecoder(
    private val source: ImageSource,
    private val options: Options,
) : Decoder {

    override suspend fun decode(): DecodeResult {
        val bytes = source.source().readByteArray()
        val w = (options.size.width as? Dimension.Pixels)?.px ?: -1
        val h = (options.size.height as? Dimension.Pixels)?.px ?: -1
        // Для плиток сетки декодируем сразу в нужном размере, иначе 12-Мпикс кадр × десятки плиток
        val sampled = w > 0 && h > 0
        val bmp = if (sampled) JxlCoder.decodeSampled(bytes, w, h) else JxlCoder.decode(bytes)
        return DecodeResult(BitmapDrawable(options.context.resources, bmp), isSampled = sampled)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val isJxl = result.mimeType == "image/jxl" || sniff(result.source.source())
            return if (isJxl) JxlCoilDecoder(result.source, options) else null
        }

        // Голый codestream: FF 0A. Контейнер ISO BMFF: 00 00 00 0C "JXL " 0D 0A 87 0A
        private fun sniff(s: BufferedSource): Boolean =
            s.rangeEquals(0, byteArrayOf(0xFF.toByte(), 0x0A).toByteString()) ||
                s.rangeEquals(4, "JXL ".encodeUtf8())
    }
}
