package tachiyomi.domain.entries.manga.interactor

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.library.manga.LibraryManga


@Inject
class GetLibraryManga(
    private val mangaRepository: MangaRepository,
) {

    suspend fun await(): List<LibraryManga> {
        return mangaRepository.getLibraryManga()
    }

    fun subscribe(): Flow<List<LibraryManga>> {
        return mangaRepository.getLibraryMangaAsFlow()
            .retryWhen { cause, attempt ->
                // Completing this flow after a database exception leaves the
                // library's combine waiting forever for its first emission.
                if (cause is CancellationException || cause !is Exception) return@retryWhen false
                this@GetLibraryManga.logcat(LogPriority.ERROR, cause)
                delay((500L * (1L shl attempt.coerceAtMost(5L).toInt())).coerceAtMost(15_000L))
                true
            }
    }
}
