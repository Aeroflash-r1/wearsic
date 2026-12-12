package com.wearsic.app.tile

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.wear.tiles.ActionBuilders
import androidx.wear.tiles.ColorBuilders
import androidx.wear.tiles.DimensionBuilders
import androidx.wear.tiles.LayoutElementBuilders
import androidx.wear.tiles.ModifiersBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.ResourceBuilders
import androidx.wear.tiles.TimelineBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import coil.Coil
import coil.request.ImageRequest
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListenableFutureTask
import com.wearsic.app.MainActivity
import com.wearsic.app.R
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking

/**
 * The Wearsic glanceable tile, modelled on the system media tile face:
 * pure-black ground (or the now-playing artwork under a dark scrim),
 * app icon + track/artist block top-left, a centered transport row
 * (previous / scalloped play-pause badge / next), and Queue/More pills
 * along the bottom. Everything is static vector art and the tile only
 * re-renders on track/play-state changes — no polling, no animation —
 * so it stays as cheap as a tile can be.
 *
 * Transport buttons act in place via the invisible
 * [TileCommandActivity] trampoline and never open the app UI. Queue
 * opens the app on the Queue screen; More opens the app on the Player.
 * Tapping the tile body does nothing. Identity comes from
 * [TilePlaybackStore]; artwork is fetched once per track in
 * [onResourcesRequest] and cached (240px, inline raw pixels).
 */
class WearsicTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> =
        Futures.immediateFuture(buildTile())

    override fun onResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> {
        val task = ListenableFutureTask.create<ResourceBuilders.Resources> {
            buildResources()
        }
        IO_EXECUTOR.execute(task)
        return task
    }

    // ── Tile layout ────────────────────────────────────────────────────

    private fun buildTile(): TileBuilders.Tile {
        val state = TilePlaybackStore.snapshot()
        val artwork = cachedBitmap?.takeIf { cachedKey == artworkKey(state) }
        val expanded = DimensionBuilders.ExpandedDimensionProp.Builder().build()

        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(expanded)
            .setHeight(expanded)
        if (artwork != null) {
            root.addContent(fullImage(RES_ARTWORK, expanded))
            root.addContent(fullImage(RES_BG_OVERLAY, expanded))
        } else {
            root.addContent(fullImage(RES_BG_VIOLET, expanded))
        }

        val title = if (state.hasTrack && state.title.isNotBlank()) state.title else "Nothing playing"
        val artist = when {
            state.hasTrack && state.artist.isNotBlank() -> state.artist
            state.hasTrack -> "Wearsic"
            else -> "Open to play music"
        }
        val trackText = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
            .addContent(text(title, 15f, WHITE, bold = true, maxLines = 1))
            .addContent(text(artist, 12f, GREY, bold = false, maxLines = 1))
            .build()

        val column = LayoutElementBuilders.Column.Builder()
            .setWidth(expanded)
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(dp(20f))
                            .setEnd(dp(20f))
                            .setTop(dp(26f))
                            .setBottom(dp(12f))
                            .build()
                    )
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .setWidth(expanded)
                    .addContent(spacer(12f, width = true))
                    .addContent(
                        LayoutElementBuilders.Image.Builder()
                            .setResourceId(RES_WICON)
                            .setWidth(dp(20f))
                            .setHeight(dp(20f))
                            .build()
                    )
                    .addContent(spacer(6f, width = true))
                    .addContent(trackText)
                    .build()
            )
            .addContent(spacer(14f))
            .addContent(transportRow(state.isPlaying))
            .addContent(spacer(12f))
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .addContent(
                        button(
                            resId = RES_QUEUE,
                            widthDp = 58f,
                            heightDp = 28f,
                            id = ID_QUEUE,
                            action = "queue",
                            target = MainActivity::class.java,
                        )
                    )
                    .addContent(spacer(18f, width = true))
                    .addContent(
                        button(
                            resId = RES_MORE,
                            widthDp = 58f,
                            heightDp = 28f,
                            id = ID_MORE,
                            action = null,
                            target = MainActivity::class.java,
                            openPlayer = true,
                        )
                    )
                    .build()
            )
            .build()
        root.addContent(column)

        val layout = LayoutElementBuilders.Layout.Builder()
            .setRoot(root.build())
            .build()
        val timeline = TimelineBuilders.Timeline.Builder()
            .addTimelineEntry(
                TimelineBuilders.TimelineEntry.Builder()
                    .setLayout(layout)
                    .build()
            )
            .build()

        return TileBuilders.Tile.Builder()
            .setTimeline(timeline)
            .setResourcesVersion(resourcesVersion(state))
            .setFreshnessIntervalMillis(FRESHNESS_INTERVAL_MS)
            .build()
    }

    private fun transportRow(isPlaying: Boolean): LayoutElementBuilders.Row =
        LayoutElementBuilders.Row.Builder()
            .addContent(
                button(
                    resId = RES_PREV,
                    widthDp = 38f,
                    heightDp = 38f,
                    id = ID_PREV,
                    action = "prev",
                    target = TileCommandActivity::class.java,
                )
            )
            .addContent(spacer(10f, width = true))
            .addContent(
                button(
                    resId = if (isPlaying) RES_PAUSE else RES_PLAY,
                    widthDp = 56f,
                    heightDp = 56f,
                    id = ID_TOGGLE,
                    action = "toggle",
                    target = TileCommandActivity::class.java,
                )
            )
            .addContent(spacer(10f, width = true))
            .addContent(
                button(
                    resId = RES_NEXT,
                    widthDp = 38f,
                    heightDp = 38f,
                    id = ID_NEXT,
                    action = "next",
                    target = TileCommandActivity::class.java,
                )
            )
            .build()

    private fun button(
        resId: String,
        widthDp: Float,
        heightDp: Float,
        id: String,
        action: String?,
        target: Class<*>,
        openPlayer: Boolean = false,
    ): LayoutElementBuilders.Box =
        LayoutElementBuilders.Box.Builder()
            .setWidth(dp(widthDp))
            .setHeight(dp(heightDp))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(id, action, target, openPlayer))
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Image.Builder()
                    .setResourceId(resId)
                    .setWidth(dp(widthDp))
                    .setHeight(dp(heightDp))
                    .build()
            )
            .build()

    private fun fullImage(
        resId: String,
        expanded: DimensionBuilders.ExpandedDimensionProp,
    ): LayoutElementBuilders.Image =
        LayoutElementBuilders.Image.Builder()
            .setResourceId(resId)
            .setWidth(expanded)
            .setHeight(expanded)
            .build()

    // ── Resources (artwork + vector icons) ─────────────────────────────

    // The tiles wrapper's @Format annotation omits ARGB_8888, but the
    // value (2) is valid ProtoLayout and renders correctly on-device.
    @SuppressLint("WrongConstant")
    private fun buildResources(): ResourceBuilders.Resources {
        val state = TilePlaybackStore.snapshot()
        val builder = ResourceBuilders.Resources.Builder()
            .setVersion(resourcesVersion(state))

        fun vector(resId: String, drawableRes: Int) {
            builder.addIdToImageMapping(
                resId,
                ResourceBuilders.ImageResource.Builder()
                    .setAndroidResourceByResId(
                        ResourceBuilders.AndroidImageResourceByResId.Builder()
                            .setResourceId(drawableRes)
                            .build()
                    )
                    .build(),
            )
        }
        vector(RES_WICON, R.drawable.ic_launcher_foreground)
        vector(RES_PREV, R.drawable.ic_tile_btn_prev)
        vector(RES_NEXT, R.drawable.ic_tile_btn_next)
        vector(RES_PLAY, R.drawable.ic_tile_btn_play)
        vector(RES_PAUSE, R.drawable.ic_tile_btn_pause)
        vector(RES_QUEUE, R.drawable.ic_tile_btn_queue)
        vector(RES_MORE, R.drawable.ic_tile_btn_more)
        vector(RES_BG_VIOLET, R.drawable.ic_tile_bg_violet)
        vector(RES_BG_OVERLAY, R.drawable.ic_tile_bg_overlay)

        val artworkBefore = cachedKey
        loadArtworkBlocking(state)?.let { bitmap ->
            if (cachedKey != artworkBefore) {
                // Freshly cached: ask the system to re-render so the tile
                // picks the artwork up now instead of at freshness expiry.
                requestRefresh(applicationContext)
            }
            // Inline images carry raw pixels (no compressed formats in
            // ProtoLayout): pack ARGB ints in native order.
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val buffer = java.nio.ByteBuffer.allocate(pixels.size * 4)
                .order(java.nio.ByteOrder.nativeOrder())
            pixels.forEach { buffer.putInt(it) }
            builder.addIdToImageMapping(
                RES_ARTWORK,
                ResourceBuilders.ImageResource.Builder()
                    .setInlineResource(
                        ResourceBuilders.InlineImageResource.Builder()
                            .setData(buffer.array())
                            .setWidthPx(bitmap.width)
                            .setHeightPx(bitmap.height)
                            .setFormat(IMAGE_FORMAT_ARGB_8888)
                            .build()
                    )
                    .build(),
            )
        }
        return builder.build()
    }

    /**
     * Blocking artwork fetch for [onResourcesRequest] (runs on the IO
     * executor). Returns the cached bitmap when the track is unchanged;
     * null when the track has no artwork or the fetch fails — the tile
     * then renders on the pure-black background instead.
     */
    private fun loadArtworkBlocking(state: TilePlaybackStore.Snapshot): Bitmap? {
        val url = state.artworkUrl?.takeIf { it.isNotBlank() } ?: run {
            android.util.Log.i("WearsicTile", "no artwork url for track ${state.trackId}")
            return null
        }
        val key = artworkKey(state)
        cachedBitmap?.takeIf { cachedKey == key }?.let { return it }
        val request = ImageRequest.Builder(applicationContext)
            .data(url)
            .size(240)
            .allowHardware(false)
            .build()
        val result = try {
            runBlocking { Coil.imageLoader(applicationContext).execute(request) }
        } catch (e: Exception) {
            android.util.Log.w("WearsicTile", "artwork fetch failed", e)
            null
        }
        val bitmap = (result?.drawable as? BitmapDrawable)?.bitmap
        android.util.Log.i(
            "WearsicTile",
            "artwork fetch track=${state.trackId} ok=${bitmap != null}",
        )
        if (bitmap != null) {
            cachedBitmap = bitmap
            cachedKey = key
        }
        return bitmap
    }

    private fun artworkKey(state: TilePlaybackStore.Snapshot): String =
        state.trackId + "|" + (state.artworkUrl ?: "")

    private fun resourcesVersion(state: TilePlaybackStore.Snapshot): String =
        "wearsic-tile-v3-" + artworkKey(state).hashCode()

    // ── Element helpers ────────────────────────────────────────────────

    private fun text(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean,
        maxLines: Int,
    ): LayoutElementBuilders.Text =
        LayoutElementBuilders.Text.Builder()
            .setText(text)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setSize(sp(sizeSp))
                    .setColor(colorProp(color))
                    .apply { if (bold) setWeight(FONT_WEIGHT_BOLD) }
                    .build()
            )
            .setMaxLines(maxLines)
            .build()

    private fun spacer(sizeDp: Float, width: Boolean = false): LayoutElementBuilders.Spacer {
        val builder = LayoutElementBuilders.Spacer.Builder()
        if (width) builder.setWidth(dp(sizeDp)) else builder.setHeight(dp(sizeDp))
        return builder.build()
    }

    private fun clickable(
        id: String,
        action: String?,
        target: Class<*>,
        openPlayer: Boolean = false,
    ): ModifiersBuilders.Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(target.name)
        if (action != null) {
            activity.addKeyToExtraMapping(
                EXTRA_TILE_ACTION,
                ActionBuilders.AndroidStringExtra.Builder().setValue(action).build(),
            )
        }
        if (openPlayer) {
            activity.addKeyToExtraMapping(
                MainActivity.EXTRA_OPEN_PLAYER,
                ActionBuilders.AndroidBooleanExtra.Builder().setValue(true).build(),
            )
        }
        return ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(
                ActionBuilders.LaunchAction.Builder()
                    .setAndroidActivity(activity.build())
                    .build()
            )
            .build()
    }

    private fun dp(value: Float): DimensionBuilders.DpProp =
        DimensionBuilders.DpProp.Builder().setValue(value).build()

    private fun sp(value: Float): DimensionBuilders.SpProp =
        DimensionBuilders.SpProp.Builder().setValue(value).build()

    private fun colorProp(argb: Int): ColorBuilders.ColorProp =
        ColorBuilders.ColorProp.Builder().setArgb(argb).build()

    companion object {
        const val EXTRA_TILE_ACTION = "tile_action"

        // ProtoLayout IMAGE_FORMAT_ARGB_8888. The tiles wrapper only exposes
        // UNDEFINED/RGB_565 constants, so spell the value (2) out here.
        private const val IMAGE_FORMAT_ARGB_8888 = 2

        private const val FRESHNESS_INTERVAL_MS = 300_000L

        private const val RES_WICON = "res_wicon"
        private const val RES_PREV = "res_prev"
        private const val RES_NEXT = "res_next"
        private const val RES_PLAY = "res_play"
        private const val RES_PAUSE = "res_pause"
        private const val RES_QUEUE = "res_queue"
        private const val RES_MORE = "res_more"
        private const val RES_ARTWORK = "res_artwork"
        private const val RES_BG_VIOLET = "res_bg_violet"
        private const val RES_BG_OVERLAY = "res_bg_overlay"

        private const val ID_TOGGLE = "wearsic_tile_toggle"
        private const val ID_NEXT = "wearsic_tile_next"
        private const val ID_PREV = "wearsic_tile_prev"
        private const val ID_QUEUE = "wearsic_tile_queue"
        private const val ID_MORE = "wearsic_tile_more"

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val GREY = 0xFFB8B8B8.toInt()

        private const val FONT_WEIGHT_BOLD = LayoutElementBuilders.FONT_WEIGHT_BOLD

        private val IO_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wearsic-tile-artwork").apply { isDaemon = true }
        }

        @Volatile
        private var cachedBitmap: Bitmap? = null

        @Volatile
        private var cachedKey: String? = null

        /** Asks the system to re-render the tile soon (identity changed). */
        fun requestRefresh(context: android.content.Context) {
            runCatching {
                TileService.getUpdater(context).requestUpdate(WearsicTileService::class.java)
            }
        }
    }
}
