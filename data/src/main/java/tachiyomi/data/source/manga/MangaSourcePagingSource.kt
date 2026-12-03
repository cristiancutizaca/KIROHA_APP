package tachiyomi.data.source.manga

import androidx.paging.PagingState
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.source.manga.repository.SourcePagingSourceType

class SourceSearchPagingSource(
    source: CatalogueSource,
    val query: String,
    val filters: FilterList,
) :
    SourcePagingSource(
        source,
    ) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        return source.getSearchManga(currentPage, query, filters)
    }
}

class SourcePopularPagingSource(source: CatalogueSource) : SourcePagingSource(source) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        return source.getPopularManga(currentPage)
    }
}

class SourceLatestPagingSource(source: CatalogueSource) : SourcePagingSource(source) {
    override suspend fun requestNextPage(currentPage: Int): MangasPage {
        return source.getLatestUpdates(currentPage)
    }
}

/**
 * Mihon-compatible, forward-only source paging.
 *
 * Pages and ordering come directly from the installed extension. Preserve the
 * order of unique titles and continue through intermediate pages without new
 * items while the extension reports more results.
 */
abstract class SourcePagingSource(
    protected val source: CatalogueSource,
) : SourcePagingSourceType() {

    private val seenManga = hashSetOf<String>()

    abstract suspend fun requestNextPage(currentPage: Int): MangasPage

    override suspend fun load(params: LoadParams<Long>): LoadResult<Long, SManga> {
        var page = params.key ?: 1L
        var pagesWithoutProgress = 0

        try {
            while (true) {
                val response = withIOContext { requestNextPage(page.toInt()) }
                // Preserve source order and its continuation flag. Some extensions
                // return empty or overlapping intermediate pages before new titles.
                val manga = response.mangas.filter { seenManga.add(it.url) }

                if (manga.isNotEmpty() || !response.hasNextPage) {
                    if (seenManga.isEmpty() && !response.hasNextPage) {
                        throw MangaSourceNoResultsException()
                    }
                    return LoadResult.Page(
                        data = manga,
                        prevKey = null,
                        nextKey = if (response.hasNextPage) page + 1 else null,
                    )
                }

                // Avoid a stalled Paging append when an extension reports more
                // pages but returns no new items. A broken source must not loop
                // indefinitely or silently mark a partial search as complete.
                pagesWithoutProgress++
                if (pagesWithoutProgress >= MAX_PAGES_WITHOUT_PROGRESS) {
                    return LoadResult.Error(
                        IllegalStateException(
                            "Manga source ${source.id} returned $pagesWithoutProgress pages without new items",
                        ),
                    )
                }
                page++
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return LoadResult.Error(e)
        }
    }

    private companion object {
        const val MAX_PAGES_WITHOUT_PROGRESS = 12
    }

    override fun getRefreshKey(state: PagingState<Long, SManga>): Long? {
        // Rebuild from page 1. As this source is forward-only, using the next
        // page as the refresh anchor silently drops earlier titles.
        return null
    }
}

class MangaSourceNoResultsException : Exception()
