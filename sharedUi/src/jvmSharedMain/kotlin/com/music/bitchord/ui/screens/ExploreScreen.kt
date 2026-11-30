package com.music.bitchord.ui.screens

import com.music.bitchord.sharedui.resources.*
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.data.ExploreArtwork
import com.music.bitchord.data.ExploreCategoryFilter
import com.music.bitchord.data.ExploreCategoryNames
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.UiState
import com.music.bitchord.ui.components.BROWSE_LOADING_TIMEOUT_MS
import com.music.bitchord.ui.components.LARGE_CARD_CORNER
import com.music.bitchord.ui.components.LoadingTimeoutState
import com.music.bitchord.ui.components.MessageState
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.rememberLoadingTimedOut
import com.music.bitchord.ui.components.PullToRefresh
import com.music.bitchord.ui.components.ShimmerBox
import com.music.bitchord.ui.components.feedSkeleton
import com.music.bitchord.ui.player.appLanguageTag

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExploreScreen(
    state: UiState<List<MoodGenreSection>>,
    listState: LazyListState,
    onCategoryClick: (MoodGenre) -> Unit,
    onRetry: () -> Unit,
    /**
     * Offers to hide a long-pressed tile. Null keeps the desktop build's grid
     * exactly as it was: no hide affordance, no dialog.
     */
    onHideCategory: ((MoodGenre) -> Unit)? = null,
    /**
     * Asks for one tile's cover once that tile is on screen. The screen passes
     * the grid's own rows, so a tile below the fold costs nothing until the
     * listener scrolls to it.
     */
    onArtworkNeeded: ((MoodGenre) -> Unit)? = null,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    pullState: PullToRefreshState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    /** The big "Explore" heading; the desktop's pages carry none. */
    showTitle: Boolean = true,
) {
    var pendingHide by remember { mutableStateOf<MoodGenre?>(null) }
    var loadAttempt by remember { mutableIntStateOf(0) }
    val loadingTimedOut = rememberLoadingTimedOut(
        loading = state is UiState.Loading,
        tag = "explore",
        timeoutMs = BROWSE_LOADING_TIMEOUT_MS,
        requestKey = loadAttempt,
    )
    val retry = {
        loadAttempt += 1
        onRetry()
    }
    PullToRefresh(
        refreshing = refreshing,
        onRefresh = onRefresh,
        state = pullState,
        modifier = modifier,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columns = moodColumns(maxWidth)
            LazyColumn(
                state = listState,
                contentPadding = contentPadding,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (showTitle) {
                    item {
                        Text(
                            text = stringResource(Res.string.explore),
                            style = MaterialTheme.typography.displayLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            // 14dp under the title, the same gap Library leaves
                            // above its first card (8dp title + 6dp Replay row).
                            modifier = Modifier.padding(
                                start = PAGE_GUTTER,
                                end = PAGE_GUTTER,
                                top = 8.dp,
                                bottom = 14.dp,
                            ),
                        )
                    }
                }
                when (state) {
                    UiState.Loading -> if (loadingTimedOut) {
                        item { LoadingTimeoutState(onRetry = retry) }
                    } else {
                        item { ExploreSkeletonRows(columns) }
                    }
                    is UiState.Error -> item {
                        MessageState(state.message, actionLabel = stringResource(Res.string.retry), onAction = retry)
                    }
                    is UiState.Success -> {
                        // Moods and genres read as one grid; the server's
                        // grouping only decides the order. (This is a
                        // LazyListScope, not a composable, so it cannot
                        // remember; the pass is cheap next to the rows.)
                        val rows = state.data.flatMap(MoodGenreSection::items)
                            .distinctBy { it.browseId to it.params }
                            .chunked(columns)
                        items(rows, key = { row -> row.first().let { "${it.browseId}|${it.params}" } }) { row ->
                            MoodGenreRow(
                                row = row,
                                columns = columns,
                                onCategoryClick = onCategoryClick,
                                onCategoryLongClick = onHideCategory?.let {
                                    { item ->
                                        if (!ExploreCategoryFilter.isProtected(item)) pendingHide = item
                                    }
                                },
                                onArtworkNeeded = onArtworkNeeded,
                            )
                        }
                    }
                }
            }
        }
    }

    pendingHide?.let { item ->
        val displayTitle = ExploreCategoryNames.displayTitle(item.title, appLanguageTag())
        AlertDialog(
            onDismissRequest = { pendingHide = null },
            title = { Text(stringResource(Res.string.hide_explore_category)) },
            text = {
                Text(
                    stringResource(
                        Res.string.hide_explore_category_message,
                        displayTitle,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingHide = null
                        onHideCategory?.invoke(item)
                    },
                ) {
                    Text(stringResource(Res.string.hide_explore_category))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingHide = null }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }
}

@Composable
internal fun MoodGenreRow(
    row: List<MoodGenre>,
    columns: Int,
    onCategoryClick: (MoodGenre) -> Unit,
    onCategoryLongClick: ((MoodGenre) -> Unit)?,
    onArtworkNeeded: ((MoodGenre) -> Unit)? = null,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(MOOD_SPACING),
        modifier = Modifier
            .padding(horizontal = PAGE_GUTTER)
            .padding(bottom = MOOD_SPACING),
    ) {
        row.forEach { item ->
            MoodGenreCard(
                item = item,
                onClick = { onCategoryClick(item) },
                onLongClick = onCategoryLongClick?.let { longClick -> { longClick(item) } },
                onArtworkNeeded = onArtworkNeeded,
                modifier = Modifier.weight(1f),
            )
        }
        // Short rows keep their cards the size of a full row's.
        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
    }
}

/**
 * A category tile with the first playlist's cover beside its stripe. The server's
 * own tile art is still skipped: those images have English titles painted into
 * them. A tile without a cover yet stays the solid colour it always was.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MoodGenreCard(
    item: MoodGenre,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    onArtworkNeeded: ((MoodGenre) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    // LazyColumn only composes the rows near the viewport, so this fires when
    // the tile is actually shown — not for the whole grid when Explore opens.
    // The cover is part of the key because a pull-to-refresh replaces the grid
    // with cover-less tiles: those visible ones must ask again.
    LaunchedEffect(item.browseId, item.params, item.thumbnailUrl) {
        if (!ExploreArtwork.hasCover(item)) onArtworkNeeded?.invoke(item)
    }
    MoodGenreSleeve(
        item = item,
        modifier = modifier
            .aspectRatio(MOOD_CARD_ASPECT)
            .clip(MOOD_CARD_SHAPE)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        showArtwork = ExploreArtwork.hasCover(item),
    )
}

/**
 * A solid stripe down the left and the category's cover filling the rest,
 * redrawn as a duotone of the stripe's colour so every card reads as one
 * tinted sleeve rather than a photo pasted onto a swatch. The tint also keeps
 * the Korean label clear of any English title painted into the cover. A caller
 * without a cover yet passes [showArtwork] = false and gets the stripe and the
 * tint's placeholder alone.
 *
 * Only the artwork: the caller sizes, clips and makes it clickable, which is
 * how the TV app wraps the same sleeve in its own focus treatment.
 */
@Composable
fun MoodGenreSleeve(
    item: MoodGenre,
    modifier: Modifier = Modifier,
    titleStyle: TextStyle = MaterialTheme.typography.titleMedium,
    showArtwork: Boolean = true,
) {
    val tone = remember(item.stripeColor, item.title) { moodTone(item) }
    Box(modifier = modifier.background(tone.stripe)) {
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(1f - MOOD_STRIPE_FRACTION)
                .background(tone.placeholder),
        ) {
            if (showArtwork) {
                item.thumbnailUrl?.let { artwork ->
                    AsyncImage(
                        model = artwork,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        colorFilter = tone.duotone,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        // Pale stripes (Energize's cream, Feel good's mint) would swallow
        // white type; a soft shade under the title keeps it legible.
        Box(
            Modifier
                .matchParentSize()
                .background(Brush.verticalGradient(0f to Color.Black.copy(alpha = .24f), .62f to Color.Transparent)),
        )
        Text(
            text = ExploreCategoryNames.displayTitle(item.title, appLanguageTag()),
            style = titleStyle.copy(
                shadow = Shadow(Color.Black.copy(alpha = .35f), offset = Offset(0f, 1f), blurRadius = 6f),
            ),
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

private class MoodTone(val stripe: Color, val placeholder: Color, val duotone: ColorFilter)

private fun moodTone(item: MoodGenre): MoodTone {
    val base = item.stripeColor?.let { Color(it.toInt()) } ?: fallbackMoodColor(item.title)
    // YouTube's palette is already pastel; a touch of black keeps it from
    // glowing against the black page.
    val stripe = lerp(base, Color.Black, .08f)
    val shadow = lerp(base, Color.Black, .68f)
    val highlight = lerp(base, Color.White, .32f)
    return MoodTone(
        stripe = stripe,
        placeholder = lerp(shadow, highlight, .45f),
        duotone = duotone(shadow, highlight),
    )
}

/**
 * Maps each pixel's luminance onto the ramp [shadow] to [highlight]. Offsets
 * are in 0..255, which Compose honours on Skia too (it rescales them).
 */
private fun duotone(shadow: Color, highlight: Color): ColorFilter {
    fun channel(from: Float, to: Float): FloatArray {
        val span = to - from
        return floatArrayOf(span * .299f, span * .587f, span * .114f, 0f, from * 255f)
    }
    return ColorFilter.colorMatrix(
        ColorMatrix(
            channel(shadow.red, highlight.red) +
                channel(shadow.green, highlight.green) +
                channel(shadow.blue, highlight.blue) +
                floatArrayOf(0f, 0f, 0f, 1f, 0f),
        ),
    )
}

/** For a button that came without YouTube's colour: muted, never neon. */
private fun fallbackMoodColor(title: String): Color = when ((title.hashCode() and Int.MAX_VALUE) % 8) {
    0 -> Color(0xFFCC6A55)
    1 -> Color(0xFFC07A92)
    2 -> Color(0xFF9C8AC0)
    3 -> Color(0xFF8090C8)
    4 -> Color(0xFFD0A060)
    5 -> Color(0xFF6A88B0)
    6 -> Color(0xFF7AAED0)
    else -> Color(0xFF86B890)
}

/** Gap between mood cards, in both directions. */
private val MOOD_SPACING = 12.dp

private val MOOD_CARD_SHAPE = RoundedCornerShape(LARGE_CARD_CORNER)

/** Width over height; a two-column phone row lands at about 100dp tall. */
const val MOOD_CARD_ASPECT = 1.72f

/** How much of the card the solid stripe covers before the artwork starts. */
private const val MOOD_STRIPE_FRACTION = .28f

/**
 * The narrowest a mood card is let get before the row drops a column.
 *
 * Pitched so every phone still gets its two (the widest, 448dp, has room for
 * 1.8 of these), while a tablet or a window lays out as many as fit rather
 * than two cards each half a screen wide.
 */
private val MOOD_MIN_CARD_WIDTH = 220.dp

private const val MOOD_MAX_COLUMNS = 6

internal fun moodColumns(available: Dp): Int {
    val row = available - PAGE_GUTTER * 2
    return ((row + MOOD_SPACING) / (MOOD_MIN_CARD_WIDTH + MOOD_SPACING)).toInt().coerceIn(2, MOOD_MAX_COLUMNS)
}

@Composable
private fun ExploreSkeletonRows(columns: Int) {
    Column(Modifier.padding(horizontal = PAGE_GUTTER)) {
        repeat(6) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MOOD_SPACING),
                modifier = Modifier.padding(bottom = MOOD_SPACING),
            ) {
                repeat(columns) {
                    ShimmerBox(Modifier.weight(1f).aspectRatio(MOOD_CARD_ASPECT), MOOD_CARD_SHAPE)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoodGenrePlaylistsScreen(
    title: String,
    state: UiState<List<HomeShelf>>,
    listState: LazyListState,
    onItemClick: (ShelfItem) -> Unit,
    onRetry: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    /** Drawn under the title, above the shelves — the charts' country picker. */
    header: @Composable () -> Unit = {},
) {
    var loadAttempt by remember { mutableIntStateOf(0) }
    val loadingTimedOut = rememberLoadingTimedOut(
        loading = state is UiState.Loading,
        tag = "mood-genre",
        timeoutMs = BROWSE_LOADING_TIMEOUT_MS,
        requestKey = loadAttempt,
    )
    val retry = {
        loadAttempt += 1
        onRetry()
    }
    LazyColumn(
        state = listState,
        contentPadding = contentPadding,
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Text(
                text = title,
                style = MaterialTheme.typography.displayLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
            )
        }
        item(key = "header") { header() }
        when (state) {
            UiState.Loading -> if (loadingTimedOut) {
                item { LoadingTimeoutState(onRetry = retry) }
            } else {
                feedSkeleton()
            }
            is UiState.Error -> item {
                MessageState(state.message, actionLabel = stringResource(Res.string.retry), onAction = retry)
            }
            // Indexed: two shelves may share a heading (charts do), and a
            // repeated key would take the whole list down.
            is UiState.Success -> itemsIndexed(state.data, key = { index, shelf -> "$index:${shelf.title}" }) { _, shelf ->
                Shelf(shelf = shelf, onItemClick = onItemClick)
            }
        }
    }
}
