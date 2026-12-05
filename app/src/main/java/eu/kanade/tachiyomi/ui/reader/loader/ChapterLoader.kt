package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.database.models.manga.toDomainChapter
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kiroha.core.AndroidKeyValueStore
import kiroha.core.DeviceRegistry
import kiroha.core.DownloadAvailability
import kiroha.core.KirohaIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.kiroha.KirohaDatabaseRepository
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.entries.manga.LocalMangaSource
import tachiyomi.source.local.io.Format

/**
 * Loader used to retrieve the [PageLoader] for a given chapter.
 */
class ChapterLoader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val downloadManager: MangaDownloadManager,
    private val kirohaDatabaseRepository: KirohaDatabaseRepository,
    private val storageManager: StorageManager,
    private val chapterCache: ChapterCache,
    private val manga: Manga,
    private val source: MangaSource,
    private val readerPreferences: ReaderPreferences,
    private val sourcePreferences: SourcePreferences,
) {

    /**
     * Assigns the chapter's page loader and loads the its pages. Returns immediately if the chapter
     * is already loaded.
     */
    suspend fun loadChapter(chapter: ReaderChapter, page: Int? = null) {
        if (chapterIsReady(chapter)) {
            return
        }

        chapter.state = ReaderChapter.State.Loading
        withIOContext {
            logcat { "Loading pages for ${chapter.chapter.name}" }
            try {
                chapter.pageLoader?.recycle()
                chapter.pageLoader = null
                val loader = getPageLoader(chapter)
                chapter.pageLoader = loader

                val pages = loader.getPages()
                    .onEach { it.chapter = chapter }

                if (pages.isEmpty()) {
                    throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                }

                // If the chapter is partially read, set the starting page to the last the user read
                // otherwise use the requested page.
                if (!chapter.chapter.read || readerPreferences.preserveReadingPosition.get() || page != null) {
                    chapter.requestedPage = (page ?: chapter.chapter.last_page_read).coerceIn(0, pages.lastIndex)
                }

                chapter.state = ReaderChapter.State.Loaded(pages)
            } catch (e: Throwable) {
                // A failed page-list request must not leave an idle HTTP worker behind.
                chapter.pageLoader?.recycle()
                chapter.pageLoader = null
                chapter.state = if (e is CancellationException) ReaderChapter.State.Wait else ReaderChapter.State.Error(e)
                throw e
            }
        }
    }

    /**
     * Checks [chapter] to be loaded based on present pages and loader in addition to state.
     */
    private fun chapterIsReady(chapter: ReaderChapter): Boolean {
        return chapter.state is ReaderChapter.State.Loaded && chapter.pageLoader != null
    }

    /**
     * Returns the page loader to use for this [chapter].
     */
    private suspend fun getPageLoader(chapter: ReaderChapter): PageLoader {
        val chapterPath = if (source is LocalMangaSource) {
            null
        } else {
            chapter.chapter.toDomainChapter()?.let { dbChapter ->
                downloadManager.resolveChapterFile(manga, dbChapter, source)
            } ?: indexedChapterPath(chapter)
        }
        return when {
            chapterPath != null -> DownloadPageLoader(downloadManager, chapterPath)

            source is LocalMangaSource -> source.getFormat(chapter.chapter).let { format ->
                when (format) {
                    is Format.Directory -> DirectoryPageLoader(format.file)
                    is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
                    is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
                }
            }

            source is HttpSource -> HttpPageLoader(
                chapter,
                source,
                scope,
                chapterCache,
                readerPreferences,
                sourcePreferences,
            )

            source is StubMangaSource -> error(
                context.stringResource(MR.strings.source_not_installed, source.toString()),
            )

            else -> error(context.stringResource(MR.strings.loader_not_implemented_error))
        }
    }

    private suspend fun indexedChapterPath(chapter: ReaderChapter): UniFile? {
        if (manga.url.isBlank() || chapter.chapter.url.isBlank()) return null
        val itemId = KirohaIdentity.mangaChapter(source.id.toString(), manga.url, chapter.chapter.url)
        val deviceId = DeviceRegistry(AndroidKeyValueStore(context)).load()?.deviceId ?: return null
        val root = storageManager.getDownloadsDirectory() ?: return null
        val storageId = KirohaIdentity.storage(root.uri.toString(), root.uri.scheme == "content")
        val record = kirohaDatabaseRepository.downloadsForItem(itemId).firstOrNull {
            it.deviceId == deviceId && it.storageId == storageId &&
                it.state == DownloadAvailability.AVAILABLE_LOCAL && !it.localPath.isNullOrBlank()
        } ?: return null
        return record.localPath!!.split('/').fold(root) { current, part ->
            current.findFile(part) ?: return null
        }
    }
}
