package eu.kanade.tachiyomi.ui.browse

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import cafe.adriel.voyager.core.model.ScreenModel

/**
 * Own a source's ViewModel for the lifetime of its Voyager back-stack entry,
 * rather than the lifetime of an individual composition or the entire Activity.
 */
internal class BrowseSourceViewModelStore : ScreenModel, ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    private var generation: Long? = null
    private var position = ScrollState()

    fun scrollState(searchGeneration: Long): ScrollState {
        if (generation != searchGeneration) {
            generation = searchGeneration
            position = ScrollState()
        }
        return position
    }

    override fun onDispose() {
        viewModelStore.clear()
    }

    class ScrollState(
        val grid: LazyGridState = LazyGridState(),
        val list: LazyListState = LazyListState(),
    )
}
