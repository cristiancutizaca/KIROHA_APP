package eu.kanade.presentation.library.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState

/**
 * Retains library positions outside the composition. Reading a chapter can
 * recreate the library UI and update its items, but must not reset its position.
 * Separate categories, group modes, searches and list/grid layouts.
 */
class LibraryScrollState {
    private data class Key(val group: Int, val category: Long, val query: String)

    private val positions = LinkedHashMap<Key, Position>(16, 0.75f, true)

    fun forCategory(group: Int, category: Long, query: String?): Position {
        val key = Key(group, category, query.orEmpty())
        val position = positions.getOrPut(key) { Position() }
        // Bound memory even when a user types many different searches.
        if (positions.size > 64) {
            positions.remove(positions.keys.first())
        }
        return position
    }

    class Position(
        val list: LazyListState = LazyListState(),
        val grid: LazyGridState = LazyGridState(),
    )
}
