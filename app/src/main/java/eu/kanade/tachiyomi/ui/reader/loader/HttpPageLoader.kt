package eu.kanade.tachiyomi.ui.reader.loader

import aniyomi.util.DataSaver
import aniyomi.util.DataSaver.Companion.getImage
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.database.models.manga.toDomainChapter
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.io.IOException
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Loader used to load chapters from an online source.
 */
@OptIn(DelicateCoroutinesApi::class)
internal class HttpPageLoader(
    private val chapter: ReaderChapter,
    private val source: HttpSource,
    scope: CoroutineScope,
    private val chapterCache: ChapterCache,
    private val readerPreferences: ReaderPreferences,
    private val sourcePreferences: SourcePreferences,
) : PageLoader() {

    /**
     * A queue used to manage requests one by one while allowing priorities.
     */
    private val queue = PriorityBlockingQueue<PriorityPage>()
    private val queueLock = Any()
    private val queuedByIndex = HashMap<Int, PriorityPage>()
    private val active = AtomicBoolean(true)

    private val preloadSize = readerPreferences.preloadSize.get().coerceIn(0, 12)

    // SY -->
    private val dataSaver = DataSaver(source, sourcePreferences)
    // SY <--

    private val loaderJob = scope.launchIO {
        while (active.get()) {
            val request = runInterruptible { queue.take() }
            val current = synchronized(queueLock) {
                if (queuedByIndex[request.page.index] !== request) {
                    false
                } else {
                    queuedByIndex.remove(request.page.index)
                    true
                }
            }
            if (current && active.get() && request.page.status == Page.State.QUEUE) {
                internalLoadPage(request.page, force = request.priority == PriorityPage.RETRY)
            }
        }
    }

    // Repeated Compose subscriptions/preloads must not enqueue the same image over and over.
    // A visible page or manual retry can promote a queued prefetch.
    private fun enqueue(page: ReaderPage, priority: Int): PriorityPage? = synchronized(queueLock) {
        if (!active.get()) return@synchronized null
        val existing = queuedByIndex[page.index]
        if (existing != null && existing.priority >= priority) return@synchronized null
        if (existing != null) queue.remove(existing)
        val request = PriorityPage(page, priority)
        queuedByIndex[page.index] = request
        queue.offer(request)
        request
    }

    private fun removeRequest(request: PriorityPage): Unit = synchronized(queueLock) {
        if (queuedByIndex[request.page.index] === request) {
            queuedByIndex.remove(request.page.index)
            queue.remove(request)
        }
    }

    override var isLocal: Boolean = false

    /**
     * Refresh online page lists to avoid reusing incomplete lists or expired image URLs.
     * Keep the cached list as a fallback when the source is unreachable.
     */
    override suspend fun getPages(): List<ReaderPage> {
        val pages = try {
            source.getPageList(chapter.chapter).ifEmpty {
                throw IOException("The source returned an empty page list")
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.WARN, e) { "Could not refresh online page list" }
            try {
                chapterCache.getPageListFromCache(chapter.chapter.toDomainChapter()!!).ifEmpty { throw e }
            } catch (cacheError: Exception) {
                if (cacheError is CancellationException) throw cacheError
                throw e
            }
        }
        return pages.mapIndexed { index, page ->
            // Don't trust sources and use our own indexing
            ReaderPage(index, page.url, page.imageUrl)
        }
    }

    /**
     * Loads a page through the queue. Handles re-enqueueing pages if they were evicted from the cache.
     */
    override suspend fun loadPage(page: ReaderPage) = withIOContext {
        if (!active.get()) return@withIOContext
        val imageUrl = page.imageUrl

        // Check if the image has been deleted
        if (page.status == Page.State.READY &&
            imageUrl != null &&
            !chapterCache.isImageInCache(
                imageUrl,
            )
        ) {
            page.status = Page.State.QUEUE
        }

        // Automatically retry failed pages when subscribed to this page
        if (page.status == Page.State.ERROR) {
            page.status = Page.State.QUEUE
        }

        val queuedPages = mutableListOf<PriorityPage>()
        if (page.status == Page.State.QUEUE) {
            enqueue(page, PriorityPage.DEFAULT)?.let(queuedPages::add)
        }
        queuedPages += preloadNextPages(page, preloadSize)

        suspendCancellableCoroutine<Nothing> { continuation ->
            continuation.invokeOnCancellation {
                queuedPages.forEach {
                    // A visible-page request can be shared by another subscriber.
                    // Only discard speculative prefetch on cancellation.
                    if (it.priority == PriorityPage.ADJACENT && it.page.status == Page.State.QUEUE) {
                        removeRequest(it)
                    }
                }
            }
        }
    }

    /**
     * Retries a page. This method is only called from user interaction on the viewer.
     */
    override fun retryPage(page: ReaderPage) {
        if (page.status == Page.State.ERROR) {
            page.status = Page.State.QUEUE
        }
        enqueue(page, PriorityPage.RETRY)
    }

    @OptIn(DelicateCoroutinesApi::class)
    override fun recycle() {
        super.recycle()
        active.set(false)
        loaderJob.cancel()
        synchronized(queueLock) {
            queue.clear()
            queuedByIndex.clear()
        }

        // Cache current page list progress for online chapters to allow a faster reopen
        chapter.pages?.let { pages ->
            GlobalScope.launchIO {
                try {
                    // Convert to pages without reader information
                    val pagesToSave = pages.map { Page(it.index, it.url, it.imageUrl) }
                    chapterCache.putPageListToCache(chapter.chapter.toDomainChapter()!!, pagesToSave)
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        throw e
                    }
                }
            }
        }
    }

    /**
     * Preloads the given [amount] of pages after the [currentPage] with a lower priority.
     *
     * @return a list of [PriorityPage] that were added to the [queue]
     */
    private fun preloadNextPages(currentPage: ReaderPage, amount: Int): List<PriorityPage> {
        val pageIndex = currentPage.index
        val pages = currentPage.chapter.pages ?: return emptyList()
        if (pageIndex == pages.lastIndex) return emptyList()

        return pages
            .subList(pageIndex + 1, min(pageIndex + 1 + amount, pages.size))
            .mapNotNull {
                if (it.status == Page.State.QUEUE) {
                    enqueue(it, PriorityPage.ADJACENT)
                } else {
                    null
                }
            }
    }

    /**
     * Loads the page, retrieving the image URL and downloading the image if necessary.
     * Downloaded images are stored in the chapter cache.
     *
     * @param page the page whose source image has to be downloaded.
     */
    private suspend fun internalLoadPage(page: ReaderPage, force: Boolean) {
        try {
            if (page.imageUrl.isNullOrEmpty()) {
                page.status = Page.State.LOAD_PAGE
                page.imageUrl = source.getImageUrl(page)
            }
            try {
                loadImage(page, force)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!force) throw e

                // A manual retry can recover signed URLs that expired while reading.
                val freshPages = source.getPageList(chapter.chapter)
                val oldPages = chapter.pages.orEmpty()
                val freshPage = freshPages.getOrNull(page.index)
                    ?.takeIf { freshPages.size == oldPages.size && it.url == page.url }
                    ?: throw e
                page.imageUrl = freshPage.imageUrl
                if (page.imageUrl.isNullOrEmpty()) {
                    page.status = Page.State.LOAD_PAGE
                    page.imageUrl = source.getImageUrl(page)
                }
                loadImage(page, force = true)
            }
        } catch (e: Exception) {
            page.status = Page.State.ERROR
            if (e is CancellationException) throw e
            logcat(LogPriority.WARN, e) { "Could not load reader page ${page.number}" }
        }
    }

    private suspend fun loadImage(page: ReaderPage, force: Boolean) {
        val imageUrl = page.imageUrl?.takeIf { it.isNotBlank() }
            ?: throw IOException("The source returned an empty image URL")

        if (force || !chapterCache.isImageInCache(imageUrl)) {
            page.status = Page.State.DOWNLOAD_IMAGE
            if (force || dataSaver === DataSaver.NoOp) {
                chapterCache.putImageToCache(imageUrl, source.getImage(page))
            } else {
                try {
                    chapterCache.putImageToCache(imageUrl, source.getImage(page, dataSaver))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // Some sources require cookies or headers that an image proxy cannot use.
                    chapterCache.putImageToCache(imageUrl, source.getImage(page))
                }
            }
        }

        if (!chapterCache.isImageInCache(imageUrl)) {
            throw IOException("The reader image was not saved")
        }
        page.stream = { chapterCache.getImageFile(imageUrl).inputStream() }
        page.status = Page.State.READY
    }
}

/**
 * Data class used to keep ordering of pages in order to maintain priority.
 */
private class PriorityPage(
    val page: ReaderPage,
    val priority: Int,
) : Comparable<PriorityPage> {
    companion object {
        private val idGenerator = AtomicInteger()

        const val RETRY = 2
        const val DEFAULT = 1
        const val ADJACENT = 0
    }

    private val identifier = idGenerator.incrementAndGet()

    override fun compareTo(other: PriorityPage): Int {
        val p = other.priority.compareTo(priority)
        return if (p != 0) p else identifier.compareTo(other.identifier)
    }
}
