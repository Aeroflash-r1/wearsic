package com.wearsic.app.tile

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
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.wearsic.app.MainActivity

/**
 * The Wearsic glanceable tile: what's playing, and transport control
 * without opening the app. Deliberately light — the system calls
 * [onTileRequest] only when the tile is shown/refreshed, playback identity
 * comes from [TilePlaybackStore] (no network, no polling), and the
 * 5-minute freshness window keeps re-renders rare. Buttons launch
 * [MainActivity] with the existing `tile_action` extra ("toggle" / "next"
 * / "prev"), which the playback controller buffers until its media
 * controller is connected — a tap during cold start is never lost.
 */
class WearsicTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> =
        Futures.immediateFuture(buildTile())

    override fun onResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(buildResources())

    private fun buildTile(): TileBuilders.Tile {
        val state = TilePlaybackStore.snapshot()
        val column = LayoutElementBuilders.Column.Builder()
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(ID_OPEN, action = null))
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setStart(dp(20f))
                            .setEnd(dp(20f))
                            .setTop(dp(14f))
                            .setBottom(dp(10f))
                            .build()
                    )
                    .build()
            )
            .addContent(text("WEARSIC", 11f, MINT, bold = true, maxLines = 1))
            .addContent(spacer(7f))
            .addContent(
                text(
                    text = if (state.hasTrack && state.title.isNotBlank()) state.title else "Nothing playing",
                    sizeSp = 17f,
                    color = WHITE,
                    bold = true,
                    maxLines = 2,
                )
            )
            .addContent(spacer(2f))
            .addContent(
                text(
                    text = when {
                        state.hasTrack && state.artist.isNotBlank() -> state.artist
                        state.hasTrack -> "Wearsic"
                        else -> "Open to play music"
                    },
                    sizeSp = 12f,
                    color = SECONDARY,
                    bold = false,
                    maxLines = 1,
                )
            )
            .addContent(spacer(12f))
            .addContent(
                LayoutElementBuilders.Row.Builder()
                    .addContent(button(RES_PREV, 38f, ID_PREV, "prev", WHITE))
                    .addContent(spacer(16f, width = true))
                    .addContent(
                        button(
                            resId = if (state.isPlaying) RES_PAUSE else RES_PLAY,
                            sizeDp = 48f,
                            clickableId = ID_TOGGLE,
                            action = "toggle",
                            tint = MINT,
                        )
                    )
                    .addContent(spacer(16f, width = true))
                    .addContent(button(RES_NEXT, 38f, ID_NEXT, "next", WHITE))
                    .build()
            )
            .build()

        val layout = LayoutElementBuilders.Layout.Builder()
            .setRoot(column)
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
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(FRESHNESS_INTERVAL_MS)
            .build()
    }

    private fun buildResources(): ResourceBuilders.Resources {
        val builder = ResourceBuilders.Resources.Builder().setVersion(RESOURCES_VERSION)
        for ((key, resId) in listOf(
            RES_PREV to android.R.drawable.ic_media_previous,
            RES_NEXT to android.R.drawable.ic_media_next,
            RES_PLAY to android.R.drawable.ic_media_play,
            RES_PAUSE to android.R.drawable.ic_media_pause,
        )) {
            builder.addIdToImageMapping(
                key,
                ResourceBuilders.ImageResource.Builder()
                    .setAndroidResourceByResId(
                        ResourceBuilders.AndroidImageResourceByResId.Builder()
                            .setResourceId(resId)
                            .build()
                    )
                    .build(),
            )
        }
        return builder.build()
    }

    private fun button(
        resId: String,
        sizeDp: Float,
        clickableId: String,
        action: String,
        tint: Int,
    ): LayoutElementBuilders.Box {
        return LayoutElementBuilders.Box.Builder()
            .setWidth(dp(sizeDp))
            .setHeight(dp(sizeDp))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(clickable(clickableId, action))
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Image.Builder()
                    .setResourceId(resId)
                    .setWidth(dp(sizeDp * 0.6f))
                    .setHeight(dp(sizeDp * 0.6f))
                    .setColorFilter(
                        LayoutElementBuilders.ColorFilter.Builder()
                            .setTint(colorProp(tint))
                            .build()
                    )
                    .build()
            )
            .build()
    }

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

    private fun clickable(id: String, action: String?): ModifiersBuilders.Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(MainActivity::class.java.name)
        if (action != null) {
            activity.addKeyToExtraMapping(
                EXTRA_TILE_ACTION,
                ActionBuilders.AndroidStringExtra.Builder().setValue(action).build(),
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

        private const val RESOURCES_VERSION = "wearsic-tile-v1"
        private const val FRESHNESS_INTERVAL_MS = 300_000L

        private const val ID_OPEN = "wearsic_tile_open"
        private const val ID_TOGGLE = "wearsic_tile_toggle"
        private const val ID_NEXT = "wearsic_tile_next"
        private const val ID_PREV = "wearsic_tile_prev"

        private const val RES_PREV = "res_prev"
        private const val RES_NEXT = "res_next"
        private const val RES_PLAY = "res_play"
        private const val RES_PAUSE = "res_pause"

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val SECONDARY = 0xFF9E9E9E.toInt()
        private const val MINT = 0xFF7FD8B4.toInt()

        private const val FONT_WEIGHT_BOLD = LayoutElementBuilders.FONT_WEIGHT_BOLD

        /** Asks the system to re-render the tile soon (identity changed). */
        fun requestRefresh(context: android.content.Context) {
            runCatching {
                TileService.getUpdater(context).requestUpdate(WearsicTileService::class.java)
            }
        }
    }
}
