package com.ayaf.personalassistant.memory

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.ayaf.personalassistant.agent.TaskAction
import com.ayaf.personalassistant.agent.runAutonomousTick
import com.ayaf.personalassistant.agent.runHeartbeat
import com.ayaf.personalassistant.agent.showProactiveMessage
import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.data.goals.TaskStateStore
import com.ayaf.personalassistant.network.ProactiveConfig
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import java.time.ZonedDateTime
import java.time.Duration
import com.ayaf.personalassistant.ui.chat.ChatBubble
import com.ayaf.personalassistant.voice.VoiceAssistantOverlayService

internal fun quietDelay(now: ZonedDateTime, enabled: Boolean): Long {
    if (!enabled || now.hour in 7..22) return 0L
    val morning = now.toLocalDate().plusDays(if (now.hour >= 23) 1L else 0L)
        .atTime(7, 0).atZone(now.zone)
    return Duration.between(now, morning).toMillis().coerceAtLeast(0)
}

internal fun failureDelaySeconds(failures: Int) = minOf(7200, 300 shl failures.coerceIn(0, 5))

/** Timed reminders run locally, even offline. Android can defer delivery in Doze. */
class CheckInJob : JobService() {
    private var work: Job? = null

    companion object {
        private const val ID = 701
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val scheduling = Any()
        private val running = AtomicBoolean()

        fun refresh(context: Context) {
            val app = context.applicationContext
            scope.launch {
                synchronized(scheduling) {
                    val scheduler = app.getSystemService(JobScheduler::class.java)
                    val prefs = app.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                    val (key, _) = ProactiveConfig.resolve(prefs)
                    if (!prefs.getBoolean("memory_proactive", true)) {
                        scheduler.cancel(ID)
                        return@synchronized
                    }
                    if (running.get()) return@synchronized
                    val delay = try {
                        val plan = DeviceAssistant.plan(false)
                        val timer = plan.optLong("timer_delay", Long.MAX_VALUE)
                        if (!key.isConfigured() && timer == Long.MAX_VALUE) {
                            scheduler.cancel(ID)
                            return@synchronized
                        }
                        val quiet = quietDelay(ZonedDateTime.now(), prefs.getBoolean("quiet_nights", true))
                        val review = if (key.isConfigured()) maxOf(plan.getLong("delay"), quiet) else Long.MAX_VALUE
                        minOf(timer, review).coerceAtLeast(15_000)
                    } catch (_: Exception) { 300_000L }
                    try {
                        val info = JobInfo.Builder(ID, ComponentName(app, CheckInJob::class.java))
                            .setPersisted(true)
                            .setMinimumLatency(delay)
                            .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                            .build()
                        if (scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS)
                            Log.w("CheckInJob", "Scheduling deferred")
                    } catch (_: IllegalStateException) {
                        Log.w("CheckInJob", "Scheduler limit reached")
                    }
                }
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        if (!running.compareAndSet(false, true)) return false
        work = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                checkDue()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                retry = true
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    val finished = work?.isActive == true
                    if (finished) jobFinished(params, retry)
                    running.set(false)
                    if (finished && !retry) refresh(applicationContext)
                }
            }
        }
        work?.start()
        return true
    }

    private suspend fun checkDue() {
        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val (key, model) = ProactiveConfig.resolve(prefs)
        if (!prefs.getBoolean("memory_proactive", true)) return
        fun quiet() = quietDelay(ZonedDateTime.now(), prefs.getBoolean("quiet_nights", true)) > 0
        val peek = DeviceAssistant.plan(false)
        val timed = peek.optLong("timer_delay", Long.MAX_VALUE) == 0L
        if (!timed && (quiet() || !key.isConfigured())) return
        val plan = DeviceAssistant.plan(true)
        if (!plan.getBoolean("ready")) {
            val now = System.currentTimeMillis()
            if (prefs.getBoolean("memory_maintenance", false) &&
                now - prefs.getLong("last_device_cleanup", 0) >= 86_400_000L
            ) {
                DeviceAssistant.maintain(key, model)
                prefs.edit().putLong("last_device_cleanup", now).apply()
            }
            return
        }
        val scheduled = plan.optString("reason") == "scheduled"
        fun busy() = DeviceAssistant.chatInProgress() || VoiceAssistantOverlayService.isRunning
        if (!scheduled && (busy() || quiet() || !key.isConfigured())) return
        val goal = plan.getString("goal").ifEmpty {
            val eligible = plan.optString("eligible").ifEmpty { return }
            if (!runHeartbeat(this, key, model, eligible).shouldTick) return
            plan.put("goal", eligible)
            eligible
        }
        currentCoroutineContext().ensureActive()
        val state = TaskStateStore.getFullState(this, goal)
        if (state.has("error") || state.optJSONObject("goal")?.optString("status") != "active") return
        state.put("focus", plan)
        val session = ChatSessionManager.getOrCreateActiveSession(this) ?: return
        val activeJob = currentCoroutineContext().job
        fun deliver(message: String): Boolean {
            if (!activeJob.isActive || !prefs.getBoolean("memory_proactive", true)) return false
            if (!scheduled && (quiet() || busy() || ChatSessionManager.getActiveSessionId(this) != session.id)) return false
            // Revalidate the revision, dependencies and pause state after model latency.
            val receipt = DeviceAssistant.request("POST", "/device/outreach", plan.toString())
            if (!receipt.getBoolean("accepted")) return false
            val target = if (plan.has("task_id")) {
                TaskAction(goal, plan.getString("task_id"), receipt.getLong("revision"))
            } else null
            showProactiveMessage(message, goal, target, fromScheduler = true)
            return true
        }
        if (scheduled) {
            val message = "Reminder — " + plan.getString("title")
            if (deliver(message)) {
                ChatSessionManager.appendMessages(this, session.id, listOf(ChatBubble("assistant", message)))
            }
            return
        }
        val result = runAutonomousTick(
            this, state.toString(), key, model, sessionId = session.id,
            onChunk = {}, onMessage = ::deliver
        )
        currentCoroutineContext().ensureActive()
        val failuresKey = "review_failures_$goal"
        if (result.success) {
            prefs.edit().remove(failuresKey).apply()
            TaskStateStore.reportNextWake(this, goal, result.nextWakeSeconds.coerceAtLeast(600))
        } else if (result.error != "Check-in superseded") {
            val failures = prefs.getInt(failuresKey, 0).coerceIn(0, 5)
            prefs.edit().putInt(failuresKey, failures + 1).apply()
            TaskStateStore.reportNextWake(this, goal, failureDelaySeconds(failures))
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}
