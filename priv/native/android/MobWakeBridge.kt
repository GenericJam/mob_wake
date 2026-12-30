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
import androidx.work.OneTimeWorkRequest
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
     * and await the result for at most timeoutMs.
     */
    suspend fun awaitBeamDispatch(identifier: String, timeoutMs: Long): ListenableWorker.Result {
        val deferred = CompletableDeferred<ListenableWorker.Result>()

        // putIfAbsent so a concurrent Worker for the same identifier
        // can't overwrite an in-flight deferred. WorkManager's
        // ExistingWorkPolicy.REPLACE normally prevents this — but
        // during a replace, the outgoing Worker's doWork may still be
        // running while the incoming one starts. Losing the outgoing
        // deferred would leak it to the 9-minute timeout without ever
        // being completed by Elixir.
        val prior = pendingWork.putIfAbsent(identifier, deferred)
        if (prior != null) {
            // Existing dispatch in flight for this identifier. Tell
            // WorkManager to retry us — by then the prior one should
            // have completed and released the slot.
            return ListenableWorker.Result.retry()
        }

        // Ship to BEAM. The Zig thunk either enif_sends immediately or
        // queues for BEAM to drain at boot; either way the deferred
        // sits and waits until complete_task fires.
        nativeDeliverWake(identifier)

        var result: ListenableWorker.Result? = null
        return try {
            result = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: ListenableWorker.Result.failure()
            result
        } finally {
            // The handler has finished (or the Worker gave up): a schedule held
            // since the Worker fired can go now. After a success it runs after
            // this Worker rather than cancelling it; see releaseSchedules.
            releaseSchedules(identifier, afterSuccess = result is ListenableWorker.Result.Success)
            // Clean up under try/finally so a WorkManager cancellation
            // (ExistingWorkPolicy.REPLACE by a later schedule call,
            // battery-optimization kill, or coroutine cancellation for
            // any other reason) doesn't LEAK the deferred in pendingWork.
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

    // Identifiers whose Worker is running: from when it fires until its
    // handler has finished. Enqueueing the identifier with REPLACE then would
    // cancel that Worker: before delivery when the app's on_start/0 schedules
    // its wakes (a Worker that started the process, MOB-638), or under a
    // handler that schedules its own next run, whose result could then no
    // longer reach WorkManager. A schedule for such an identifier is held
    // (the latest one wins) and enqueued when the Worker is done.
    // holdLock also orders every enqueue, so a held request released late
    // can't supersede a newer schedule.
    private val holdLock = Any()
    private val holding = HashSet<String>()
    private val heldRequests = HashMap<String, OneTimeWorkRequest>()

    /** MobWakeWorker, when it fires: hold schedules for identifier until releaseSchedules. */
    fun holdSchedules(identifier: String) {
        synchronized(holdLock) { holding.add(identifier) }
    }

    /**
     * The Worker is done with identifier: enqueue what was held. After a
     * success the request is appended to this Worker's unique work, so it
     * starts once this one finishes instead of cancelling it; otherwise it
     * replaces this one (a retry or failure is superseded by the new schedule).
     */
    fun releaseSchedules(identifier: String, afterSuccess: Boolean) {
        synchronized(holdLock) {
            holding.remove(identifier)
            val held = heldRequests.remove(identifier) ?: return
            val ctx = context() ?: return
            val policy = if (afterSuccess) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
            WorkManager.getInstance(ctx).enqueueUniqueWork(identifier, policy, held)
        }
    }

    /**
     * Enqueue a wake with WorkManager. Called from Zig NIF's schedule
     * thunk (which is what Elixir's `Mob.Wake.schedule/2` reaches).
     *
     * @param identifier the mob_wake task identifier — also used as the
     *   unique work name so re-enqueue REPLACES the prior one (matches
     *   Elixir's semantics where schedule/2 supersedes a prior pending).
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

        val input = Data.Builder().putString(KEY_IDENTIFIER, identifier).build()

        val builder = OneTimeWorkRequestBuilder<MobWakeWorker>()
            .setInputData(input)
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

        val request = builder.build()
        synchronized(holdLock) {
            if (identifier in holding) {
                heldRequests[identifier] = request
            } else {
                WorkManager.getInstance(ctx).enqueueUniqueWork(identifier, ExistingWorkPolicy.REPLACE, request)
            }
        }
        return true
    }

    const val KEY_IDENTIFIER = "mob_wake_identifier"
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

        val started = SystemClock.elapsedRealtime()
        MobWakeBridge.holdSchedules(identifier)
        try {
            val ready = withContext(Dispatchers.IO) {
                MobWakeBridge.startRuntime(applicationContext, READY_TIMEOUT_MS)
            }
            // The app didn't start in time, or its start failed in this process
            // (awaitReady answers at once then): nothing ran, so let WorkManager
            // try again with backoff rather than report a failed run.
            if (!ready) return ListenableWorker.Result.retry()

            val remaining = BUDGET_MS - (SystemClock.elapsedRealtime() - started)
            return MobWakeBridge.awaitBeamDispatch(identifier, remaining)
        } finally {
            // A no-op after awaitBeamDispatch released them; here for the
            // paths that never reach it (not ready, a cancelled start).
            MobWakeBridge.releaseSchedules(identifier, afterSuccess = false)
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
