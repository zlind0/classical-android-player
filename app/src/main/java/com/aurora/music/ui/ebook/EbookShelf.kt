package com.aurora.music.ui.ebook

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.ebook.EbookBook
import com.aurora.music.ui.components.Ios5RemoteStatusIcon
import com.aurora.music.ui.components.LocalRemoteAvailable
import com.aurora.music.ui.ios5.Ios5Sans

private const val coverScale = .7f
private val titleRail = 28.dp
private val pitch = 188.dp
private val minSlot = 106.dp
private const val shelfType = "ebook-shelf"
private const val shelfHeaderType = "ebook-shelf-header"

// One 480 × 212 bay rendered at 3x from desktop-app/src-tauri/web/player.css.
// Stretch the back separately so the side returns still meet the deck at --side.
internal class ShelfLayout(width: Dp) {
    val side = (width * .026f).coerceIn(18.dp, 42.dp)
    val columns = ((width - side * 2) / minSlot).toInt().coerceAtLeast(1)

    // The top board and the book labels share the bevelled front of the deck.
    private val ImageBitmap.railTop get() = height * 197 / 212

    private fun DrawScope.drawRail(bay: ImageBitmap, y: Int, height: Int) {
        drawImage(
            bay, IntOffset(0, bay.railTop), IntSize(bay.width, bay.height - bay.railTop),
            IntOffset(0, y), IntSize(size.width.toInt(), height),
        )
    }

    private fun DrawScope.drawBay(bay: ImageBitmap, y: Int) {
        val w = size.width.toInt()
        val railHeight = titleRail.roundToPx()
        val bayHeight = pitch.roundToPx() - railHeight
        drawRail(bay, y + bayHeight, railHeight)
        val edge = side.roundToPx().coerceAtMost(w / 2)
        val srcEdge = bay.width * 18 / 480
        fun slice(src: Int, srcWidth: Int, dst: Int, dstWidth: Int) {
            if (dstWidth > 0) drawImage(
                bay, IntOffset(src, 0), IntSize(srcWidth, bay.railTop),
                IntOffset(dst, y), IntSize(dstWidth, bayHeight),
            )
        }
        slice(0, srcEdge, 0, edge)
        slice(srcEdge, bay.width - 2 * srcEdge, edge, w - 2 * edge)
        slice(bay.width - srcEdge, srcEdge, w - edge, edge)
    }

    // Draw each visible bay behind its books, extending only a terminal shelf to
    // the bottom of the viewport. Mixed lists keep their other sections intact.
    fun Modifier.cabinet(bay: ImageBitmap, state: LazyListState? = null) = clipToBounds().drawBehind {
        var y = 0
        if (state != null) {
            val info = state.layoutInfo
            for (item in info.visibleItemsInfo) {
                when (item.contentType) {
                    shelfHeaderType -> drawRail(bay, item.offset, item.size)
                    shelfType -> drawBay(bay, item.offset)
                }
            }
            val last = info.visibleItemsInfo.lastOrNull() ?: return@drawBehind
            if (last.index != info.totalItemsCount - 1 || last.contentType != shelfType) return@drawBehind
            y = last.offset + last.size
        }
        while (y < size.height) {
            drawBay(bay, y)
            y += pitch.roundToPx()
        }
    }
}

@Composable
private fun railTextStyle(fontSize: TextUnit) = TextStyle(
    fontFamily = Ios5Sans,
    color = Color(0xff603112),
    fontWeight = FontWeight.Bold,
    fontSize = fontSize,
    shadow = Shadow(Color(0xe6fff0c9), Offset(0f, with(LocalDensity.current) { 1.dp.toPx() }), 1f),
)

internal val LocalShelfProgress = compositionLocalOf<Map<String, Float>> { emptyMap() }

@Composable
internal fun ShelfColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: LazyListScope.(ShelfLayout) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val shelf = ShelfLayout(maxWidth)
        val bay = ImageBitmap.imageResource(R.drawable.ebook_shelf)
        val store = (LocalContext.current.applicationContext as AuroraApplication).container.ebookStore
        val progress by store.shelfProgress.collectAsStateWithLifecycle(initialValue = emptyMap())
        CompositionLocalProvider(LocalShelfProgress provides progress) {
            LazyColumn(
                modifier = with(shelf) { Modifier.fillMaxSize().cabinet(bay, state) },
                state = state,
                contentPadding = contentPadding,
            ) { content(shelf) }
        }
    }
}

@Composable
internal fun EmptyShelf(message: String) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        with(ShelfLayout(maxWidth)) {
            val bay = ImageBitmap.imageResource(R.drawable.ebook_shelf)
            Box(
                Modifier.fillMaxSize().cabinet(bay).padding(horizontal = side),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(message, Modifier.padding(top = 80.dp), color = Color(0xff451f0b), textAlign = TextAlign.Center)
            }
        }
    }
}

internal fun <T> LazyListScope.shelfRows(
    shelf: ShelfLayout,
    books: List<T>,
    title: String,
    key: (T) -> String,
    book: @Composable (T) -> Unit,
) {
    if (books.isEmpty()) return
    item(contentType = shelfHeaderType) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = shelf.side, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                title, Modifier.semantics { heading() }, style = railTextStyle(16.sp),
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
    val columns = shelf.columns
    items(
        count = (books.size + columns - 1) / columns,
        key = { "shelf:" + key(books[it * columns]) },
        contentType = { shelfType },
    ) { row ->
        Row(Modifier.fillMaxWidth().height(pitch).padding(horizontal = shelf.side)) {
            repeat(columns) { column ->
                val index = row * columns + column
                Box(Modifier.weight(1f)) {
                    if (index < books.size) {
                        val entry = books[index]
                        androidx.compose.runtime.key(key(entry)) { book(entry) }
                    }
                }
            }
        }
    }
}

private data class Binding(val ink: Color, val paper: Color, val accent: Color, val secondary: Color)

private val bindings = listOf(
    Binding(Color(0xff354e6f), Color(0xffdceeff), Color(0xff9fc8f4), Color(0xffb6b1e6)),
    Binding(Color(0xff74443f), Color(0xffffebdc), Color(0xfff6ae9e), Color(0xfff7d294)),
    Binding(Color(0xff28564e), Color(0xffdcf5eb), Color(0xff96d8c1), Color(0xffb5d6ee)),
    Binding(Color(0xff534571), Color(0xffece6ff), Color(0xffbca9ee), Color(0xfff1bdd5)),
    Binding(Color(0xff674d31), Color(0xfffff4cc), Color(0xfff8d48b), Color(0xfff5b69c)),
    Binding(Color(0xff75435c), Color(0xffffe4ef), Color(0xfff1aaca), Color(0xffcbb7ee)),
)

// Match displayBooks in player.js: iterate Unicode code points and wrap at 32 bits.
internal fun bindingIndex(title: String): Int {
    var hash = 0u
    var i = 0
    while (i < title.length) {
        val point = title.codePointAt(i)
        hash = hash * 31u + point.toUInt()
        i += Character.charCount(point)
    }
    return (hash % 6u).toInt()
}

@Composable
private fun DefaultCover(title: String, author: String, modifier: Modifier) {
    val index = remember(title) { bindingIndex(title) }
    val binding = bindings[index]
    Column(
        modifier.size(108.dp, 160.dp).background(binding.paper).drawBehind {
            val radius = 51.dp.toPx()
            val center = Offset(69.dp.toPx(), 156.dp.toPx())
            when (index % 3) {
                1 -> rotate(34f, center) {
                    val square = Size(radius * 2, radius * 2)
                    val corner = center - Offset(radius, radius)
                    drawRect(binding.secondary, corner + Offset(-58.dp.toPx(), 20.dp.toPx()), square)
                    drawRect(binding.accent, corner, square)
                }
                2 -> {
                    val left = center - Offset(37.dp.toPx(), 0f)
                    drawCircle(binding.secondary, radius, left + Offset(56.dp.toPx(), 14.dp.toPx()))
                    drawCircle(binding.accent, radius, left)
                }
                else -> {
                    drawCircle(binding.secondary, radius, center + Offset(-58.dp.toPx(), 20.dp.toPx()))
                    drawCircle(binding.accent, radius, center)
                }
            }
        }.padding(start = 13.dp, top = 16.dp, end = 9.dp, bottom = 10.dp),
    ) {
        Text(
            title, color = binding.ink, maxLines = 4, overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                fontFamily = Ios5Sans, fontSize = 15.sp, lineHeight = 18.75.sp, fontWeight = FontWeight.Bold,
            ),
        )
        Text(
            author, Modifier.padding(top = 6.dp), color = binding.ink, maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = TextStyle(fontFamily = Ios5Sans, fontSize = 11.sp),
        )
    }
}

@Composable
private fun BookCover(title: String, author: String, path: String, checked: Boolean) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val painter = if (path.isBlank()) null else key(path) {
        val request = remember(context, path, density) {
            ImageRequest.Builder(context).data(path).apply {
                with(density) { size(124.dp.roundToPx(), 166.dp.roundToPx()) }
                if (path.startsWith("archive-cover://")) diskCachePolicy(CachePolicy.DISABLED)
            }.build()
        }
        rememberAsyncImagePainter(request)
    }
    val shape = RoundedCornerShape(2.dp)
    // Desktop button's three box-shadows, rendered with a 20px transparent margin.
    val shadow = ImageBitmap.imageResource(R.drawable.ebook_shadow)
    val cover = Modifier.drawBehind {
        // Scale the margins with the cover so the inner shadow edge stays flush.
        val dx = (size.width * 20 / 108).toInt()
        val dy = (size.height * 20 / 160).toInt()
        drawImage(
            shadow,
            dstOffset = IntOffset(-dx, -dy),
            dstSize = IntSize(size.width.toInt() + dx * 2, size.height.toInt() + dy * 2),
        )
    }.clip(shape).clearAndSetSemantics {}
        .border(if (checked) 3.dp else .5.dp, if (checked) Color(0xfff1e9d9) else Color(0x55291403), shape)
        .drawWithCache {
            val spine = Brush.horizontalGradient(
                0f to Color(0x44000000), .02f to Color(0x33ffffff),
                .04f to Color(0x22000000), .07f to Color.Transparent,
            )
            onDrawWithContent {
                drawContent()
                drawRect(spine)
            }
        }
    if (painter != null && painter.state is AsyncImagePainter.State.Success) {
        val ratio = painter.intrinsicSize.width / painter.intrinsicSize.height
        Image(painter, null, cover.sizeIn(maxWidth = 124.dp, maxHeight = 166.dp).aspectRatio(ratio))
    } else {
        DefaultCover(title, author, cover)
    }
}

internal fun shelfTitle(title: String, path: String) =
    title.ifBlank { path.substringAfterLast('/').substringAfterLast('\\') }

@Composable
internal fun LocalShelfBook(
    book: EbookBook,
    onOpenBook: (String) -> Unit,
    onOpenExport: (String) -> Unit,
    onMessage: (String) -> Unit,
    recent: Boolean = false,
    checked: Boolean? = null,
) {
    ShelfBook(
        title = shelfTitle(book.title, book.path),
        author = book.author,
        coverPath = book.coverPath,
        progress = LocalShelfProgress.current[book.path] ?: 0f,
        pinned = recent && book.isPinned,
        checked = checked,
        onClick = { onOpenBook(book.path) },
        bookMenu = if (checked != null) null else { menu ->
            EbookMenu(menu, book.path, onOpenExport, onMessage, showPin = recent, pinned = book.isPinned)
        },
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ShelfBook(
    title: String,
    author: String,
    coverPath: String,
    onClick: () -> Unit,
    progress: Float = 0f,
    details: String = "",
    checked: Boolean? = null,
    remote: Boolean = false,
    pinned: Boolean = false,
    bookMenu: (@Composable (MutableState<Boolean>) -> Unit)? = null,
) {
    val available = LocalRemoteAvailable.current
    val menu = remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val pressed by interactions.collectIsPressedAsState()
    val lift by animateDpAsState(if (hovered || pressed) 4.dp else 0.dp, tween(150), label = "book lift")
    Box(
        Modifier.fillMaxWidth().height(pitch).alpha(if (available) 1f else .45f)
            .combinedClickable(
                interactionSource = interactions,
                indication = null,
                enabled = available,
                onClick = onClick,
                onLongClick = if (bookMenu == null) null else ({ menu.value = true }),
            ).semantics {
                contentDescription = listOf(title, author, details).filter { it.isNotBlank() }.joinToString(" · ")
                if (checked != null) selected = checked
            },
    ) {
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(titleRail).padding(horizontal = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            // The pale lower edge makes the dark lettering look cut into the wood.
            Text(
                title,
                modifier = Modifier.clearAndSetSemantics {},
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = railTextStyle(13.sp),
            )
        }
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = titleRail + 18.dp).offset(y = -lift)) {
            // Keep artwork, generated typography, spine and shadows at the same scale.
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density * coverScale, density.fontScale)) {
                BookCover(title, author, coverPath, checked == true)
            }
        }
        Row(
            Modifier.align(Alignment.TopCenter).padding(top = 2.dp).height(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (checked != null) Checkbox(
                checked, onCheckedChange = null,
                colors = CheckboxDefaults.colors(checkedColor = Color(0xff57443a), uncheckedColor = Color(0xfff1e9d9)),
            )
            if (remote) Ios5RemoteStatusIcon()
            if (pinned) Icon(Icons.Filled.PushPin, "已置顶", Modifier.size(16.dp), tint = Color(0xfff1e9d9))
        }
        if (progress > 0f) {
            val fraction = progress.coerceAtMost(1f)
            Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = titleRail + 6.dp)
                    .size(76.dp, 5.dp).clip(RoundedCornerShape(50))
                    .background(Color(0xff57443a))
                    .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) },
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(Color(0xfff1e9d9)))
            }
        }
        bookMenu?.invoke(menu)
    }
}
