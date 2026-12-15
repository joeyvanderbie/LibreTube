package com.github.libretube.helpers

import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.enums.PlayerAction

/**
 * Which player actions are shown as icons in the player bar and which ones in the options menu,
 * each in the order chosen by the user.
 */
data class PlayerActionLayout(
    val bar: List<PlayerAction>,
    val menu: List<PlayerAction>
)

object PlayerActionsHelper {
    private const val GROUP_SEPARATOR = "|"
    private const val ITEM_SEPARATOR = ","

    val defaultLayout = PlayerActionLayout(
        bar = listOf(
            PlayerAction.DEARROW,
            PlayerAction.CAPTIONS,
            PlayerAction.PLAYBACK_SPEED,
            PlayerAction.QUEUE
        ),
        menu = listOf(
            PlayerAction.SPONSORBLOCK,
            PlayerAction.CREATE_SEGMENT,
            PlayerAction.REPEAT_MODE,
            PlayerAction.RESIZE_MODE,
            PlayerAction.SLEEP_TIMER,
            PlayerAction.QUALITY,
            PlayerAction.AUDIO_TRACK,
            PlayerAction.STATS
        )
    )

    /**
     * Parse the stored preference, e.g. "captions,queue|repeat_mode,stats".
     *
     * Unknown or duplicate keys are ignored, and actions that are missing (e.g. ones added in a
     * newer version of the app) are appended to the options menu.
     */
    fun parse(value: String?): PlayerActionLayout {
        if (value.isNullOrBlank() || !value.contains(GROUP_SEPARATOR)) return defaultLayout

        val seen = mutableSetOf<PlayerAction>()
        fun parseGroup(group: String) = group.split(ITEM_SEPARATOR)
            .mapNotNull { PlayerAction.fromKey(it.trim()) }
            .filter { seen.add(it) }

        val (barPart, menuPart) = value.split(GROUP_SEPARATOR, limit = 2)
        val bar = parseGroup(barPart)
        val menu = parseGroup(menuPart)
        val missing = PlayerAction.entries.filter { it !in seen }
        return PlayerActionLayout(bar, menu + missing)
    }

    fun serialize(layout: PlayerActionLayout): String =
        layout.bar.joinToString(ITEM_SEPARATOR) { it.key } + GROUP_SEPARATOR +
            layout.menu.joinToString(ITEM_SEPARATOR) { it.key }

    fun getLayout(): PlayerActionLayout =
        parse(PreferenceHelper.getString(PreferenceKeys.PLAYER_ACTIONS, ""))

    fun setLayout(layout: PlayerActionLayout) {
        PreferenceHelper.putString(PreferenceKeys.PLAYER_ACTIONS, serialize(layout))
    }

    fun resetLayout() {
        PreferenceHelper.remove(PreferenceKeys.PLAYER_ACTIONS)
    }
}
