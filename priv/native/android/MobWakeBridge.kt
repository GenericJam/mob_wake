// mob_wake plugin — Android bridge.
//
// Wires WorkManager (:refresh + :processing triggers, MOB-263) and FCM
// (:push trigger, MOB-264) to the BEAM. This file covers the
// WorkManager side; FCM lands in a follow-up.
//
// Native thunks pattern (mirrors mob_sms's MobSmsBridge):
//
//   * `nativeRegister()`     — external; Zig NIF's on_load calls this
//                              back to cache the jclass + method ids.
//   * `nativeSetDispatcher`  — external; Elixir Registry calls via NIF,
//                              lets native side know where to enif_send
//                              wake events.
//   * `nativeDeliverWake`    — external; called from Kotlin when a
//                              Worker fires, sends {:wake_fired, id}
//                              to the dispatcher pid or queues if not
//                              yet set.
//   * `nativeSchedule`       — Elixir Registry → NIF → JNI to enqueue a
//                              OneTimeWorkRequest / PeriodicWorkRequest.
//
// Coroutine flow when a Worker fires:
//
//   MobWakeWorker.doWork()  (suspend fn)
//     → MobRuntime.ensureStarted + awaitReady  // the process may have no BEAM
//     → MobWakeBridge.awaitBeamDispatch(identifier)
//         → register a CompletableDeferred keyed by identifier
//         → nativeDeliverWake(identifier)  // Zig NIF → BEAM
//         → withTimeoutOrNull { deferred.await() }
//     ← Result.success | Result.failure | Result.retry
//
// The BEAM side eventually calls complete_task/2 NIF, whose Zig thunk
// calls back into MobWakeBridge.completeWork(identifier, success).
// That completes the deferred and the Worker's doWork returns.
package io.mob.wake

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.mob.plugin.MobActivityAware
import io.mob.plugin.MobRuntime
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

object MobWakeBridge : MobActivityAware {

    /**
     * Called by MobPluginBootstrap.handOff right after register(). We
     * grab the Activity's applicationContext so scheduleWork can reach
     * WorkManager.getInstance(context) before any Worker has fired.
     */
    override fun setActivity(activity: Activity) {
        setAppContext(activity.applicationContext)
    }

    // Per-identifier pending work registry. WorkManager gives us "one
    // in flight per identifier" semantics via ExistingWorkPolicy.REPLACE
    // when enqueueing — but if we've somehow ended up with a stale entry
    // we clean up on complete regardless.
    private val pendingWork = ConcurrentHashMap<String, CompletableDeferred<ListenableWorker.Result>>()

    // App context stash — needed for WorkManager.getInstance(context) at
    // schedule time. Set from setActivity, or by the Worker / FCM service
    // that fired. In a process that some other plugin's background entry
    // point started (no activity, and not ours), MobRuntime has it.
    @Volatile private var appContext: Context? = null

    fun setAppContext(ctx: Context) {
        appContext = ctx.applicationContext
    }

    private fun context(): Context? = appContext ?: MobRuntime.context

    /**
     * Starts the app's runtime if this process has none and waits until the
     * app's on_start/0 has returned, at most timeoutMs. Android may start the
     * process for a Worker or an FCM message alone, after reclaiming the
     * app's: nothing has loaded the native library or started the BEAM then,
     * and a native call throws UnsatisfiedLinkError (MOB-638, mob#315).
     * Waiting for on_start/0 means a handler it registers
     * (Mob.Wake.register/3) exists when the wake arrives. Blocks; call it off
     * the main thread. timeoutMs covers both the setup ensureStarted does on
     * this thread (loading the library, registering the plugins) and the
     * wait. False when the app didn't get there in time, at once when its
     * start failed in this process.
     */
    @JvmStatic
    fun startRuntime(context: Context, timeoutMs: Long): Boolean {
        setAppContext(context)
        val started = SystemClock.elapsedRealtime()
        MobRuntime.ensureStarted(context)
        val ready = MobRuntime.awaitReady(maxOf(0L, timeoutMs - (SystemClock.elapsedRealtime() - started)))
        val waited = SystemClock.elapsedRealtime() - started
        if (ready) Log.i(TAG, "app ready after ${waited} ms") else Log.w(TAG, "app not ready after ${waited} ms")
        return ready
    }

    /**
     * Called by mob's generated MobPluginBootstrap.registerAll(activity)
     * before setContent renders. This is where the JNI method-id cache
     * is populated. Safe to call multiple times (nativeRegister just
     * rebuilds the cache).
     */
    @JvmStatic
    fun register() {
        nativeRegister()
    }

    @JvmStatic external fun nativeRegister()
    // NIF → JNI thunks the Zig side exports.
    @JvmStatic external fun nativeDeliverWake(identifier: String)
    @JvmStatic external fun nativeDeliverPush(identifier: String, pushId: String, payloadJson: String)
    @JvmStatic external fun nativeDeliverFcmToken(token: String)

    /** MobWakeFcmService.onMessageReceived reaches here. Fire-and-forget. */
    @JvmStatic
    fun onPushFired(identifier: String, payloadJson: String) {
        // Native side generates its own push_id (matches the iOS shape
        // where multiple in-flight pushes for one identifier are
        // supported). FCM has no completion callback so complete_push
        // is a no-op on Android, but we keep the shape so the Elixir
        // Registry can handle both platforms uniformly.
        nativeDeliverPush(identifier, java.util.UUID.randomUUID().toString(), payloadJson)
    }

    /** MobWakeFcmService.onNewToken reaches here. */
    @JvmStatic
    fun onFcmTokenRefresh(token: String) {
        nativeDeliverFcmToken(token)
    }

    /**
     * Called from the Zig NIF's platform_signal thunk. Returns two flags:
     *
     *   * `batteryOptimized` — true if the app is subject to Android's
     *     battery-optimization list (i.e. OS may throttle background
     *     work aggressively). false when the user has whitelisted us via
     *     Settings → Battery → Battery Optimization → not-optimized.
     *   * `hasContext` — false when the bridge hasn't been given an app
     *     context yet; the query can't run in that state.
     *
     * Returns a packed int: bit 0 = batteryOptimized, bit 1 = hasContext.
     * Int (not Long) because mob's Zig JNI wrapper doesn't expose
     * CallStaticLongMethod today; two flag bits fit easily in 32 bits.
     */
    @JvmStatic
    fun platformSignal(): Int {
        val ctx = context() ?: return 0  // hasContext=false, everything else 0
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            ?: return 0b10  // hasContext=true, batteryOptimized=false (unknown)
        val optimized = if (android.os.Build.VERSION.SDK_INT >= 23) {
            !pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } else {
            false
        }
        var bits = 0b10  // hasContext
        if (optimized) bits = bits or 0b01
        return bits
    }

    /**
     * Called by MobWakeWorker, once the app is ready, to hand control to BEAM
     * and await the result for at most timeoutMs. handlerMs is what the
     * handler may take (Elixir's timeout for the trigger).
     */
    suspend fun awaitBeamDispatch(identifier: String, timeoutMs: Long, handlerMs: Long): ListenableWorker.Result {
        val deferred = CompletableDeferred<ListenableWorker.Result>()

        // One dispatch per identifier at a time: completeWork is keyed by
        // identifier. A Worker that fires while another dispatches the same
        // identifier (a schedule made during a handler, with little or no
        // delay) waits for that one to finish and then delivers, inside its
        // own budget, rather than going into WorkManager's exponential
        // backoff. putIfAbsent never overwrites an in-flight deferred.
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val prior = pendingWork.putIfAbsent(identifier, deferred) ?: break
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0 || withTimeoutOrNull(left) { prior.await() } == null) {
                return ListenableWorker.Result.retry()
            }
            // The wait spent this Worker's budget: with less left than the
            // handler may take (plus slack for Elixir to report a timed-out
            // handler), its result could arrive after the budget and be
            // recorded as a failure. Let WorkManager run it again instead.
            if (deadline - SystemClock.elapsedRealtime() < handlerMs + REPORT_SLACK_MS) {
                return ListenableWorker.Result.retry()
            }
        }

        // Ship to BEAM. The Zig thunk either enif_sends immediately or
        // queues for BEAM to drain at boot; either way the deferred
        // sits and waits until complete_task fires.
        nativeDeliverWake(identifier)

        return try {
            withTimeoutOrNull(maxOf(0L, deadline - SystemClock.elapsedRealtime())) { deferred.await() }
                ?: ListenableWorker.Result.failure()
        } finally {
            // Clean up under try/finally so a WorkManager stop (a
            // battery-optimization kill, a constraint lost, or coroutine
            // cancellation for any other reason; schedules never cancel a
            // running Worker) doesn't LEAK the deferred in pendingWork.
            // A leaked entry causes every subsequent Worker for the
            // same identifier to hit putIfAbsent's collision branch
            // and return Result.retry() forever. Physical device caught
            // this: MOB-268 verification on Moto G Power 2021 saw
            // "WM-WorkerWrapper: Worker result RETRY" after a
            // scheduling churn had left stale entries.
            //
            // remove(key, expectedValue) is the atomic compare-and-remove
            // — completeWork may already have removed it, in which case
            // this is a no-op.
            pendingWork.remove(identifier, deferred)
            // A Worker waiting on this dispatch (see the loop above) wakes now
            // rather than at its timeout; a no-op when Elixir completed it.
            deferred.complete(ListenableWorker.Result.failure())
        }
    }

    /** Called from Zig NIF's complete_task thunk. */
    @JvmStatic
    fun completeWork(identifier: String, success: Boolean) {
        val deferred = pendingWork.remove(identifier) ?: return
        deferred.complete(
            if (success) ListenableWorker.Result.success() else ListenableWorker.Result.failure()
        )
    }

    /** Called from Zig NIF's complete_task thunk when Elixir returned {:error, :retry}. */
    @JvmStatic
    fun retryWork(identifier: String) {
        val deferred = pendingWork.remove(identifier) ?: return
        deferred.complete(ListenableWorker.Result.retry())
    }

    // Schedule generations (MOB-638). A schedule must supersede the
    // identifier's pending wake but never cancel a Worker that has fired: one
    // cancelled before it delivers loses the wake (the app's on_start/0, which
    // now runs in the process a Worker started, schedules its wakes), one
    // cancelled after can't report its handler's result.
    //
    // Each schedule reserves the identifier's next generation (a counter,
    // committed first and never reused, so no two requests share a work
    // name), enqueues its request as unique work "<identifier>#<generation>"
    // carrying the generation, and only once WorkManager has stored it
    // commits that generation as the identifier's latest. Then it cancels the
    // previous latest's work unless a Worker for it is running in this
    // process, plus the plain "<identifier>" earlier mob_wake releases used.
    // A Worker that fires checks its generation against the stored latest
    // and, when a newer schedule exists, finishes with success without
    // delivering: the newer schedule supersedes it.
    //
    // Invariants, at every point the process can die:
    //   * When scheduleWork returns true the request is in WorkManager's
    //     store and its generation is the stored latest; nothing acknowledged
    //     waits in memory.
    //   * The latest only ever names stored work, so a failed or interrupted
    //     schedule leaves the previous one deliverable. The worst a failure
    //     between the enqueue and the latest's commit can cause is a
    //     duplicate delivery (both generations count as current).
    //   * No schedule replaces or cancels a running Worker.
    //   * Once the latest's Worker fires, older work still pending (a cancel
    //     lost to process death, a Worker that died mid-run and is rerun after
    //     a newer schedule) is stale when it fires and doesn't deliver.
    // Delivery is at least once: a Worker that dies mid-handler is rerun and
    // delivers again when no newer schedule exists.
    private val scheduleLock = Any()
    private val runningWork = HashSet<String>() // unique-work names, this process
    private const val PREFS = "mob_wake"

    /** Unique-work name of identifier's generation; identifiers contain no '#'. */
    internal fun workName(identifier: String, generation: Long) = "$identifier#$generation"

    /** Whether a Worker of generation is superseded, given the stored latest. */
    internal fun isStale(generation: Long, latest: Long) = generation < latest

    private fun latestKey(identifier: String) = "latest:$identifier"
    private fun reservedKey(identifier: String) = "reserved:$identifier"

    private fun latestGeneration(ctx: Context, identifier: String): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(latestKey(identifier), 0L)

    /** MobWakeWorker, when it fires. False: superseded, finish without delivering. */
    fun workerStarted(ctx: Context, identifier: String, workName: String, generation: Long): Boolean {
        synchronized(scheduleLock) {
            if (isStale(generation, latestGeneration(ctx, identifier))) return false
            runningWork.add(workName)
            return true
        }
    }

    fun workerFinished(workName: String) {
        synchronized(scheduleLock) { runningWork.remove(workName) }
    }

    /**
     * Enqueue a wake with WorkManager. Called from Zig NIF's schedule
     * thunk (which is what Elixir's `Mob.Wake.schedule/2` reaches).
     *
     * @param identifier the mob_wake task identifier. Re-enqueueing
     *   replaces the prior pending wake (Elixir's schedule/2 supersedes a
     *   prior pending) without cancelling a running Worker: see the schedule
     *   generations above.
     * @param trigger `"refresh"` or `"processing"`. `"push"` should have
     *   been rejected earlier; if it slips through we return false.
     * @param earliestDelayMs delay before eligibility (0 = ASAP).
     * @param requiresCharging honored on :processing only, ignored on
     *   :refresh (WorkManager itself would accept it but it clashes
     *   with the :refresh semantic of "when the user might open the app").
     * @param requiresUnmetered same as above.
     */
    @JvmStatic
    fun scheduleWork(
        identifier: String,
        trigger: String,
        earliestDelayMs: Long,
        requiresCharging: Boolean,
        requiresUnmetered: Boolean
    ): Boolean {
        val ctx = context() ?: return false
        if (trigger == "push") return false
        if (trigger != "refresh" && trigger != "processing") return false

        val builder = OneTimeWorkRequestBuilder<MobWakeWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)

        if (earliestDelayMs > 0) {
            builder.setInitialDelay(earliestDelayMs, TimeUnit.MILLISECONDS)
        }

        if (trigger == "processing") {
            val constraints = Constraints.Builder()
                .setRequiresCharging(requiresCharging)
                .setRequiredNetworkType(if (requiresUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            builder.setConstraints(constraints)
        }

        // Under scheduleLock, so generations, enqueues and Workers starting
        // are ordered. Every step is awaited or its commit checked, so Elixir
        // hears :ok only for a stored schedule (the schedule NIF runs on a
        // dirty IO scheduler for these waits). The cancels are best effort:
        // older work that survives one is stale when it fires.
        return try {
            synchronized(scheduleLock) {
                val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val previous = prefs.getLong(latestKey(identifier), 0L)
                val generation = prefs.getLong(reservedKey(identifier), previous) + 1
                if (!prefs.edit().putLong(reservedKey(identifier), generation).commit()) {
                    Log.w(TAG, "schedule $identifier failed: could not reserve a generation")
                    return false
                }
                val input = Data.Builder()
                    .putString(KEY_IDENTIFIER, identifier)
                    .putLong(KEY_GENERATION, generation)
                    .putString(KEY_TRIGGER, trigger)
                    .build()
                val wm = WorkManager.getInstance(ctx)
                wm.enqueueUniqueWork(
                    workName(identifier, generation),
                    ExistingWorkPolicy.REPLACE,
                    builder.setInputData(input).build()
                ).result.get()
                if (!prefs.edit().putLong(latestKey(identifier), generation).commit()) {
                    // Stored but not the latest: it and the previous one both
                    // deliver. A duplicate, which at-least-once allows.
                    Log.w(TAG, "schedule $identifier: stored, but could not record it as the latest")
                    return false
                }
                listOf(workName(identifier, previous), identifier)
                    .filter { it !in runningWork }
                    .forEach { wm.cancelUniqueWork(it) }
            }
            true
        } catch (e: java.util.concurrent.ExecutionException) {
            Log.w(TAG, "schedule $identifier failed: ${e.cause}")
            false
        } catch (e: IllegalStateException) {
            // WorkManager.getInstance before WorkManager can initialise.
            Log.w(TAG, "schedule $identifier failed: $e")
            false
        }
    }

    const val KEY_IDENTIFIER = "mob_wake_identifier"
    // The schedule generation a request carries; absent (0) in work an
    // earlier mob_wake enqueued.
    const val KEY_GENERATION = "mob_wake_generation"
    const val KEY_TRIGGER = "mob_wake_trigger"

    /**
     * How long a trigger's handler may run: Mob.Wake's default Elixir
     * timeouts (refresh 25 s, processing 240 s). An app that raises them in
     * `config :mob_wake, :timeouts` isn't seen here (MOB-642). Work from an
     * earlier mob_wake carries no trigger and gets the longer one.
     */
    fun handlerBudgetMs(trigger: String?): Long = if (trigger == "refresh") 25_000L else 240_000L

    private const val REPORT_SLACK_MS = 5_000L

    // Server-side FCM data-message convention: the identifier lives under
    // this data-map key. Mirrors iOS's userInfo["mob_wake_id"].
    const val KEY_FCM_ID = "mob_wake_id"

    private const val TAG = "MobWake"
}

// mob_wake plugin — WorkManager Worker (MOB-263).
//
// WorkManager's default WorkerFactory constructs this via the standard
// (Context, WorkerParameters) constructor, so no custom
// Configuration.Provider on the host Application is required. Public
// constructor is mandatory — WorkManager reflects.
//
// doWork reads the identifier from inputData (put there by
// MobWakeBridge.scheduleWork), starts the app's runtime if the process
// has none (WorkManager may have started the process for this job alone),
// hands off to the bridge's coroutine, and returns the bridge's result
// verbatim.
class MobWakeWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): ListenableWorker.Result {
        val identifier = inputData.getString(MobWakeBridge.KEY_IDENTIFIER)
            ?: return ListenableWorker.Result.failure()

        // Work an earlier mob_wake enqueued carries no generation (0) and
        // used the identifier as its unique name.
        val generation = inputData.getLong(MobWakeBridge.KEY_GENERATION, 0L)
        val name = if (generation > 0) MobWakeBridge.workName(identifier, generation) else identifier

        val started = SystemClock.elapsedRealtime()
        // Fired: from here on no schedule cancels this Worker. A newer
        // schedule made before it fired supersedes it instead; see
        // MobWakeBridge's schedule generations.
        if (!MobWakeBridge.workerStarted(applicationContext, identifier, name, generation)) {
            Log.i("MobWake", "worker $name superseded by a newer schedule, not delivering")
            return ListenableWorker.Result.success()
        }
        Log.i("MobWake", "worker $name fired, attempt $runAttemptCount")
        try {
            val ready = withContext(Dispatchers.IO) {
                MobWakeBridge.startRuntime(applicationContext, READY_TIMEOUT_MS)
            }
            // The app didn't start in time, or its start failed in this process
            // (awaitReady answers at once then): nothing ran, so let WorkManager
            // try again with backoff rather than report a failed run.
            if (!ready) return ListenableWorker.Result.retry()

            val remaining = BUDGET_MS - (SystemClock.elapsedRealtime() - started)
            val handlerMs = MobWakeBridge.handlerBudgetMs(inputData.getString(MobWakeBridge.KEY_TRIGGER))
            return MobWakeBridge.awaitBeamDispatch(identifier, remaining, handlerMs)
        } finally {
            MobWakeBridge.workerFinished(name)
        }
    }

    private companion object {
        // A bit under WorkManager's 10-minute limit for one Worker, so we
        // surface a timeout before WorkManager stops us and mis-attributes
        // it. The app's start counts against it.
        const val BUDGET_MS = 9L * 60L * 1000L

        // A cold start takes seconds; the first one after an install or an
        // update also unpacks the OTP runtime.
        const val READY_TIMEOUT_MS = 2L * 60L * 1000L
    }
}

// mob_wake plugin — FCM data-message receiver (MOB-264).
//
// FCM delivers data-only messages via FirebaseMessagingService.onMessageReceived,
// which runs on a worker thread with a ~10s wall-clock budget before
// Android may kill the service. mob_wake convention: the message's
// data map MUST contain a mob_wake_id key naming the identifier;
// missing key = dropped.
//
// AndroidManifest.xml (host app, until MOB-265 codegen writes this):
//
//   <service
//     android:name="io.mob.wake.MobWakeFcmService"
//     android:exported="false">
//     <intent-filter>
//       <action android:name="com.google.firebase.MESSAGING_EVENT" />
//     </intent-filter>
//   </service>
//
// FCM may start the process for the message alone; both callbacks run on a
// background thread, so they start the app's runtime and wait for it there,
// inside FCM's budget. A message that arrives before the app is ready is
// dropped, as one that arrives before the dispatcher is set always was.
class MobWakeFcmService : FirebaseMessagingService() {

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val identifier = data[MobWakeBridge.KEY_FCM_ID]
        if (identifier.isNullOrEmpty()) return

        val payloadJson = JSONObject(data as Map<String, Any>).toString()
        if (!MobWakeBridge.startRuntime(applicationContext, READY_TIMEOUT_MS)) return
        MobWakeBridge.onPushFired(identifier, payloadJson)
    }

    override fun onNewToken(token: String) {
        if (!MobWakeBridge.startRuntime(applicationContext, READY_TIMEOUT_MS)) return
        MobWakeBridge.onFcmTokenRefresh(token)
    }

    private companion object {
        // FCM gives onMessageReceived about 10 s before Android may stop it.
        const val READY_TIMEOUT_MS = 8_000L
    }
}
