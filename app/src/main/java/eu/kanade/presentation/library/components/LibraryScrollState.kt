package eu.kanade.presentation.library.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow

/**
 * Retains scroll positions across compositions and ViewModel recreation.
 * The shared store retains only four integers per category/search, never a
 * LazyListState, layout, cover, or reference to the old composition.
 */
class LibraryScrollState(private val snapshots: Snapshots = Snapshots()) {
    private data class Key(val group: Int, val category: Long, val query: String)
    private data class Offset(val listIndex: Int, val listOffset: Int, val gridIndex: Int, val gridOffset: Int)

    class Snapshots {
        private val positions = LinkedHashMap<Key, Offset>(16, 0.75f, true)

        internal fun restore(group: Int, category: Long, query: String): Position {
            val saved = synchronized(positions) { positions[Key(group, category, query)] }
            return Position(
                LazyListState(saved?.listIndex ?: 0, saved?.listOffset ?: 0),
                LazyGridState(saved?.gridIndex ?: 0, saved?.gridOffset ?: 0),
            )
        }

        internal fun save(group: Int, category: Long, query: String, position: Position) {
            synchronized(positions) {
                positions[Key(group, category, query)] = Offset(
                    position.list.firstVisibleItemIndex, position.list.firstVisibleItemScrollOffset,
                    position.grid.firstVisibleItemIndex, position.grid.firstVisibleItemScrollOffset,
                )
                if (positions.size > 64) positions.remove(positions.keys.first())
            }
        }
    }

    private val positions = LinkedHashMap<Key, Position>(16, 0.75f, true)

    fun forCategory(group: Int, category: Long, query: String?): Position {
        val key = Key(group, category, query.orEmpty())
        val position = positions.getOrPut(key) { snapshots.restore(group, category, key.query) }
        if (positions.size > 16) positions.remove(positions.keys.first())
        return position
    }

    /** Save after scrolling and on disposal, even if navigation replaces the ViewModel. */
    @Composable
    fun Observe(group: Int, category: Long, query: String?, position: Position) {
        val search = query.orEmpty()
        LaunchedEffect(this, group, category, search, position) {
            snapshotFlow {
                Offset(
                    position.list.firstVisibleItemIndex, position.list.firstVisibleItemScrollOffset,
                    position.grid.firstVisibleItemIndex, position.grid.firstVisibleItemScrollOffset,
                )
            }.collect {
                snapshots.save(group, category, search, position)
            }
        }
        DisposableEffect(this, group, category, search, position) {
            onDispose { snapshots.save(group, category, search, position) }
        }
    }

    class Position(
        val list: LazyListState = LazyListState(),
        val grid: LazyGridState = LazyGridState(),
    )
}
