package org.delwy.webpgallery

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.awxkee.jxlcoder.JxlChannelsConfiguration
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlCompressionOption
import com.awxkee.jxlcoder.JxlEffort
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

const val SIZE_LIMIT = 300L * 1024

enum class OutFormat(val ext: String, val mime: String) {
    WEBP("webp", "image/webp"),
    JXL("jxl", "image/jxl"),
}

data class Options(
    val quality: Int = 80,
    val pngLossless: Boolean = false,
    val trashOriginals: Boolean = true,
    val format: OutFormat = OutFormat.WEBP,
    /** Только для JXL: JPEG пакуется обратимо, без перекодирования пикселей */
    val jxlJpegLossless: Boolean = true,
)

data class Result(val before: Long, val after: Long, val skipped: Boolean = false)

/** Через MediaStore новые фото можно создавать только в DCIM и Pictures */
fun needsInPlace(img: GalleryImage): Boolean =
    !(img.relativePath.startsWith("DCIM") || img.relativePath.startsWith("Pictures"))

object ImageProcessor {

    /** Новый файл через MediaStore в DCIM/Pictures (рядом с оригиналом) */
    fun process(cr: ContentResolver, img: GalleryImage, opt: Options): Result {
        val bytes = cr.openInputStream(img.uri)!!.use { it.readBytes() }
        val isPng = img.mime == "image/png"
        val base = img.name.substringBeforeLast('.')
        val origExt = img.name.substringAfterLast('.', if (isPng) "png" else "jpg")

        var data: ByteArray? = null
        var ext = origExt
        var outMime = img.mime

        if (bytes.size > SIZE_LIMIT) {
            convert(cr, img, bytes, opt)?.let {
                data = it.data
                ext = it.ext
                outMime = it.mime
            }
        }
        val out: ByteArray = data ?: stripMetadata(cr, img.uri, img.mime, bytes)

        if (outMime == img.mime && out.size == bytes.size) {
            return Result(bytes.size.toLong(), bytes.size.toLong(), skipped = true)
        }

        val dir = if (!needsInPlace(img)) img.relativePath else "Pictures/WebP Gallery"

        val taken = img.date
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$base.$ext")
            put(MediaStore.Images.Media.MIME_TYPE, outMime)
            put(MediaStore.Images.Media.RELATIVE_PATH, dir)
            put(MediaStore.Images.Media.DATE_TAKEN, taken)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val newUri = cr.insert(collection, values) ?: error("insert failed")
        try {
            cr.openOutputStream(newUri)!!.use { it.write(out) }
            setFileTime(cr, newUri, img.dateModified * 1000)
            cr.update(newUri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
            restoreDates(cr, newUri, taken, img.dateModified)
        } catch (e: Throwable) {
            cr.delete(newUri, null, null)
            throw e
        }
        return Result(bytes.size.toLong(), out.size.toLong())
    }

    /**
     * Сжатие рядом с оригиналом (фото вне DCIM/Pictures). Нужен доступ «Все файлы».
     * Оригинал не трогает: его отправит в корзину GalleryViewModel.
     */
    fun processBesideOriginal(ctx: Context, img: GalleryImage, opt: Options): Result {
        val cr = ctx.contentResolver
        val src = File(pathOf(cr, img.uri) ?: error("нет пути к файлу"))
        val bytes = src.readBytes()
        val isPng = img.mime == "image/png"
        val base = src.nameWithoutExtension
        var ext = src.extension.ifEmpty { if (isPng) "png" else "jpg" }
        var outMime = img.mime

        var data: ByteArray? = null
        if (bytes.size > SIZE_LIMIT) {
            convert(cr, img, bytes, opt)?.let {
                data = it.data
                ext = it.ext
                outMime = it.mime
            }
        }
        val out: ByteArray = data ?: stripMetadata(cr, img.uri, img.mime, bytes)

        if (outMime == img.mime && out.size == bytes.size) {
            return Result(bytes.size.toLong(), bytes.size.toLong(), skipped = true)
        }

        // Оригинал ещё существует, поэтому при совпадении имени добавляем (1), (2)…
        var dst = File(src.parentFile, "$base.$ext")
        var n = 1
        while (dst.exists()) {
            dst = File(src.parentFile, "$base ($n).$ext")
            n++
        }
        dst.writeBytes(out)
        dst.setLastModified(img.dateModified * 1000)
        scanFile(ctx, dst, outMime)
        uriForPath(cr, dst.absolutePath)?.let { restoreDates(cr, it, img.date, img.dateModified) }
        return Result(bytes.size.toLong(), out.size.toLong())
    }

    /** Очистка метаданных прямо в файле (нужен createWriteRequest). Всё считается в памяти до записи. */
    fun cleanInPlace(cr: ContentResolver, img: GalleryImage) {
        val bytes = cr.openInputStream(img.uri)!!.use { it.readBytes() }
        val clean = stripMetadata(cr, img.uri, img.mime, bytes)
        cr.openOutputStream(img.uri, "wt")!!.use { it.write(clean) }
        setFileTime(cr, img.uri, img.dateModified * 1000)
        restoreDates(cr, img.uri, img.date, img.dateModified)
    }

    // ---------- Файлы и индекс MediaStore ----------

    private fun pathOf(cr: ContentResolver, uri: Uri): String? {
        cr.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    /** Заставляет MediaStore сразу проиндексировать новый файл */
    private fun scanFile(ctx: Context, f: File, mime: String) {
        val latch = CountDownLatch(1)
        MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime)) { _, _ ->
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
    }

    private fun uriForPath(cr: ContentResolver, path: String): Uri? {
        val coll = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        cr.query(
            coll,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DATA}=?",
            arrayOf(path),
            null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val base = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                return ContentUris.withAppendedId(base, c.getLong(0))
            }
        }
        return null
    }

    // ---------- Даты ----------

    fun restoreDates(cr: ContentResolver, uri: Uri, takenMs: Long, modifiedSec: Long) {
        try {
            cr.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.DATE_TAKEN, takenMs)
            }, null, null)
        } catch (e: Throwable) {
        }
        try {
            cr.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.DATE_MODIFIED, modifiedSec)
            }, null, null)
        } catch (e: Throwable) {
        }
    }

    private fun setFileTime(cr: ContentResolver, uri: Uri, modifiedMs: Long) {
        try {
            cr.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) File(c.getString(0)).setLastModified(modifiedMs)
            }
        } catch (e: Throwable) {
        }
    }

    // ---------- Метаданные ----------

    fun stripMetadata(cr: ContentResolver, uri: Uri, mime: String, bytes: ByteArray): ByteArray =
        when (mime) {
            "image/png" -> stripPng(bytes)
            "image/webp" -> stripWebp(bytes)
            else -> stripJpeg(cr, uri, bytes)
        }

    // ---------- Конвертация (WebP / JPEG XL) ----------

    private class Converted(val data: ByteArray, val ext: String, val mime: String)

    /** null — формат не дал выигрыша (или не удалось), тогда файл остаётся прежним */
    private fun convert(cr: ContentResolver, img: GalleryImage, bytes: ByteArray, opt: Options): Converted? {
        val isPng = img.mime == "image/png"
        val data = when (opt.format) {
            OutFormat.WEBP -> toWebp(cr, img.uri, isPng, opt)
            OutFormat.JXL -> toJxl(cr, img, bytes, isPng, opt) ?: return null
        }
        return if (data.size < bytes.size) Converted(data, opt.format.ext, opt.format.mime) else null
    }

    // ---------- JPEG XL ----------

    private fun toJxl(cr: ContentResolver, img: GalleryImage, bytes: ByteArray, isPng: Boolean, opt: Options): ByteArray? {
        if (!isPng && opt.jxlJpegLossless) {
            // Обратимый транскод: пиксели не перекодируются. Метаданные убираем заранее,
            // иначе libjxl унесёт EXIF/XMP внутрь .jxl. Экзотические JPEG кодер может не принять.
            return try {
                JxlCoder.Convenience.construct(stripMetadata(cr, img.uri, img.mime, bytes))
            } catch (e: Exception) {
                null
            }
        }
        var bmp = decode(cr, img.uri)
        try {
            if (bmp.config != Bitmap.Config.ARGB_8888) {
                val copy = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: error("не удалось преобразовать кадр")
                bmp.recycle()
                bmp = copy
            }
            val lossless = isPng && opt.pngLossless
            return JxlCoder.encode(
                bmp,
                channelsConfiguration = if (isPng) JxlChannelsConfiguration.RGBA else JxlChannelsConfiguration.RGB,
                compressionOption = if (lossless) JxlCompressionOption.LOSSLESS else JxlCompressionOption.LOSSY,
                effort = JxlEffort.HARE, // 5 из 10: быстрее на телефоне, выигрыш старших уровней невелик
                quality = if (lossless) 100 else opt.quality,
            )
        } finally {
            bmp.recycle()
        }
    }

    // ---------- WebP ----------

    private fun toWebp(cr: ContentResolver, uri: Uri, isPng: Boolean, opt: Options): ByteArray {
        val bmp = decode(cr, uri)
        try {
            val (fmt, q) =
                if (isPng && opt.pngLossless) Bitmap.CompressFormat.WEBP_LOSSLESS to 100
                else Bitmap.CompressFormat.WEBP_LOSSY to opt.quality
            return ByteArrayOutputStream().also { bmp.compress(fmt, q, it) }.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    // ImageDecoder сам применяет EXIF-поворот, поэтому картинка не «ляжет на бок»
    private fun decode(cr: ContentResolver, uri: Uri): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { dec, _, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    // Удаляем чанки EXIF и XMP из RIFF-контейнера и сбрасываем флаги в VP8X
    private fun stripWebp(src: ByteArray): ByteArray {
        if (src.size < 12 ||
            String(src, 0, 4, Charsets.ISO_8859_1) != "RIFF" ||
            String(src, 8, 4, Charsets.ISO_8859_1) != "WEBP"
        ) return src
        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 12)
        var i = 12
        while (i + 8 <= src.size) {
            val type = String(src, i, 4, Charsets.ISO_8859_1)
            val len = ByteBuffer.wrap(src, i + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val dataEnd = i + 8 + len
            if (len < 0 || dataEnd > src.size) {
                out.write(src, i, src.size - i)
                break
            }
            val end = minOf(dataEnd + (len and 1), src.size)
            when (type) {
                "EXIF", "XMP " -> {}
                "VP8X" -> {
                    val chunk = src.copyOfRange(i, end)
                    chunk[8] = (chunk[8].toInt() and 0x0C.inv()).toByte()
                    out.write(chunk)
                }
                else -> out.write(src, i, end - i)
            }
            i = end
        }
        val res = out.toByteArray()
        ByteBuffer.wrap(res, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(res.size - 8)
        return res
    }

    // ---------- JPEG: удаляем метаданные без перекодирования ----------

    private fun stripJpeg(cr: ContentResolver, uri: Uri, src: ByteArray): ByteArray {
        val orientation = ExifInterface(ByteArrayInputStream(src))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        if (orientation != ExifInterface.ORIENTATION_NORMAL &&
            orientation != ExifInterface.ORIENTATION_UNDEFINED
        ) {
            // Тег поворота исчезнет вместе с EXIF, поэтому физически поворачиваем пиксели
            val bmp = decode(cr, uri)
            try {
                return ByteArrayOutputStream()
                    .also { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    .toByteArray()
            } finally {
                bmp.recycle()
            }
        }
        return stripJpegSegments(src)
    }

    private fun stripJpegSegments(src: ByteArray): ByteArray {
        if (src.size < 4 || src[0] != 0xFF.toByte() || src[1] != 0xD8.toByte()) return src
        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 2)
        var i = 2
        while (i + 4 <= src.size) {
            if (src[i] != 0xFF.toByte()) break
            val marker = src[i + 1].toInt() and 0xFF
            if (marker == 0xFF) { i++; continue }
            if (marker == 0xDA) break // SOS — дальше данные изображения
            val len = ((src[i + 2].toInt() and 0xFF) shl 8) or (src[i + 3].toInt() and 0xFF)
            val end = i + 2 + len
            if (end > src.size) break
            val isMpf = marker == 0xE2 && end - i >= 8 &&
                src[i + 4] == 'M'.code.toByte() && src[i + 5] == 'P'.code.toByte() &&
                src[i + 6] == 'F'.code.toByte()
            // APP1 (EXIF/XMP), APP13 (Photoshop/IPTC), COM, MPF — удаляем; ICC (APP2) и JFIF оставляем
            val drop = marker == 0xE1 || marker == 0xED || marker == 0xFE || isMpf
            if (!drop) out.write(src, i, end - i)
            i = end
        }
        // Копируем данные до первого EOI, всё что после (видео motion photo и т.п.) отбрасываем
        var j = i
        while (j + 1 < src.size && !(src[j] == 0xFF.toByte() && src[j + 1] == 0xD9.toByte())) j++
        val tail = if (j + 1 < src.size) j + 2 else src.size
        out.write(src, i, tail - i)
        return out.toByteArray()
    }

    // ---------- PNG: выкидываем текстовые чанки и eXIf ----------

    private val pngDrop = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")

    private fun stripPng(src: ByteArray): ByteArray {
        if (src.size < 8) return src
        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 8)
        var i = 8
        while (i + 12 <= src.size) {
            val len = ByteBuffer.wrap(src, i, 4).int
            val type = String(src, i + 4, 4, Charsets.ISO_8859_1)
            val end = i + 12 + len
            if (len < 0 || end > src.size) {
                out.write(src, i, src.size - i)
                break
            }
            if (type !in pngDrop) out.write(src, i, 12 + len)
            i = end
        }
        return out.toByteArray()
    }
}
