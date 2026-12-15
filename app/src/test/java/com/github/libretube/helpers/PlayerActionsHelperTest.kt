package com.github.libretube.helpers

import com.github.libretube.enums.PlayerAction
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerActionsHelperTest {
    @Test
    fun emptyPreferenceUsesDefaults() {
        assertEquals(PlayerActionsHelper.defaultLayout, PlayerActionsHelper.parse(""))
        assertEquals(PlayerActionsHelper.defaultLayout, PlayerActionsHelper.parse(null))
        assertEquals(PlayerActionsHelper.defaultLayout, PlayerActionsHelper.parse("garbage"))
    }

    @Test
    fun defaultBarHasCaptionsAndSpeedButNoSponsorBlock() {
        val bar = PlayerActionsHelper.defaultLayout.bar
        assert(PlayerAction.CAPTIONS in bar)
        assert(PlayerAction.PLAYBACK_SPEED in bar)
        assert(PlayerAction.SPONSORBLOCK !in bar)
        assert(PlayerAction.CREATE_SEGMENT !in bar)
    }

    @Test
    fun defaultLayoutContainsEveryActionOnce() {
        val layout = PlayerActionsHelper.defaultLayout
        assertEquals(PlayerAction.entries.toSet(), (layout.bar + layout.menu).toSet())
        assertEquals(PlayerAction.entries.size, layout.bar.size + layout.menu.size)
    }

    @Test
    fun roundTrip() {
        val layout = PlayerActionLayout(
            bar = listOf(PlayerAction.STATS, PlayerAction.QUEUE),
            menu = PlayerAction.entries.filter {
                it != PlayerAction.STATS && it != PlayerAction.QUEUE
            }.reversed()
        )
        assertEquals(layout, PlayerActionsHelper.parse(PlayerActionsHelper.serialize(layout)))
    }

    @Test
    fun unknownDuplicateAndMissingKeys() {
        val layout = PlayerActionsHelper.parse("queue,unknown,queue|captions,queue,stats")
        assertEquals(listOf(PlayerAction.QUEUE), layout.bar)
        assertEquals(listOf(PlayerAction.CAPTIONS, PlayerAction.STATS), layout.menu.take(2))
        assertEquals(PlayerAction.entries.size, layout.bar.size + layout.menu.size)
        assertEquals(PlayerAction.entries.toSet(), (layout.bar + layout.menu).toSet())
    }

    @Test
    fun emptyBarIsAllowed() {
        val layout = PlayerActionsHelper.parse("|stats")
        assertEquals(emptyList<PlayerAction>(), layout.bar)
        assertEquals(PlayerAction.STATS, layout.menu.first())
    }
}
