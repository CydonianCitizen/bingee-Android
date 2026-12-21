package com.cydoniancitizen.bingee.domain.background

import java.time.Duration

interface BackgroundWorkScheduler {
    fun ensureCalendarRefresh()

    fun reconcileNotificationWork(enabled: Boolean)

    fun enqueueImmediateNotificationEvaluation()

    fun enqueueMetadataBackfill(initialDelay: Duration = Duration.ZERO, replace: Boolean = false) {}

    fun appendNextMetadataBackfill(initialDelay: Duration = Duration.ZERO) {}

    fun cancelTransientBackgroundWork() {}
}
