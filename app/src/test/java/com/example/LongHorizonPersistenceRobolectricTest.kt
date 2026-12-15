package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.LavaMemoryStore
import com.example.data.LavaPreferencesRepository
import com.example.execution.LavaTimeScheduler
import com.example.execution.ScheduledTaskStatus
import com.example.execution.ScheduledTimeTask
import com.example.execution.TimeWaitMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric persistence & restart-recovery verification for:
 * - Independent Normal Execution Interval & Waiting Operation Interval DataStore persistence
 * - Durable ScheduledTimeTask persistence, startup recovery, and duplicate-trigger suppression
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LongHorizonPersistenceRobolectricTest {

    @Test
    fun preferencesRepository_persistsNormalAndWaitingIntervalsIndependently() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = LavaPreferencesRepository(context)

        // Defaults
        val initial = repo1.preferencesFlow.first()
        assertEquals(2000L, initial.screenIntervalMs)
        assertEquals(5000L, initial.waitingOperationIntervalMs)

        // Update Waiting Operation Interval only -> Normal interval must stay untouched
        repo1.setWaitingOperationIntervalMs(10_000L)
        val afterWaitChange = repo1.preferencesFlow.first()
        assertEquals(2000L, afterWaitChange.screenIntervalMs)
        assertEquals(10_000L, afterWaitChange.waitingOperationIntervalMs)

        // Update Normal Execution Interval to 1s -> Waiting interval must stay 10s
        repo1.setScreenIntervalMs(1000L)
        val repo2 = LavaPreferencesRepository(context)
        val reloaded = repo2.preferencesFlow.first()
        assertEquals(1000L, reloaded.screenIntervalMs)
        assertEquals(10_000L, reloaded.waitingOperationIntervalMs)
    }

    @Test
    fun timeScheduler_persistsScheduledTasks_recoversOnStartup_andSuppressesDuplicates() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val memoryStore = LavaMemoryStore.getInstance(context)
        var fakeNow = 2_000_000L
        val scheduler = LavaTimeScheduler(context, memoryStore, nowProvider = { fakeNow })

        val dueTask = ScheduledTimeTask(
            id = "sched_due_restart_01",
            originalCommand = "Wait for one minute and then tell me",
            label = "1-minute reminder",
            mode = TimeWaitMode.RELATIVE_DURATION,
            targetEpochMs = fakeNow - 500L, // Already due when app restarts
            createdAtMs = fakeNow - 60_500L,
            durationMs = 60_000L,
            isReminderOnly = true,
            reminderMessage = "Your 1 minute timer has finished.",
            status = ScheduledTaskStatus.PENDING,
        )
        memoryStore.saveScheduledTimeTask(dueTask)

        val storedBefore = memoryStore.getScheduledTimeTask(dueTask.id)
        assertNotNull(storedBefore)
        assertEquals(ScheduledTaskStatus.PENDING, storedBefore!!.status)

        val triggered = mutableListOf<String>()
        scheduler.recoverPendingTasksOnStartup { task -> triggered.add(task.id) }
        assertEquals(listOf(dueTask.id), triggered)

        // Duplicate fire attempt (e.g. from AlarmManager + active coroutine race) MUST be suppressed
        val secondAttempt = scheduler.fireOnceIfPending(dueTask.id) { task -> triggered.add(task.id) }
        assertFalse("Duplicate trigger must be suppressed", secondAttempt)
        assertEquals(1, triggered.size)

        val storedAfter = memoryStore.getScheduledTimeTask(dueTask.id)
        assertEquals(ScheduledTaskStatus.TRIGGERED, storedAfter?.status)
        assertTrue(memoryStore.loadPendingScheduledTimeTasks().none { it.id == dueTask.id })
    }
}
