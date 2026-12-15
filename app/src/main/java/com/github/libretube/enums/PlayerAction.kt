package com.github.libretube.enums

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.github.libretube.R

/**
 * Actions of the video player that can either be shown as an icon in the player's top bar
 * or as an entry of the player's options menu.
 */
enum class PlayerAction(
    val key: String,
    @StringRes val title: Int,
    @DrawableRes val icon: Int
) {
    DEARROW("dearrow", R.string.contribute_to_dearrow, R.drawable.ic_dearrow),
    SPONSORBLOCK("sponsorblock", R.string.tooltip_sponsorblock, R.drawable.ic_sb_enabled),
    CREATE_SEGMENT("create_segment", R.string.sb_create_segment, R.drawable.ic_upload_segment),
    QUEUE("queue", R.string.queue, R.drawable.ic_queue),
    CAPTIONS("captions", R.string.captions, R.drawable.ic_caption),
    PLAYBACK_SPEED("playback_speed", R.string.playback_speed, R.drawable.ic_speed),
    QUALITY("quality", R.string.quality, R.drawable.ic_hd),
    AUDIO_TRACK("audio_track", R.string.audio_track, R.drawable.ic_audio),
    REPEAT_MODE("repeat_mode", R.string.repeat_mode, R.drawable.ic_repeat),
    RESIZE_MODE("resize_mode", R.string.player_resize_mode, R.drawable.ic_resize_mode_fit),
    SLEEP_TIMER("sleep_timer", R.string.sleep_timer, R.drawable.ic_sleep),
    STATS("stats", R.string.stats_for_nerds, R.drawable.ic_info);

    companion object {
        fun fromKey(key: String) = entries.firstOrNull { it.key == key }
    }
}
