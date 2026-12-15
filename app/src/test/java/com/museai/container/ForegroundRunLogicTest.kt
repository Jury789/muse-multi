package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3.9-bos foreground-service state logic. */
class ForegroundRunLogicTest {

    @Test
    fun startsAtRunStartAndStopsWhenIdle() {
        assertEquals(
            ForegroundRunLogic.Action.START,
            ForegroundRunLogic.decide(
                workActive = true,
                serviceRunning = false,
                textChanged = true
            )
        )
        assertEquals(
            ForegroundRunLogic.Action.STOP,
            ForegroundRunLogic.decide(
                workActive = false,
                serviceRunning = true,
                textChanged = false
            )
        )
        // Never a permanent idle service (heat/battery).
        assertEquals(
            ForegroundRunLogic.Action.NONE,
            ForegroundRunLogic.decide(
                workActive = false,
                serviceRunning = false,
                textChanged = true
            )
        )
    }

    @Test
    fun updatesOnlyWhenStageTextChanges() {
        assertEquals(
            ForegroundRunLogic.Action.UPDATE,
            ForegroundRunLogic.decide(
                workActive = true,
                serviceRunning = true,
                textChanged = true
            )
        )
        assertEquals(
            ForegroundRunLogic.Action.NONE,
            ForegroundRunLogic.decide(
                workActive = true,
                serviceRunning = true,
                textChanged = false
            )
        )
    }

    @Test
    fun notificationTextIsHonestStagePercent() {
        assertEquals(
            "Muse 1 bekerja • 60%",
            ForegroundRunLogic.notificationText(
                "Muse 1 bekerja", 60
            )
        )
        assertEquals(
            "Kurir Bos berjalan",
            ForegroundRunLogic.notificationText("", 0)
        )
        assertEquals(
            "QC Gemini • 100%",
            ForegroundRunLogic.notificationText(
                "QC Gemini", 140
            )
        )
    }

    @Test
    fun physicalPauseDoesNotCancelActiveRun() {
        // Virtual display: activity paused, work active.
        assertTrue(
            ForegroundRunLogic.mayDriveWebViews(
                activityResumed = false,
                workActive = true
            )
        )
        assertFalse(
            ForegroundRunLogic.shouldRestAfterRun(
                activityResumed = false,
                workActive = true
            )
        )
        // Run over while backgrounded: rest everything.
        assertTrue(
            ForegroundRunLogic.shouldRestAfterRun(
                activityResumed = false,
                workActive = false
            )
        )
        assertFalse(
            ForegroundRunLogic.mayDriveWebViews(
                activityResumed = false,
                workActive = false
            )
        )
    }
}
