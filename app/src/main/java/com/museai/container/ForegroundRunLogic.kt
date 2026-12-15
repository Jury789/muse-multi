package com.museai.container

/**
 * 1.3.9-bos — pure state logic for the courier foreground
 * service. No Android types, so start/stop/update decisions
 * are unit-testable offline (CI runs testDebugUnitTest).
 *
 * Live lesson 2026-12-15 (1.3.8, virtual display, Ambri on
 * the main screen): changing pause logic alone still ended
 * code BACKGROUND at 60% after Muse 1 finished. The run
 * must be an official Android foreground service from the
 * first second of the run until the last stage ends, and
 * never while idle (heat/battery).
 *
 * Rebuild trigger: Run #14 failed on Maven Central
 * HTTP 429 while resolving plugins, not on code.
 */
object ForegroundRunLogic {

    /** What the service layer should do after a sync. */
    enum class Action { START, UPDATE, STOP, NONE }

    /**
     * Decide the service action from work state alone.
     * [workActive] = courier, Boss prompt, or Boss-reply
     * watch is running. [serviceRunning] = we believe the
     * foreground service is up. [textChanged] = the honest
     * stage text differs from what the notification shows.
     */
    fun decide(
        workActive: Boolean,
        serviceRunning: Boolean,
        textChanged: Boolean
    ): Action = when {
        workActive && !serviceRunning -> Action.START
        workActive && serviceRunning && textChanged ->
            Action.UPDATE
        !workActive && serviceRunning -> Action.STOP
        else -> Action.NONE
    }

    /**
     * Honest notification text: named stage + fixed stage
     * percent only (never a fake smooth percent). Percent
     * is clamped to the stage ladder range.
     */
    fun notificationText(
        stageLabel: String,
        percent: Int
    ): String {
        val label = stageLabel.trim()
            .ifBlank { "Kurir Bos berjalan" }
        val pct = percent.coerceIn(0, 100)
        return if (pct > 0) "$label • $pct%" else label
    }

    /**
     * A run may drive WebViews when work is active even if
     * the activity is physically paused (virtual display,
     * Ambri on the main screen). Physical pause alone must
     * never read as "background, cancel the run" while the
     * foreground service holds the run.
     */
    fun mayDriveWebViews(
        activityResumed: Boolean,
        workActive: Boolean
    ): Boolean = activityResumed || workActive

    /**
     * After the last run ends while physically backgrounded,
     * everything rests. While any work is active, nothing
     * rests the driven profile.
     */
    fun shouldRestAfterRun(
        activityResumed: Boolean,
        workActive: Boolean
    ): Boolean = !activityResumed && !workActive
}
