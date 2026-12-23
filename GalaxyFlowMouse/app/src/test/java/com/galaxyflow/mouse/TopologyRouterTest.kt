package com.galaxyflow.mouse

import com.galaxyflow.mouse.core.TopologyRouter
import org.junit.Assert.*
import org.junit.Test

class TopologyRouterTest {
    @Test fun traversesAllFourScreens() {
        val r = TopologyRouter()
        assertEquals("s25", r.current().id)
        assertEquals("s23", r.moveRight().id)
        assertEquals("fold", r.moveRight().id)
        assertEquals("dex", r.moveRight().id)
    }

    @Test fun foldSwitchesResolution() {
        val r = TopologyRouter()
        r.setFolded(true)
        assertEquals(904, r.screens().first { it.id == "fold" }.widthPx)
        r.setFolded(false)
        assertEquals(1812, r.screens().first { it.id == "fold" }.widthPx)
    }
}
