package org.delwy.webpgallery

import android.app.Application
import android.content.ContentResolver
import android.content.ContentUris
import android.content.IntentSender
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Фото тяжелее этого размера обрабатываются по одному, чтобы не упереться в память */
private const val PARALLEL_MAX_BYTES = 8L * 1024 * 1024

/** Фото или видео */
data class GalleryImage(
    val id: Long,
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val dateTaken: Long,    // мс, может быть 0
    val dateModified: Long, // секунды
    val relativePath: String,
    val expires: Long,      // секунды; для элементов в корзине — когда удалятся сами
    val duration: Long,     // мс, только для видео
) {
    val isVideo get() = mime.startsWith("video/")
    val canProcess get() = mime == "image/jpeg" || mime == "image/png"
    val canTranscode get() = isVideo && mime != "video/webm"
    val isBig get() = canProcess && size > SIZE_LIMIT

    /** Дата для сортировки: съёмка, а если её нет — время изменения (мс) */
    val date: Long get() = if (dateTaken > 0) dateTaken else dateModified * 1000
}

data class Album(val path: String, val name: String, val count: Int, val cover: GalleryImage)

enum class NavTab { GALLERY, ALBUMS, TRASH }

enum class SortMode(val label: String) {
    DATE_DESC("Сначала новые"),
    DATE_ASC("Сначала старые"),
    SIZE_DESC("Сначала крупные"),
}

sealed interface Entry { val key: String }
data class Header(val label: String, val ids: List<Long>) : Entry {
    override val key: String get() = "h:$label"
}
data class Photo(val img: GalleryImage, val index: Int) : Entry {
    override val key: String get() = "p:${img.id}"
}

fun formatSize(b: Long): String =
    if (b >= 1_048_576) String.format("%.1f МБ", b / 1_048_576.0) else "${b / 1024} КБ"

fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
}

fun albumName(path: String): String =
    path.trimEnd('/').substringAfterLast('/').ifEmpty { "Корень" }

private fun sortList(mode: SortMode, l: List<GalleryImage>) = when (mode) {
    SortMode.DATE_DESC -> l.sortedByDescending { it.date }
    SortMode.DATE_ASC -> l.sortedBy { it.date }
    SortMode.SIZE_DESC -> l.sortedByDescending { it.size }
}

/** Всё, что считается из сырых данных: тяжёлое, поэтому считаем не на главном потоке */
private class Derived(
    val images: List<GalleryImage>,
    val trash: List<GalleryImage>,
    val albums: List<Album>,
    val current: List<GalleryImage>,
    val entries: List<Entry>,
    val album: String?,
)

private fun derive(
    rawImages: List<GalleryImage>,
    rawTrash: List<GalleryImage>,
    sort: SortMode,
    tab: NavTab,
    album: String?,
): Derived {
    val imgs = sortList(sort, rawImages)
    val tr = sortList(sort, rawTrash)
    val albs = buildAlbums(rawImages)
    // если открытый альбом опустел — возвращаемся к списку альбомов
    val a = album?.takeIf { p -> albs.any { it.path == p } }
    val cur = when (tab) {
        NavTab.GALLERY -> imgs
        NavTab.TRASH -> tr
        NavTab.ALBUMS -> if (a == null) emptyList() else imgs.filter { it.relativePath == a }
    }
    return Derived(imgs, tr, albs, cur, buildEntries(cur, sort != SortMode.SIZE_DESC), a)
}

fun buildAlbums(list: List<GalleryImage>): List<Album> =
    list.groupBy { it.relativePath }
        .map { (path, items) -> Album(path, albumName(path), items.size, items.maxBy { it.date }) }
        .sortedByDescending { it.cover.date }

/** Форматтеры и «сегодня» создаются один раз, а не на каждый из десятков тысяч снимков */
private class DayLabeler {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val shortFmt = DateTimeFormatter.ofPattern("d MMMM", Locale.getDefault())
    private val longFmt = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault())
    private val cache = HashMap<LocalDate, String>()

    fun label(ms: Long): String {
        val date = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        return cache.getOrPut(date) {
            when {
                date == today -> "Сегодня"
                date == today.minusDays(1) -> "Вчера"
                date.year == today.year -> date.format(shortFmt)
                else -> date.format(longFmt)
            }
        }
    }
}

fun dayLabel(ms: Long): String = DayLabeler().label(ms)

fun buildEntries(list: List<GalleryImage>, grouped: Boolean): List<Entry> {
    if (!grouped) return list.mapIndexed { i, img -> Photo(img, i) }
    val out = mutableListOf<Entry>()
    val labeler = DayLabeler()
    list.withIndex().groupBy { labeler.label(it.value.date) }.forEach { (label, items) ->
        out += Header(label, items.map { it.value.id })
        items.forEach { out += Photo(it.value, it.index) }
    }
    return out
}

class GalleryViewModel(app: Application) : AndroidViewModel(app) {

    private enum class Op { TRASH, RESTORE, DELETE }

    /** Все фото и видео (имя осталось с прежних времён) */
    var images by mutableStateOf<List<GalleryImage>>(emptyList()); private set
    var trash by mutableStateOf<List<GalleryImage>>(emptyList()); private set
    var albums by mutableStateOf<List<Album>>(emptyList()); private set

    /** То, что сейчас показано в сетке: галерея, открытый альбом или корзина */
    var current by mutableStateOf<List<GalleryImage>>(emptyList()); private set
    var entries by mutableStateOf<List<Entry>>(emptyList()); private set

    var tab by mutableStateOf(NavTab.GALLERY); private set
    var album by mutableStateOf<String?>(null); private set
    var selected by mutableStateOf<Set<Long>>(emptySet()); private set
    var progress by mutableStateOf<Pair<Int, Int>?>(null); private set
    var subProgress by mutableFloatStateOf(0f); private set
    var sort by mutableStateOf(SortMode.DATE_DESC); private set
    var refreshing by mutableStateOf(false); private set
    var exifVersion by mutableIntStateOf(0); private set
    var message by mutableStateOf<String?>(null)

    val showTrash: Boolean get() = tab == NavTab.TRASH

    // Channel, а не SharedFlow: у SharedFlow без подписчиков (поворот экрана) событие теряется,
    // и inFlight навсегда застревает в true. Channel держит событие, пока Activity не вернётся.
    private val requestCh = Channel<IntentSender>(Channel.BUFFERED)
    private val cleanCh = Channel<IntentSender>(Channel.BUFFERED)
    private val allFilesCh = Channel<Unit>(Channel.CONFLATED)

    /** Корзина / удаление навсегда — после результата вызываем onSystemResult */
    val request: Flow<IntentSender> = requestCh.receiveAsFlow()

    /** Запрос на запись в файл (очистка EXIF) → onCleanResult */
    val cleanRequest: Flow<IntentSender> = cleanCh.receiveAsFlow()

    /** Нужен доступ «Все файлы» — MainActivity открывает настройки */
    val allFilesRequest: Flow<Unit> = allFilesCh.receiveAsFlow()

    private var rawImages = emptyList<GalleryImage>()
    private var rawTrash = emptyList<GalleryImage>()
    private var pendingClean: GalleryImage? = null

    private var loadJob: Job? = null
    private var runJob: Job? = null

    // Системные запросы идут пачками, чтобы не упереться в лимит размера PendingIntent
    private val queue = ArrayDeque<Pair<Op, List<Uri>>>()
    private var inFlight = false

    private val cr: ContentResolver get() = getApplication<Application>().contentResolver

    // ---------- Загрузка, обновление и сортировка ----------

    private suspend fun reload() {
        // два запроса к MediaStore идут параллельно
        val (a, t) = coroutineScope {
            val imgs = async(Dispatchers.IO) { query(false) }
            val tr = async(Dispatchers.IO) { query(true) }
            imgs.await() to tr.await()
        }
        rawImages = a
        rawTrash = t
        rebuildAsync()
        val ids = current.map { it.id }.toSet()
        selected = selected.filter { it in ids }.toSet()
    }

    /** Побеждает последний вызов: устаревшая загрузка не перезапишет более свежую */
    fun load(): Job {
        loadJob?.cancel()
        return viewModelScope.launch { reload() }.also { loadJob = it }
    }

    /** «Потяни для обновления» */
    fun refresh() {
        if (refreshing) return
        viewModelScope.launch {
            refreshing = true
            try {
                load().join()
                delay(400)
            } finally {
                refreshing = false
            }
        }
    }

    fun changeSort(mode: SortMode) {
        sort = mode
        viewModelScope.launch { rebuildAsync() }
    }

    /**
     * Сортировка, альбомы и группировка по дням — в Default. Если пока считали, пользователь
     * сменил вкладку, альбом или сортировку, результат устарел: считаем заново.
     */
    private suspend fun rebuildAsync() {
        while (true) {
            val ri = rawImages
            val rt = rawTrash
            val s = sort
            val t = tab
            val a = album
            val d = withContext(Dispatchers.Default) { derive(ri, rt, s, t, a) }
            if (s == sort && t == tab && a == album) {
                images = d.images
                trash = d.trash
                albums = d.albums
                album = d.album
                current = d.current
                entries = d.entries
                return
            }
        }
    }

    private fun rebuildEntries() {
        val a = album
        current = when (tab) {
            NavTab.GALLERY -> images
            NavTab.TRASH -> trash
            NavTab.ALBUMS -> if (a == null) emptyList() else images.filter { it.relativePath == a }
        }
        entries = buildEntries(current, sort != SortMode.SIZE_DESC)
    }

    // ---------- Вкладки и альбомы ----------

    fun openTab(t: NavTab) {
        tab = t
        album = null
        selected = emptySet()
        rebuildEntries()
    }

    fun openAlbum(path: String) {
        album = path
        selected = emptySet()
        rebuildEntries()
    }

    fun closeAlbum() {
        album = null
        selected = emptySet()
        rebuildEntries()
    }

    // ---------- Выбор ----------

    fun toggle(id: Long) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun toggleGroup(ids: List<Long>) {
        selected = if (selected.containsAll(ids)) selected - ids.toSet() else selected + ids
    }

    fun clearSelection() { selected = emptySet() }

    fun selectAll() { selected = current.map { it.id }.toSet() }

    private fun selectedUris(): List<Uri> = current.filter { it.id in selected }.map { it.uri }

    // ---------- Корзина (системные запросы пачками) ----------

    private fun enqueue(op: Op, uris: List<Uri>) {
        if (uris.isEmpty()) return
        uris.chunked(500).forEach { queue.add(op to it) }
        if (!inFlight) next()
    }

    private fun next() {
        val item = queue.removeFirstOrNull()
        if (item == null) {
            inFlight = false
            return
        }
        inFlight = true
        val (op, batch) = item
        viewModelScope.launch {
            try {
                val pi = withContext(Dispatchers.IO) {
                    when (op) {
                        Op.TRASH -> MediaStore.createTrashRequest(cr, batch, true)
                        Op.RESTORE -> MediaStore.createTrashRequest(cr, batch, false)
                        Op.DELETE -> MediaStore.createDeleteRequest(cr, batch)
                    }
                }
                requestCh.send(pi.intentSender)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // иначе inFlight остался бы true и очередь встала навсегда
                inFlight = false
                queue.clear()
                message = "Не удалось выполнить операцию: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /** Вызывается после ответа пользователя на системный диалог */
    fun onSystemResult(ok: Boolean) {
        inFlight = false
        if (ok) {
            selected = emptySet()
            next()
        } else {
            queue.clear()
        }
        load()
    }

    /** true — в корзину, false — восстановить */
    fun moveSelected(toTrash: Boolean) {
        enqueue(if (toTrash) Op.TRASH else Op.RESTORE, selectedUris())
    }

    fun deleteSelectedForever() {
        enqueue(Op.DELETE, selectedUris())
    }

    // ---------- Очистка EXIF прямо в файле ----------

    fun requestClean(img: GalleryImage) {
        pendingClean = img
        viewModelScope.launch {
            try {
                val pi = withContext(Dispatchers.IO) { MediaStore.createWriteRequest(cr, listOf(img.uri)) }
                cleanCh.send(pi.intentSender)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                pendingClean = null
                message = "Не удалось запросить доступ к файлу"
            }
        }
    }

    fun onCleanResult(ok: Boolean) {
        val img = pendingClean ?: return
        pendingClean = null
        if (!ok) return
        viewModelScope.launch {
            message = try {
                withContext(Dispatchers.IO) { ImageProcessor.cleanInPlace(cr, img) }
                "EXIF очищен"
            } catch (e: Throwable) {
                "Не удалось очистить EXIF"
            }
            exifVersion++
            load()
            // сканер MediaStore мог пересчитать дату уже после записи — возвращаем её ещё раз
            delay(1200)
            withContext(Dispatchers.IO) {
                ImageProcessor.restoreDates(cr, img.uri, img.date, img.dateModified)
            }
            load()
        }
    }

    // ---------- Сжатие фото и видео ----------

    fun cancelRun() {
        runJob?.cancel()
    }

    /** 2–3 фото одновременно: зависит от числа ядер и доступной памяти */
    private fun parallelWorkers(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        val heapMb = Runtime.getRuntime().maxMemory() / 1_048_576
        return if (cores >= 6 && heapMb >= 400) 3 else 2
    }

    /**
     * all = true — все JPEG/PNG в галерее (и видео, если vopt.include),
     * иначе только выбранные фото и видео.
     */
    fun run(opt: Options, vopt: VideoOptions, all: Boolean = false) {
        if (progress != null) return
        val imgs = images.filter { it.canProcess && (all || it.id in selected) }
        var vids = images.filter { it.canTranscode && (if (all) vopt.include else it.id in selected) }
        var note: String? = null
        if (vids.isNotEmpty() && !VideoTranscoder.isSupported()) {
            vids = emptyList()
            note = "нет VP9-кодера, видео пропущены"
        }
        val list = imgs + vids
        if (list.isEmpty()) {
            message = note?.let { "Нечего обрабатывать: $it" } ?: "Нет файлов для обработки"
            return
        }

        // Настройки «Все файлы» уводят из приложения, поэтому не стартуем, а просим доступ заранее
        if (imgs.any { needsInPlace(it) } && !Environment.isExternalStorageManager()) {
            allFilesCh.trySend(Unit)
            message = "Для фото вне DCIM и Pictures нужен доступ «Все файлы»"
            return
        }

        val total = list.size
        progress = 0 to total
        subProgress = 0f
        val app = getApplication<Application>()
        runJob = viewModelScope.launch {
            val job = coroutineContext.job
            val saved = AtomicLong(0)
            val ok = AtomicInteger(0)
            val skipped = AtomicInteger(0)
            val fail = AtomicInteger(0)
            val done = AtomicInteger(0)
            val firstError = AtomicReference<String?>(null)
            val processed = Collections.synchronizedList(mutableListOf<Uri>())
            val retry = Collections.synchronizedList(mutableListOf<GalleryImage>())
            var canceled = false

            fun bump() {
                val d = done.incrementAndGet()
                progress = minOf(d, total - 1) to total
            }

            fun onError(e: Throwable) {
                fail.incrementAndGet()
                firstError.compareAndSet(null, e.message ?: e.javaClass.simpleName)
            }

            suspend fun processPhoto(img: GalleryImage, retryOnOom: Boolean) {
                ensureActive() // отмена срабатывает между файлами
                try {
                    // NonCancellable: начатый файл дописывается и учитывается, иначе новая копия
                    // появилась бы, а оригинал в корзину не попал и получился бы дубль
                    val r = withContext(Dispatchers.IO + NonCancellable) {
                        if (needsInPlace(img)) ImageProcessor.processBesideOriginal(app, img, opt)
                        else ImageProcessor.process(cr, img, opt)
                    }
                    if (r.skipped) {
                        skipped.incrementAndGet()
                    } else {
                        saved.addAndGet(r.before - r.after)
                        ok.incrementAndGet()
                        // оригинал уходит в корзину (если включено); для DCIM/Pictures это и есть исходный файл
                        processed.add(img.uri)
                    }
                    bump()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OutOfMemoryError) {
                    if (retryOnOom) {
                        retry.add(img)
                    } else {
                        onError(IllegalStateException("не хватило памяти"))
                        bump()
                    }
                } catch (e: Throwable) {
                    onError(e)
                    bump()
                }
            }

            try {
                // 1. Обычные фото — пул из 2–3 воркеров, которые забирают файлы из очереди
                val small = imgs.filter { it.size <= PARALLEL_MAX_BYTES }
                val large = imgs.filter { it.size > PARALLEL_MAX_BYTES }
                if (small.isNotEmpty()) {
                    val parallel = small.size >= 2
                    val files = Channel<GalleryImage>(Channel.UNLIMITED)
                    small.forEach { files.trySend(it) }
                    files.close()
                    coroutineScope {
                        repeat(if (parallel) parallelWorkers() else 1) {
                            launch { for (img in files) processPhoto(img, retryOnOom = parallel) }
                        }
                    }
                }
                // 2. Тяжёлые фото и те, что не поместились в память, — по одному
                for (img in large + retry.toList()) {
                    processPhoto(img, retryOnOom = false)
                }

                // 3. Видео — строго по одному
                for ((i, img) in vids.withIndex()) {
                    if (!isActive) { canceled = true; break }
                    progress = minOf(imgs.size + i, total - 1) to total
                    subProgress = 0f
                    try {
                        val r = withContext(Dispatchers.IO + NonCancellable) {
                            // кодек опрашивает отмену сам, поэтому и NonCancellable: файл убирается за собой
                            VideoTranscoder.process(app, img, vopt, { subProgress = it }, { !job.isActive })
                        }
                        if (r.skipped) {
                            skipped.incrementAndGet()
                        } else {
                            saved.addAndGet(r.before - r.after)
                            ok.incrementAndGet()
                            processed.add(img.uri)
                        }
                    } catch (e: TranscodeCanceled) {
                        canceled = true
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        onError(e)
                    }
                }
            } catch (e: CancellationException) {
                canceled = true
            }

            // Итог показываем и после отмены, поэтому в NonCancellable
            withContext(NonCancellable) {
                progress = null
                subProgress = 0f
                selected = emptySet()
                message = buildString {
                    append(if (canceled) "Отменено. Готово: ${ok.get()}" else "Готово: ${ok.get()}")
                    if (skipped.get() > 0) append(", пропущено: ${skipped.get()}")
                    if (fail.get() > 0) append(", ошибок: ${fail.get()} (${firstError.get() ?: "?"})")
                    if (note != null) append(", $note")
                    append(". Освобождено ${formatSize(saved.get())}")
                }
                load()
                if (opt.trashOriginals) enqueue(Op.TRASH, processed.toList())
                // MediaStore обновляет размер и дату асинхронно — перечитываем ещё раз, чтобы не показывать старые данные
                delay(1500)
                load()
            }
        }
    }

    // ---------- MediaStore ----------

    private fun query(trashed: Boolean): List<GalleryImage> {
        val coll = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val imageBase = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val videoBase = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DATE_EXPIRES,
            MediaStore.MediaColumns.DURATION,
        )
        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?,?)"
            )
            putStringArray(
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                arrayOf(
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
                    MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
                )
            )
            putInt(
                MediaStore.QUERY_ARG_MATCH_TRASHED,
                if (trashed) MediaStore.MATCH_ONLY else MediaStore.MATCH_EXCLUDE
            )
        }
        val out = mutableListOf<GalleryImage>()
        cr.query(coll, proj, args, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val iMime = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val iTaken = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
            val iMod = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val iPath = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val iExp = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_EXPIRES)
            val iDur = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DURATION)
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                val mime = c.getString(iMime) ?: "image/jpeg"
                val base = if (mime.startsWith("video/")) videoBase else imageBase
                out += GalleryImage(
                    id = id,
                    uri = ContentUris.withAppendedId(base, id),
                    name = c.getString(iName) ?: "file",
                    mime = mime,
                    size = c.getLong(iSize),
                    dateTaken = c.getLong(iTaken),
                    dateModified = c.getLong(iMod),
                    relativePath = c.getString(iPath) ?: "",
                    expires = c.getLong(iExp),
                    duration = c.getLong(iDur),
                )
            }
        }
        return out
    }
}
