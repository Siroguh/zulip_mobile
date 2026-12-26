package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Index zero is always the newest end, even in a bottom-aligned transcript. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshList(modifier: Modifier, state: LazyListState, loading: Boolean, refresh: () -> Unit,
                         older: (() -> Unit)? = null, newer: (() -> Unit)? = null, autoPage: Boolean = true,
                         reverseLayout: Boolean = false, contentPadding: PaddingValues = PaddingValues(0.dp),
                         verticalArrangement: Arrangement.Vertical = Arrangement.Top, fill: Boolean = false,
                         content: LazyListScope.() -> Unit) {
    val before by rememberUpdatedState(older)
    val after by rememberUpdatedState(newer)
    val ready by rememberUpdatedState(autoPage && !loading)
    val threshold = with(LocalDensity.current) { 48.dp.toPx() }
    // A whole page of Recent can collapse to one conversation. There is then
    // no scroll offset to observe, but an upward swipe should still load more.
    val shortPage = remember(state, reverseLayout, threshold) {
        object : NestedScrollConnection {
            var distance = 0f
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && !state.canScrollForward && !state.canScrollBackward && ready) {
                    val previous = distance
                    distance = (distance - available.y).coerceAtLeast(0f)
                    if (previous < threshold && distance >= threshold) {
                        if (reverseLayout) after?.invoke() else before?.invoke()
                    }
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                distance = 0f
                return Velocity.Zero
            }
        }
    }
    if (older != null || newer != null) LaunchedEffect(state) {
        // Loading or a data change alone must never trigger another page. In
        // particular a filter can turn several pages into a single visible row.
        snapshotFlow {
            val layout = state.layoutInfo
            val items = layout.visibleItemsInfo
            when {
                !state.isScrollInProgress || items.isEmpty() -> 0
                state.lastScrolledForward && items.last().index >= layout.totalItemsCount - 4 -> 1
                state.lastScrolledBackward && items.first().index <= 3 -> -1
                else -> 0
            }
        }.collect { direction ->
            if (ready) when (direction) {
                1 -> before?.invoke()
                -1 -> after?.invoke()
            }
        }
    }
    var pulled by remember { mutableStateOf(false) }
    if (pulled) LaunchedEffect(loading) {
        // Fast local responses may finish within the gesture's last frame.
        if (!loading) { delay(300); pulled = false }
    }
    val swipe = if (older != null || newer != null) modifier.nestedScroll(shortPage) else modifier
    PullToRefreshBox(isRefreshing = pulled, modifier = swipe, onRefresh = {
        if (!loading && !pulled) {
            pulled = true
            // Pulling past the top of a partial transcript continues its history.
            val atTop = if (reverseLayout) older else newer
            (atTop ?: refresh)()
        }
    }) {
        LazyColumn(if (fill) Modifier.fillMaxSize() else Modifier.fillMaxWidth().heightIn(min = 48.dp), state = state, reverseLayout = reverseLayout,
            contentPadding = contentPadding, verticalArrangement = verticalArrangement, content = content)
    }
}
