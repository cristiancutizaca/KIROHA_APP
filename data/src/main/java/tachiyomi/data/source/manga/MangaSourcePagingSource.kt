package tachiyomi.data.source.manga

import android.util.Log
import androidx.paging.PagingState
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import kiroha.core.PageDeduplicator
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
 * Pages and ordering come directly from the installed extension. Do not sort,
 * skip, or reinterpret the extension's result pages in the reader. This makes
 * searches, popular titles, and latest updates behave like Mihon's browse.
 */
abstract class SourcePagingSource(
    protected val source: CatalogueSource,
) : SourcePagingSourceType() {

    private val pageDeduplicator = PageDeduplicator<SManga>(canonicalKey = { it.url })

    abstract suspend fun requestNextPage(currentPage: Int): MangasPage

    override suspend fun load(params: LoadParams<Long>): LoadResult<Long, SManga> {
        var page = params.key ?: 1L
        var emptyPages = 0

        try {
            while (true) {
                val response = withIOContext { requestNextPage(page.toInt()) }
                val filtered = pageDeduplicator.acceptPage(page, response.mangas, response.hasNextPage)
                Log.d(
                    "KirohaPaging",
                    "type=manga source=${source.id} page=$page received=${response.mangas.size} " +
                        "unique=${filtered.items.size} duplicates=${filtered.duplicatesRemoved} next=${response.hasNextPage}",
                )

                if (filtered.items.isNotEmpty() || !response.hasNextPage) {
                    if (params.key == null && filtered.items.isEmpty() && !response.hasNextPage) {
                        return LoadResult.Error(MangaSourceNoResultsException())
                    }
                    return LoadResult.Page(
                        data = filtered.items,
                        prevKey = null,
                        nextKey = if (response.hasNextPage) page + 1 else null,
                    )
                }

                // Empty and duplicate-only intermediate pages are not the end.
                // Keep requesting sequentially, but bound work for broken extensions.
                emptyPages++
                if (emptyPages >= MAX_CONSECUTIVE_EMPTY_SOURCE_PAGES) {
                    return LoadResult.Error(
                        IllegalStateException("Source ${source.id} returned $emptyPages pages without new items"),
                    )
                }
                page++
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("KirohaPaging", "type=manga source=${source.id} page=$page load failed", e)
            return LoadResult.Error(e)
        }
    }

    private companion object {
        const val MAX_CONSECUTIVE_EMPTY_SOURCE_PAGES = 12
    }

    override fun getRefreshKey(state: PagingState<Long, SManga>): Long? {
        // Rebuild from page 1. As this source is forward-only, using the next
        // page as the refresh anchor silently drops earlier titles.
        return null
    }
}

class MangaSourceNoResultsException : Exception()
