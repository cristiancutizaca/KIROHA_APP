package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR

/**
 * This class is used to manage chapter downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new chapters or query
 * downloaded chapters.
 */
@Inject
@SingleIn(AppScope::class)
class MangaDownloadManager(
    private val context: Context,
    private val provider: MangaDownloadProvider,
    private val cache: MangaDownloadCache,
    private val getCategories: GetMangaCategories,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val sourceManager: MangaSourceManager,
    private val downloadPreferences: DownloadPreferences,
    private val downloader: MangaDownloader,
    private val pendingDeleter: MangaDownloadPendingDeleter,
) {

    private val scope = CoroutineScope(Dispatchers.IO)
    private val enqueueLock = Any()
    private val _pendingDownloadIds = MutableStateFlow<Set<Long>>(emptySet())
    val pendingDownloadIds = _pendingDownloadIds.asStateFlow()

    val isRunning: Boolean
        get() = downloader.isRunning
    val queueState
        get() = downloader.queueState

    suspend fun awaitQueueRestoration() = downloader.awaitRestoration()
    fun hasAutoResumeWork() = downloader.hasAutoResumeWork()

    fun downloaderStart() = downloader.start()
    fun downloaderStop(reason: String? = null) = downloader.stop(reason)

    val isDownloaderRunning
        get() = MangaDownloadJob.isRunningFlow(context)

    @Volatile
    private var activeWorkerId: java.util.UUID? = null

    /** Ensure cancellation of a previous worker never stops a replacement worker. */
    @Synchronized
    fun registerDownloadWorker(workId: java.util.UUID) {
        activeWorkerId = workId
    }

    @Synchronized
    fun stopDownloaderIfOwnedBy(workId: java.util.UUID) {
        if (activeWorkerId == workId && downloader.isRunning) {
            downloader.stop()
        }
    }

    fun resumePendingDownloads() {
        if (!downloader.isRunning && hasAutoResumeWork()) {
            MangaDownloadJob.start(context)
        }
    }

    fun startDownloads() {
        if (downloader.isRunning) return

        // Replace a worker that is still transitioning to CANCELLED after Pause.
        // KEEP would drop this request, leaving the Start button apparently dead.
        MangaDownloadJob.start(context, replaceExisting = true)
    }

    fun pauseDownloads() {
        // Explicit pause must preserve the queue and the paused preference.
        // stop() marks in-flight entries as ERROR and (for manga) clears isPaused.
        downloader.pause()
        MangaDownloadJob.stop(context)
    }

    fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    fun getQueuedDownloadOrNull(chapterId: Long): MangaDownload? {
        return queueState.value.find { it.chapter.id == chapterId }
    }

    fun startDownloadNow(chapterId: Long) {
        // DB lookups are suspending. Blocking the UI until they complete can
        // freeze the chapter screen, especially on slower storage.
        scope.launchIO {
            // Long-press can race the saved queue's startup restoration, too.
            downloader.awaitRestoration()
            val toAdd = getQueuedDownloadOrNull(chapterId)
                ?: downloadFromChapterId(chapterId)
                ?: return@launchIO
            // Queue mutations remain on the main thread, as required by the
            // downloader. Re-read the queue to avoid using a stale snapshot.
            withContext(Dispatchers.Main.immediate) {
                val reordered = queueState.value.filterNot { it.chapter.id == chapterId }
                    .toMutableList()
                reordered.add(0, toAdd)
                reorderQueue(reordered)
                startDownloads()
            }
        }
    }

    private suspend fun downloadFromChapterId(chapterId: Long): MangaDownload? {
        val chapter = getChapter.await(chapterId) ?: return null
        val manga = getManga.await(chapter.mangaId) ?: return null
        val source = sourceManager.get(manga.source) as? HttpSource ?: return null

        return MangaDownload(source, manga, chapter)
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<MangaDownload>) {
        downloader.updateQueue(downloads)
    }

    suspend fun downloadChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean = true) {
        if (chapters.isEmpty()) return
        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        // Reserve before any storage work or restoration. Concurrent taps share
        // the same reservation and the UI can acknowledge the first tap immediately.
        val reserved = synchronized(enqueueLock) {
            val queuedIds = queueState.value.mapTo(hashSetOf()) { it.chapter.id }
            val candidates = chapters.distinctBy { it.id }.filterNot {
                it.id in queuedIds || it.id in _pendingDownloadIds.value
            }
            if (candidates.isNotEmpty()) {
                _pendingDownloadIds.value = _pendingDownloadIds.value + candidates.map { it.id }
            }
            candidates
        }
        if (reserved.isEmpty()) return
        try {
            withContext(Dispatchers.IO) {
                downloader.awaitRestoration()
                val queuedIds = queueState.value.mapTo(hashSetOf()) { it.chapter.id }
                val candidates = reserved.filterNot { it.id in queuedIds }
                val missing = cache.findMissingChapters(manga, candidates, source)
                downloader.queueChapters(manga, missing, autoStart)
            }
        } finally {
            synchronized(enqueueLock) {
                _pendingDownloadIds.value = _pendingDownloadIds.value - reserved.map { it.id }.toSet()
            }
        }
    }

    fun addDownloadsToStartOfQueue(downloads: List<MangaDownload>) {
        if (downloads.isEmpty()) return
        queueState.value.toMutableList().apply {
            addAll(0, downloads)
            reorderQueue(this)
        }
        if (!MangaDownloadJob.isRunning(context)) startDownloads()
    }

    suspend fun resolveChapterFile(manga: Manga, chapter: Chapter, source: MangaSource): UniFile? {
        return withContext(Dispatchers.IO) { cache.resolveChapterFile(manga, chapter, source) }
    }

    fun buildPageList(chapterDir: UniFile): List<Page> {
        val files = chapterDir.listFiles().orEmpty()
            .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }

        if (files.isEmpty()) {
            throw Exception(context.stringResource(MR.strings.page_list_empty_error))
        }

        return files.sortedBy { it.name }
            .mapIndexed { i, file ->
                Page(i, uri = file.uri).apply { status = Page.State.READY }
            }
    }

    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
        mangaUrl: String? = null,
        allowUiPreview: Boolean = false,
    ): Boolean {
        return cache.isChapterDownloaded(
            chapterName = chapterName,
            chapterScanlator = chapterScanlator,
            chapterUrl = chapterUrl,
            mangaTitle = mangaTitle,
            sourceId = sourceId,
            skipCache = skipCache,
            mangaUrl = mangaUrl,
            allowUiPreview = allowUiPreview,
        )
    }

    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    fun getDownloadCount(manga: Manga): Int {
        return cache.getDownloadCount(manga)
    }

    fun getDownloadSize(): Long {
        return cache.getTotalDownloadSize()
    }

    fun getDownloadSize(manga: Manga): Long {
        return cache.getDownloadSize(manga)
    }

    fun cancelQueuedDownloads(downloads: List<MangaDownload>) {
        removeFromDownloadQueue(downloads.map { it.chapter })
    }

    fun deleteChapters(chapters: List<Chapter>, manga: Manga, source: MangaSource) {
        scope.launchIO {
            val filteredChapters = getChaptersToDelete(chapters, manga)
            if (filteredChapters.isEmpty()) {
                return@launchIO
            }

            removeFromDownloadQueue(filteredChapters)

            val (mangaDir, chapterDirs) = provider.findChapterDirs(filteredChapters, manga, source)
            chapterDirs.forEach { it.delete() }
            cache.removeChapters(filteredChapters, manga)

            if (mangaDir?.listFiles()?.isEmpty() == true) {
                deleteManga(manga, source, removeQueued = false)
            }
        }
    }

    fun deleteManga(manga: Manga, source: MangaSource, removeQueued: Boolean = true) {
        scope.launchIO {
            if (removeQueued) {
                downloader.removeFromQueue(manga)
            }
            provider.findMangaDir(manga.title, source, manga.url)?.delete()
            cache.removeManga(manga)

            val sourceDir = provider.findSourceDir(source)
            if (sourceDir?.listFiles()?.isEmpty() == true) {
                sourceDir.delete()
                cache.removeSource(source)
            }
        }
    }

    private fun removeFromDownloadQueue(chapters: List<Chapter>) {
        val wasRunning = downloader.isRunning
        if (wasRunning) {
            downloader.pause()
        }

        downloader.removeFromQueue(chapters)

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                downloader.stop()
            } else if (queueState.value.isNotEmpty()) {
                downloader.start()
            }
        }
    }

    suspend fun enqueueChaptersToDelete(chapters: List<Chapter>, manga: Manga) {
        pendingDeleter.addChapters(getChaptersToDelete(chapters, manga), manga)
    }

    fun deletePendingChapters() {
        val pendingChapters = pendingDeleter.getPendingChapters()
        for ((manga, chapters) in pendingChapters) {
            val source = sourceManager.get(manga.source) ?: continue
            deleteChapters(chapters, manga, source)
        }
    }

    fun renameSource(oldSource: MangaSource, newSource: MangaSource) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + MangaDownloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
                return
            }
        }

        if (!oldFolder.renameTo(newName)) {
            logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
        }
    }

    suspend fun renameManga(manga: Manga, newTitle: String) {
        val source = sourceManager.getOrStub(manga.source)
        val oldFolder = provider.findMangaDir(manga.title, source, manga.url) ?: return
        val newName = provider.getMangaDirName(newTitle, manga.url, manga.source)

        if (oldFolder.name == newName) return

        downloader.removeFromQueue(manga)

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + MangaDownloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename manga download folder: ${oldFolder.name}" }
                return
            }
        }

        if (oldFolder.renameTo(newName)) {
            cache.renameManga(manga, oldFolder, newTitle)
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename manga download folder: ${oldFolder.name}" }
        }
    }

    suspend fun renameChapter(source: MangaSource, manga: Manga, oldChapter: Chapter, newChapter: Chapter) {
        val oldNames = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator, oldChapter.url)
        val mangaDir = try {
            provider.getMangaDir(manga.title, source, manga.url)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Manga download folder doesn't exist. Skipping renaming after source sync" }
            return
        }

        val oldDownload = oldNames.asSequence()
            .mapNotNull { mangaDir.findFile(it) }
            .firstOrNull()
            ?: return

        var newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator, newChapter.url)
        if (oldDownload.isFile && oldDownload.extension == "cbz") {
            newName += ".cbz"
        }

        if (oldDownload.name == newName) return

        if (oldDownload.renameTo(newName)) {
            cache.removeChapter(oldChapter, manga)
            cache.addChapter(newName, mangaDir, manga)
        } else {
            logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldNames.joinToString()}" }
        }
    }

    private suspend fun getChaptersToDelete(chapters: List<Chapter>, manga: Manga): List<Chapter> {
        val categoriesToExclude = downloadPreferences.removeExcludeCategories.get().map(String::toLong)

        val categoriesForManga = getCategories.await(manga.id)
            .map { it.id }
            .ifEmpty { listOf(0) }
        val filteredCategoryManga = if (categoriesForManga.intersect(categoriesToExclude).isNotEmpty()) {
            chapters.filterNot { it.read }
        } else {
            chapters
        }

        return if (!downloadPreferences.removeBookmarkedChapters.get()) {
            filteredCategoryManga.filterNot { it.bookmark }
        } else {
            filteredCategoryManga
        }
    }

    fun statusFlow(mangaId: Long? = null): Flow<MangaDownload> = queueState
        .map { downloads -> if (mangaId == null) downloads else downloads.filter { it.manga.id == mangaId } }
        .distinctUntilChanged()
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download ->
                    download.status == MangaDownload.State.DOWNLOADING && (mangaId == null || download.manga.id == mangaId)
                }.asFlow(),
            )
        }

    // One sampler per observing screen, not one perpetual polling job per queued chapter.
    // Status changes are delivered separately by statusFlow.
    fun progressFlow(mangaId: Long? = null): Flow<MangaDownload> = flow {
        val previous = mutableMapOf<Long, Triple<Int, Int, Int>>()
        while (true) {
            val active = queueState.value.filter {
                it.status == MangaDownload.State.DOWNLOADING && (mangaId == null || it.manga.id == mangaId)
            }
            previous.keys.retainAll(active.mapTo(hashSetOf()) { it.chapter.id })
            for (download in active) {
                val snapshot = Triple(download.totalProgress, download.downloadedImages, download.pages?.size ?: 0)
                if (previous.put(download.chapter.id, snapshot) != snapshot) emit(download)
            }
            delay(if (active.isEmpty()) 1000L else 500L)
        }
    }.flowOn(Dispatchers.Default)
}
