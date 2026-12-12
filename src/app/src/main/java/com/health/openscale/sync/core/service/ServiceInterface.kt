/*
 *  Copyright (C) 2025  olie.xdev <olie.xdev@googlemail.com>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>
 *
 */
package com.health.openscale.sync.core.service

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.health.openscale.sync.core.model.OpenScaleViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import androidx.core.content.edit
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.health.openscale.sync.R
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.datatypes.OpenScaleUser
import com.health.openscale.sync.core.model.SyncDirection
import com.health.openscale.sync.core.model.ViewModelInterface
import com.health.openscale.sync.core.provider.OpenScaleDataProvider
import com.health.openscale.sync.core.provider.OpenScaleProvider
import com.health.openscale.sync.gui.components.PendingQueueCard
import com.health.openscale.sync.gui.components.SyncActionButtons
import com.health.openscale.sync.gui.components.SyncErrorBanner
import timber.log.Timber
import java.time.Instant
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

// One lock per backend name, shared across all ServiceInterface instances in this process
// (SyncService real-time, PeriodicSyncWorker, MainActivity manual sync) so every export-ledger
// read-modify-write is atomic regardless of which component performs it.
private val ledgerLocks = ConcurrentHashMap<String, Any>()

sealed class SyncResult<out T> {
    data class Success<T>(val data: T) : SyncResult<T>()
    data class Failure(val errorType: ErrorType, val message: String? = null, val cause: Throwable? = null) : SyncResult<Nothing>()

    enum class ErrorType {
        PERMISSION_DENIED,
        API_ERROR,
        INVALID_DATA,
        UNKNOWN_ERROR
    }
}

/**
 * One measurement to import INTO openScale from an external source (Phase 4 inbound).
 * [weightKg] is mandatory; [fatPct]/[waterPct]/[musclePct] are convenience fields written via the
 * provider's fixed columns. [valuesJson] (optional) carries an arbitrary generic value set
 * (all types incl. custom) for future-flexible sources, written via the generic provider insert.
 */
data class InboundMeasurement(
    val timeMs: Long,
    val weightKg: Float,
    val fatPct: Float? = null,
    val waterPct: Float? = null,
    val musclePct: Float? = null,
    val valuesJson: String? = null,
    // Optional per-item target user (multi-user sources like MQTT carry it per message); when null
    // the pipeline writes to the userId passed to runInbound (single-user sources).
    val userId: Int? = null
)

/**
 * What a [ServiceInterface.runInbound] run actually wrote into openScale: measurements it did not
 * have before, and existing ones whose values openScale really changed. Both are confirmed against
 * openScale rather than counted optimistically per attempt.
 */
data class InboundStats(
    val imported: Int = 0,
    val updated: Int = 0
) {
    val total: Int get() = imported + updated

    operator fun plus(o: InboundStats) = InboundStats(imported + o.imported, updated + o.updated)
}

/** What a manual sync did in both directions: [exported] to the backend, [imported] from it. */
data class FullSyncStats(
    val exported: ReconcileStats = ReconcileStats(),
    val imported: InboundStats = InboundStats()
) {
    operator fun plus(o: FullSyncStats) = FullSyncStats(exported + o.exported, imported + o.imported)
}

/**
 * Result of a bulk apply ([ServiceInterface.insertAll]/[ServiceInterface.updateAll]): which measurements were
 * actually applied (so reconcile can update the ledger per item) plus the failure, if any. The
 * default per-item loop fills [succeeded] precisely; a batch override reports all-or-nothing.
 */
data class BulkResult(
    val succeeded: List<OpenScaleMeasurement>,
    val failure: SyncResult.Failure? = null,
    val skipped: List<OpenScaleMeasurement> = emptyList()
)

/**
 * What a [ServiceInterface.reconcile] run actually did. The counters are the ops the backend
 * acknowledged — for push-only backends (MQTT/InfluxDB/Webhook) that is a transport/server ack, not
 * proof the receiver stored anything; no push protocol can give us more. It is however exactly the
 * same signal the export ledger is written on, so anything counted here is also something reconcile
 * will not send again. [unchanged] are measurements the ledger already covered.
 */
data class ReconcileStats(
    val inserted: Int = 0,
    val updated: Int = 0,
    val moved: Int = 0,
    val deleted: Int = 0,
    val unchanged: Int = 0,
    val skipped: Int = 0
) {
    /** Total ops that went over the wire and were acknowledged. */
    val sent: Int get() = inserted + updated + moved + deleted

    operator fun plus(o: ReconcileStats) = ReconcileStats(
        inserted + o.inserted, updated + o.updated, moved + o.moved,
        deleted + o.deleted, unchanged + o.unchanged, skipped + o.skipped
    )
}

/**
 * A single queued/dispatched operation (insert/update/delete/clear). Carries everything needed to
 * replay it after a failure; the generic value set is the single source of truth (weight/fat/water/
 * muscle are derived via [toMeasurement]). Persisted as Gson JSON in the per-service retry queue.
 */
data class PendingOp(
    val type: String,
    val id: Int = 0,
    val userId: Int = 0,
    val dateMs: Long = 0L,
    val username: String = "",
    val values: List<OpenScaleMeasurementValue> = emptyList()
) {
    fun toMeasurement() = OpenScaleMeasurement.fromValues(id, userId, Date(dateMs), username, values)
}

abstract class ServiceInterface (
    private val context: Context
) {
    lateinit var navController : NavHostController
    lateinit var openScaleService: OpenScaleProvider
    lateinit var openScaleDataService: OpenScaleDataProvider

    abstract fun viewModel() : ViewModelInterface

    /**
     * Whether this backend can disambiguate multiple openScale users at the destination and should
     * therefore sync ALL users. Multi-user backends carry the user identity on the wire
     * (MQTT topic / payload / tag). Single-user backends (HealthConnect, Wger) keep this false and
     * only sync the per-service selected user (see [shouldSync]).
     */
    open val isMultiUser: Boolean get() = false

    /** Whether this backend can pull data INTO openScale (bidirectional). HealthConnect/Wger = true. */
    open val supportsInbound: Boolean get() = false

    /**
     * Whether a measurement imported from this backend goes back to it unchanged. True wherever that
     * is harmless: Wger patches the entry the measurement came from, and MQTT reads
     * `<base>/inbound/…` but publishes openScale's complete state, which consumers expect to include
     * imported values. False for Health Connect: no app can change another app's record, so an
     * unchanged import would only come back as a copy of ours next to the original. An import the
     * user has since edited in openScale is new data and goes out either way (see [isImported]).
     */
    open val exportsUnchangedImports: Boolean get() = true

    // --- Android 17 local network permission ---------------------------------------------
    // Targeting SDK 37, traffic to the local network needs ACCESS_LOCAL_NETWORK, and without it a
    // TCP connect is not refused but times out — all a user would ever see. Most users run their
    // MQTT broker, InfluxDB, webhook or wger/Endurain/SparkyFitness instance at home, so a backend
    // aimed at such a host needs the grant before it connects; a background sync cannot ask. The
    // check only decides whether to ask and how to word an error, it never blocks a connection:
    // whether a Tailscale peer over the VPN needs it is undocumented, and refusing what the system
    // would allow is worse than asking once too often.

    /**
     * The server this backend talks to, as its settings store it (URL, `host:port` or host), or
     * null for one that is not on the network (Health Connect).
     */
    open val serverAddress: String? get() = null

    /** Whether the last check found this backend's server in the local network without the grant. */
    @Volatile private var localNetworkBlocked = false

    private var localNetworkLauncher: ActivityResultLauncher<String>? = null
    private var localNetworkAnswer: CompletableDeferred<Unit>? = null

    /**
     * Whether this backend is enabled, aimed at a host in the local network, and lacks the grant.
     * Also remembered for [setErrorMessage], so a failure caused by it says so instead of timing out.
     */
    suspend fun needsLocalNetwork(): Boolean {
        val address = serverAddress
        // Before Android 17 INTERNET covers the local network.
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
        localNetworkBlocked = viewModel().syncEnabled.value && address != null && !granted && isLocalServer(address)
        return localNetworkBlocked
    }

    /**
     * Asks for the local network grant if this backend needs it, and returns once the user has
     * answered — before the caller connects. Android's prompt says what it is about; once Android
     * stopped prompting, the error banner points to the settings. [atStartup] is the one-off ask for
     * users who had such a backend before the update: once per app, never again at a start.
     */
    suspend fun requestLocalNetwork(atStartup: Boolean = false) {
        val launcher = localNetworkLauncher ?: return
        val prefs = context.getSharedPreferences(OpenScaleViewModel.SETTINGS_FILE, Context.MODE_PRIVATE)
        if (atStartup && prefs.getBoolean(LOCAL_NETWORK_ASKED_AT_START, false)) return
        if (!needsLocalNetwork()) return
        if (atStartup) prefs.edit { putBoolean(LOCAL_NETWORK_ASKED_AT_START, true) }
        val answer = CompletableDeferred<Unit>().also { localNetworkAnswer = it }
        launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        answer.await()
    }

    /** Outbound active unless the user set this backend to import-only. */
    fun exportEnabled(): Boolean = viewModel().syncDirection.value != SyncDirection.IMPORT

    /** Inbound active only for inbound-capable backends set to import or both. */
    fun importEnabled(): Boolean = supportsInbound && viewModel().syncDirection.value != SyncDirection.EXPORT

    /**
     * Per-service gate for the real-time (outbound) path: respects the direction setting, then
     * multi-user backends accept every user while single-user backends only accept their user.
     */
    fun shouldSync(userId: Int): Boolean =
        exportEnabled() && (isMultiUser || userId == viewModel().selectedUserId.value)

    /**
     * Full manual sync with this backend, in the direction the user set for it: import first, then
     * export — the order every sync uses, so whatever comes from this backend is known as the
     * source's before anything is exported to it (see [isImported]). Returns what was actually
     * imported and pushed on success, or null on failure (the error is surfaced via the error
     * banner). Only call from the UI context where openScaleService/openScaleDataService are wired.
     */
    suspend fun runFullSync() : FullSyncStats? {
        var imported = InboundStats()
        if (importEnabled()) {
            when (val r = runInbound(if (isMultiUser) -1 else viewModel().selectedUserId.value)) {
                is SyncResult.Success -> imported = r.data
                is SyncResult.Failure -> {
                    setErrorMessage(r)
                    return null
                }
            }
        }
        if (!exportEnabled()) {
            viewModel().setLastSync(Instant.now())
            return FullSyncStats(imported = imported)
        }
        // Read after the import, so what it just added goes out to this backend as well. Multi-user
        // backends sync all users; single-user backends only their selected user.
        val selectedUserId = viewModel().selectedUserId.value
        val measurements = try {
            withContext(Dispatchers.IO) {   // blocking openScale reads, the whole history
                val allUsers = openScaleDataService.getUsers()
                val users = if (isMultiUser) allUsers else allUsers.filter { it.id == selectedUserId }
                users.flatMap { openScaleDataService.getMeasurements(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "%s: cannot read openScale -> aborting full sync", viewModel().getName())
            setErrorMessage(SyncResult.Failure(SyncResult.ErrorType.API_ERROR, null, e))
            return null
        }
        // Manual full sync → force, see [reconcile]. Nothing a backend does may reach the click
        // handler as a throw — that is a crash screen, not a sync error (issues #34/#35).
        val result = try {
            reconcile(measurements, force = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
        }
        return when (result) {
            is SyncResult.Success -> {
                viewModel().setLastSync(Instant.now())
                FullSyncStats(result.data, imported)
            }
            is SyncResult.Failure -> {
                setErrorMessage(result)
                null
            }
        }
    }

    // --- Export ledger (Phase 3 reliability backstop) -----------------------------------
    // Per-backend record of what we've exported (measurementId → fingerprint + time + user),
    // persisted as Gson/SharedPreferences (no separate class, no Room/KSP). It is kept LIVE by
    // dispatch() on every real-time op, so it always knows each measurement's last-synced timestamp
    // — which lets the real-time path detect a moved (re-timed) measurement, and lets reconcile()
    // diff openScale's current state to heal missed inserts/updates/deletes (incl. moves) on
    // push-only backends (MQTT/Webhook/InfluxDB) where a plain re-push can't.
    private data class LedgerEntry(val hash: Long, val dateMs: Long, val userId: Int)
    private val ledgerPrefs by lazy {
        context.getSharedPreferences("export_ledger_${viewModel().getName()}", Context.MODE_PRIVATE)
    }
    private val ledgerMapType = object : TypeToken<MutableMap<Int, LedgerEntry>>() {}.type
    private val ledgerLock: Any get() = ledgerLocks.getOrPut(viewModel().getName()) { Any() }

    // The parsed ledger, reused for as long as the stored JSON is the very string it came from.
    // SharedPreferences hands back the instance it holds, so an unchanged ledger is recognised in
    // O(1), while any write — this instance's, another instance's for the same backend (activity,
    // service and worker each build their own), or one straight to the preferences — puts a new
    // string there and forces a re-parse. Parsing the whole ledger for every single lookup was
    // quadratic over a reconcile or a queue drain. Only touched under [ledgerLock].
    private var ledgerCacheJson: String? = null
    private var ledgerCache: MutableMap<Int, LedgerEntry> = HashMap()

    private fun ledgerLoad(): MutableMap<Int, LedgerEntry> {
        val json = ledgerPrefs.getString("ledger", null)
        if (json != null && json === ledgerCacheJson) return ledgerCache
        val map: MutableMap<Int, LedgerEntry> = if (json == null) HashMap() else
            runCatching { retryGson.fromJson<MutableMap<Int, LedgerEntry>>(json, ledgerMapType) ?: HashMap() }
                .getOrElse { HashMap() }
        ledgerCacheJson = json
        ledgerCache = map
        return map
    }
    private fun ledgerStore(map: Map<Int, LedgerEntry>) {
        val json = retryGson.toJson(map)
        ledgerPrefs.edit { putString("ledger", json) }
        ledgerCacheJson = json
        // Callers mutate what ledgerLoad() returns, so the cache has to stay a mutable map of its own.
        ledgerCache = if (map is HashMap<Int, LedgerEntry>) map else HashMap(map)
    }

    // All mutations are atomic read-modify-write under ledgerLock so the live real-time path and a
    // concurrent reconcile/worker never clobber each other.
    /** Immutable snapshot for read-only classification in reconcile(). */
    private fun ledgerSnapshot(): Map<Int, LedgerEntry> = synchronized(ledgerLock) { HashMap(ledgerLoad()) }
    /** Single-entry lookup (move detection on update). */
    private fun ledgerEntry(id: Int): LedgerEntry? = synchronized(ledgerLock) { ledgerLoad()[id] }
    /** Record a successful insert/update: id → fingerprint + time + user. */
    private fun ledgerRecord(id: Int, m: OpenScaleMeasurement) = synchronized(ledgerLock) {
        val l = ledgerLoad(); l[id] = LedgerEntry(contentHash(m), m.date.time, m.userId); ledgerStore(l)
    }
    /** [ledgerRecord] for a whole batch in one read-modify-write: per item it re-parses and
     *  rewrites the entire ledger, which on a full sync of a long history is quadratic. */
    private fun ledgerRecordAll(ms: List<OpenScaleMeasurement>) {
        if (ms.isEmpty()) return
        synchronized(ledgerLock) {
            val l = ledgerLoad()
            ms.forEach { l[it.id] = LedgerEntry(contentHash(it), it.date.time, it.userId) }
            ledgerStore(l)
        }
    }
    /** Forget an exported measurement by its stable id. */
    private fun ledgerForget(id: Int) = synchronized(ledgerLock) {
        val l = ledgerLoad(); if (l.remove(id) != null) ledgerStore(l)
    }
    /** Drop every entry of one user (clear). */
    private fun ledgerClearUser(userId: Int) = synchronized(ledgerLock) {
        val l = ledgerLoad(); if (l.entries.removeAll { it.value.userId == userId }) ledgerStore(l)
    }

    /** Value fingerprint (weight/fat/water/muscle + generic values) to detect content edits. The
     *  timestamp is deliberately NOT part of it — a time change is detected separately (ledger
     *  dateMs vs current) and handled as a move, since backends key records by (user, time). */
    private fun contentHash(m: OpenScaleMeasurement): Long =
        listOf(m.weight, m.body_fat, m.water, m.muscle, m.values).hashCode().toLong()

    /**
     * Diffs [current] (the authoritative openScale measurements for this backend's users) against
     * the export ledger and pushes the delta: new id → insert, changed fingerprint → update,
     * changed timestamp → move (delete old + insert new), id in ledger but gone from openScale →
     * delete (heals a missed delete-push, which a plain re-push cannot). The ledger is the only way
     * to detect deletions and moves on push-only backends.
     *
     * [force] re-pushes measurements the ledger considers up to date, and refreshes the retained
     * history snapshot for every present user instead of only the changed ones. The automatic
     * callers (periodic worker, "changed" wake-up) leave it false — for them the diff is the whole
     * point. The manual full sync sets it, because a deliberate button press is the user telling us
     * the receiver does not match: on push-only backends the ledger describes only what we believe
     * we sent, and receiver-side data loss (server reinstalled, DB wiped, broker without
     * persistence) is undetectable from here, so the ledger diff can never heal it on its own.
     * Note this forces re-pushes into the *update* branch rather than blind inserts — Wger rejects a
     * duplicate POST for an existing date, so the insert/update classification has to survive.
     *
     * A measurement the backend reports as unsendable ([SyncResult.ErrorType.INVALID_DATA]) is
     * counted in [ReconcileStats.skipped] and otherwise left alone — no ledger entry, no retry
     * queue entry, and not a failure for the run as a whole.
     */
    suspend fun reconcile(current: List<OpenScaleMeasurement>, force: Boolean = false): SyncResult<ReconcileStats> {
        val ledger = ledgerSnapshot()                       // read-only classification base
        val currentIds = current.mapTo(HashSet()) { it.id }
        val changedUsers = HashSet<Int>()                   // userIds with an applied insert/update/move/delete

        // Classify the delta against the ledger:
        //   unknown id                     → insert
        //   known id, timestamp changed    → move (backends key by time, so the old record would
        //                                     orphan: delete it at the old time, insert at the new)
        //   known id, same time, new hash  → update
        //   known id, same time, same hash → no-op (unless [force])
        val inserts = ArrayList<OpenScaleMeasurement>()
        val updates = ArrayList<OpenScaleMeasurement>()
        val moves = ArrayList<Pair<OpenScaleMeasurement, LedgerEntry>>()
        var unchanged = 0
        var skippedNoWeight = 0
        for (m in current) {
            // Its id stays in currentIds above, so the skip is NOT read as a deletion — openScale
            // still holds the row, we just cannot put it on the wire.
            if (!m.hasValidWeight()) {
                Timber.w("%s: skipping measurement id=%d (no usable weight: %s)",
                    viewModel().getName(), m.id, m.weight)
                skippedNoWeight++
                continue
            }
            // Imported from this very backend: nothing of ours to send. Also stays in currentIds,
            // so an earlier echo of it is neither re-pushed nor deleted.
            if (isImported(m)) {
                unchanged++
                continue
            }
            val prev = ledger[m.id]
            when {
                prev == null -> inserts += m
                prev.dateMs != m.date.time -> moves += (m to prev)
                force || prev.hash != contentHash(m) -> updates += m
                else -> unchanged++
            }
        }
        inserts.forEach { changedUsers += it.userId }
        updates.forEach { changedUsers += it.userId }
        moves.forEach { changedUsers += it.first.userId }

        var failure: SyncResult.Failure? = null
        // Only ops the backend acknowledged are counted — the same result that gates ledgerRecord().
        var movedOk = 0
        var insertedOk = 0
        var updatedOk = 0
        var deletedOk = 0
        var skipped = skippedNoWeight

        // Moved measurements: remove the stale record at the OLD timestamp (best-effort, via the raw
        // delete so a since-gone record doesn't pollute the retry queue), then insert at the new one.
        // submit() records the new ledger entry on success.
        for ((m, prev) in moves) {
            runCatching { delete(prev.userId, Date(prev.dateMs)) }
            when (val r = submit(pendingOp("insert", m))) {
                is SyncResult.Success -> movedOk++
                is SyncResult.Failure ->
                    if (r.errorType == SyncResult.ErrorType.INVALID_DATA) skipped++ else failure = r
            }
        }

        // Apply inserts/updates through the bulk operator (one call for batch-capable backends,
        // a per-item loop otherwise). The ledger is updated only for what actually applied; the
        // rest is queued so the retry path re-pushes it per item.
        for ((batch, isInsert) in listOf(inserts to true, updates to false)) {
            if (batch.isEmpty()) continue
            val res = try {
                if (isInsert) insertAll(batch) else updateAll(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Same contract as dispatch(): a throwing backend becomes a failure, never a crash.
                Timber.e(e, "%s.%sAll() threw", viewModel().getName(), if (isInsert) "insert" else "update")
                BulkResult(emptyList(), SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e))
            }
            val appliedIds = res.succeeded.mapTo(HashSet()) { it.id }
            // Skipped items are neither applied nor outstanding: no ledger entry (so a later fix in
            // openScale heals them on the next run) and no retry queue entry (they'd never succeed).
            val skippedIds = res.skipped.mapTo(HashSet()) { it.id }
            val outstanding = batch.filterNot { it.id in appliedIds || it.id in skippedIds }
            ledgerRecordAll(batch.filter { it.id in appliedIds })
            outstanding.groupBy { it.userId }.forEach { (userId, ms) ->
                dirtyMark(ms.mapTo(HashSet()) { it.id }, userId)
            }
            if (isInsert) insertedOk += appliedIds.size else updatedOk += appliedIds.size
            skipped += skippedIds.size
            res.failure?.let { failure = it }
        }

        // Deletes: ids we exported before but openScale no longer has. Per item — the protocols
        // don't batch deletes, and reconcile deletes are rare. submit() forgets them on success.
        for ((id, e) in ledger) {
            if (id !in currentIds) {
                changedUsers += e.userId
                when (val r = submit(PendingOp("delete", id = id, userId = e.userId, dateMs = e.dateMs))) {
                    is SyncResult.Success -> deletedOk++
                    is SyncResult.Failure ->
                        if (r.errorType == SyncResult.ErrorType.INVALID_DATA) skipped++ else failure = r
                }
            }
        }

        // Post-reconcile snapshot hook (push backends refresh a retained per-user history). A forced
        // (manual) run refreshes every present user; otherwise only users that actually changed —
        // so the periodic worker doesn't rewrite unchanged snapshots every run. Best-effort.
        val snapshotUsers = if (force) current.mapTo(HashSet()) { it.userId } else changedUsers
        if (snapshotUsers.isNotEmpty()) {
            runCatching { onReconciled(current.filterNot { isImported(it) }, snapshotUsers) }
                .onFailure { Timber.w(it, "onReconciled hook failed") }
        }

        return failure ?: SyncResult.Success(
            ReconcileStats(
                inserted = insertedOk, updated = updatedOk, moved = movedOk,
                deleted = deletedOk, unchanged = unchanged, skipped = skipped
            )
        )
    }

    /**
     * Called at the end of [reconcile] with openScale's FULL current set and the userIds whose data
     * changed (or all present users when forced). Push backends override this to (re)publish a
     * retained full-history snapshot per user. Best-effort: a thrown error is logged, not propagated.
     */
    protected open suspend fun onReconciled(current: List<OpenScaleMeasurement>, changedUserIds: Set<Int>) {}

    // --- Inbound origin (issue #51) -------------------------------------------------------
    // Per-backend fingerprint of each measurement runInbound took FROM this backend, keyed
    // "userId:timeMs". It tells runInbound what the user did with an import since: edited (no
    // longer matches) or deleted (gone from openScale), and either is never undone by the source
    // sending the reading again. Where [exportsUnchangedImports] is false, a measurement still
    // matching its fingerprint is also the source's and is not exported back — on Health Connect it
    // would only sit as a record of ours next to the original app's, which Google's write guidance
    // forbids; once edited it is the user's data and goes out as ours (Health Connect's source
    // priority then decides which record wins). One preference entry per measurement rather than
    // one JSON blob: reconcile asks for every measurement, and every instance in the process sees
    // the same preferences at once.
    private val originPrefs by lazy {
        context.getSharedPreferences("inbound_origin_${viewModel().getName()}", Context.MODE_PRIVATE)
    }

    private fun originKey(userId: Int, timeMs: Long) = "$userId:$timeMs"

    /**
     * The measured values of [m] — not the derived ones: openScale recalculates BMI and the like on
     * its own (also for imported measurements), and such a recalculation is not an edit.
     */
    private fun fingerprint(m: OpenScaleMeasurement): Long =
        m.values.filterNot { it.isDerived }
            .map { "${it.identity}=${it.value}=${it.text}" }
            .sorted().hashCode().toLong()

    /**
     * openScale cleared [userId]'s measurements: a reset, not one deletion per measurement, so the
     * next import brings in everything this backend has again.
     */
    fun forgetImports(userId: Int) = originPrefs.edit {
        originPrefs.all.keys.filter { it.startsWith("$userId:") }.forEach { remove(it) }
    }

    /** Imported from this backend and changed by the user since. */
    private fun isEditedImport(m: OpenScaleMeasurement): Boolean {
        val key = originKey(m.userId, m.date.time)
        return originPrefs.contains(key) && originPrefs.getLong(key, 0L) != fingerprint(m)
    }

    /** Imported from this backend and still unchanged since — the source's, not ours to send. */
    private fun isImported(m: OpenScaleMeasurement): Boolean {
        if (exportsUnchangedImports) return false
        val key = originKey(m.userId, m.date.time)
        if (originPrefs.contains(key)) return originPrefs.getLong(key, 0L) == fingerprint(m)
        // No fingerprint (this app reinstalled or its data cleared): openScale still records that
        // this backend imported it. Whether the user edited it since can no longer be told, so it
        // stays home rather than land as a copy next to the source's record.
        return m.source == "provider:${context.packageName}/${viewModel().getName()}"
    }

    // --- Inbound (Phase 4: external source → openScale) ---------------------------------
    /**
     * Inbound-capable backends ([supportsInbound]) override this to pull measurements from their
     * source for [userId] since [sinceMs]. Source-specific echo/dedup (HealthConnect dataOrigin
     * filter, Wger day-level gap-fill) happens inside the implementation.
     */
    open suspend fun readInbound(userId: Int, sinceMs: Long): List<InboundMeasurement> = emptyList()

    /**
     * Generic inbound pipeline: read from the source and reconcile it into openScale.
     *
     * A reading whose timestamp openScale does not have yet is added; one it already has is used to
     * fill in what is missing there (a plain insert could not — openScale's provider ignores a
     * duplicate (userId,timestamp), so a value the source learned later, or a metric openScale never
     * had, was silently dropped). openScale stays master in the sense that its own measurements are
     * never removed and untouched values keep their content. An import the user has edited or
     * deleted since is left alone (see [isEditedImport]), and so is a reading of a measurement this
     * app exported and the user deleted, whose delete has not reached the backend yet.
     *
     * The counts are verified, not assumed: the provider's insert reports nothing back (null Uri on
     * success and on conflict alike), so [InboundStats.imported] is confirmed by re-reading the
     * affected users afterwards, and [InboundStats.updated] comes from openScale's own row count,
     * which is 0 when nothing actually changed.
     */
    suspend fun runInbound(userId: Int): SyncResult<InboundStats> {
        if (!importEnabled()) {
            return SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Import is not enabled for this backend")
        }
        return try {
            // Import all accessible history; each source enforces its own access restrictions.
            val since = Instant.EPOCH.toEpochMilli()
            // updateMeasurement() always writes weight, unlike the null-guarded fat/water/muscle —
            // so a 0 here would overwrite openScale's own good value instead of just a mirror's.
            val (items, rejected) = readInbound(userId, since)
                .partition { it.weightKg.isFinite() && it.weightKg > 0f }
            if (rejected.isNotEmpty()) {
                Timber.w("%s: dropping %d inbound reading(s) without a usable weight (first: %s)",
                    viewModel().getName(), rejected.size, rejected.first().weightKg)
            }
            if (items.isEmpty()) return SyncResult.Success(InboundStats())

            // Every openScale call below is a blocking binder round trip, one per reading on a first
            // import of the whole history — off the main thread, or the run is an ANR. Only openScale
            // and preferences are touched in here, nothing that has to stay on the caller's thread.
            withContext(Dispatchers.IO) { writeInbound(userId, items) }
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
        }
    }

    /** The openScale side of [runInbound]: write [items] and verify what actually landed. */
    private fun writeInbound(userId: Int, items: List<InboundMeasurement>): SyncResult<InboundStats> {
        // One read per affected user, reused for every reading of that user.
        val known = HashMap<Int, Map<Long, OpenScaleMeasurement>>()
        fun measurementsOf(target: Int): Map<Long, OpenScaleMeasurement> = known.getOrPut(target) {
            openScaleDataService.getMeasurements(OpenScaleUser(target, ""))
                .associateBy { it.date.time }
        }

        // Our own exports, by user and second: a reading there that openScale no longer has is a
        // measurement deleted here whose delete has not reached this backend yet, not a new one.
        val exportedSeconds = ledgerSnapshot().values.groupBy({ it.userId }, { it.dateMs / 1000 })
            .mapValues { it.value.toHashSet() }

        var updated = 0
        val attempted = HashMap<Int, MutableList<Long>>()
        val leftAlone = HashSet<String>()
        for (m in items) {
            val target = m.userId ?: userId
            val key = originKey(target, m.timeMs)
            val existing = measurementsOf(target)[m.timeMs]
            when {
                // The source sends its reading again on every run; it must not undo what the user
                // did with it here: an edit, or deleting it.
                existing != null && isEditedImport(existing) -> leftAlone += key
                existing == null && originPrefs.contains(key) -> leftAlone += key
                existing == null && m.timeMs / 1000 in exportedSeconds[target].orEmpty() -> leftAlone += key
                existing != null -> if (openScaleDataService.updateMeasurement(
                        target, m.timeMs, m.weightKg, m.fatPct, m.waterPct, m.musclePct, m.valuesJson)
                ) updated++
                else -> if (openScaleDataService.insertMeasurement(
                        target, m.timeMs, m.weightKg, m.fatPct, m.waterPct, m.musclePct, m.valuesJson,
                        source = viewModel().getName())
                ) attempted.getOrPut(target) { mutableListOf() } += m.timeMs
            }
        }

        // Confirm the inserts against openScale instead of trusting "the call did not throw", and
        // fingerprint what openScale now holds for every reading taken from this backend.
        var imported = 0
        for (target in items.mapTo(HashSet()) { it.userId ?: userId }) {
            val now = openScaleDataService.getMeasurements(OpenScaleUser(target, "")).associateBy { it.date.time }
            imported += attempted[target].orEmpty().count { it in now }
            originPrefs.edit {
                items.filter { (it.userId ?: userId) == target }.forEach { r ->
                    val key = originKey(target, r.timeMs)
                    if (key !in leftAlone) now[r.timeMs]?.let { putLong(key, fingerprint(it)) }
                }
            }
        }

        return SyncResult.Success(InboundStats(imported, updated))
    }

    // Raw single-item primitives implemented by concrete backends: just the guard + wire call,
    // no retry awareness. submit() (real-time) and the bulk operators reuse them; the central
    // retry queue lives only in submit()/reconcile().
    protected abstract suspend fun connect()
    protected abstract suspend fun insert(measurement: OpenScaleMeasurement) : SyncResult<Unit>
    protected abstract suspend fun update(measurement: OpenScaleMeasurement) : SyncResult<Unit>
    protected abstract suspend fun delete(userId: Int, date: Date) : SyncResult<Unit>
    protected abstract suspend fun clear(userId: Int) : SyncResult<Unit>

    // Bulk apply for mass sync (reconcile / initial export). The DEFAULT just loops the single-item
    // op and reports per-item success — so a backend that implements only the single primitives gets
    // correct (if unbatched) mass sync for free. Backends whose protocol can batch (Webhook one
    // POST, InfluxDB one line-protocol write, HealthConnect insertRecords, MQTT full publish)
    // override these with a single call (all-or-nothing).
    protected open suspend fun insertAll(measurements: List<OpenScaleMeasurement>): BulkResult =
        loopBulk(measurements) { insert(it) }

    protected open suspend fun updateAll(measurements: List<OpenScaleMeasurement>): BulkResult =
        loopBulk(measurements) { update(it) }

    private suspend fun loopBulk(
        measurements: List<OpenScaleMeasurement>,
        op: suspend (OpenScaleMeasurement) -> SyncResult<Unit>
    ): BulkResult {
        val succeeded = ArrayList<OpenScaleMeasurement>(measurements.size)
        val skipped = ArrayList<OpenScaleMeasurement>()
        var failure: SyncResult.Failure? = null
        for (m in measurements) when (val r = op(m)) {
            is SyncResult.Success -> succeeded += m
            is SyncResult.Failure ->
                if (r.errorType == SyncResult.ErrorType.INVALID_DATA) skipped += m else failure = r
        }
        return BulkResult(succeeded, failure, skipped)
    }

    // --- Destinations with one value per calendar day (Endurain, SparkyFitness) ----------------
    // Several openScale measurements of a day collapse into one there, and it has to be the latest:
    // writing whichever was changed last would let an edit of the morning weigh-in replace the
    // evening one, and deleting one would empty the day although another is left.

    /** openScale's measurements of [userId], or null if openScale cannot be read. */
    private suspend fun measurementsOrNull(userId: Int): List<OpenScaleMeasurement>? =
        runCatching { withContext(Dispatchers.IO) { openScaleDataService.getMeasurements(OpenScaleUser(userId, "")) } }
            .onFailure { Timber.w(it, "%s: cannot read openScale for the day's measurements", viewModel().getName()) }
            .getOrNull()

    /** What [m]'s day shows once [m] is written: [m], unless [all] has a later measurement that day. */
    private fun dayValue(m: OpenScaleMeasurement, all: List<OpenScaleMeasurement>?): OpenScaleMeasurement =
        latestOnSameDay(all.orEmpty().filter { it.id != m.id }, m.date)
            ?.takeIf { it.date.time > m.date.time } ?: m

    /** [dayValue] against what openScale holds now; [m] as it is if openScale cannot be read. */
    protected suspend fun dayValue(m: OpenScaleMeasurement): OpenScaleMeasurement =
        dayValue(m, measurementsOrNull(m.userId))

    /** What [date]'s day shows once the measurement at [date] is deleted: null for nothing left, or
     *  if openScale cannot be read. */
    protected suspend fun remainingOnDay(userId: Int, date: Date): OpenScaleMeasurement? =
        measurementsOrNull(userId)?.let { latestOnSameDay(it, date) }

    /** [loopBulk] writing each measurement's [dayValue], with openScale read once per user. */
    protected suspend fun loopBulkByDay(
        measurements: List<OpenScaleMeasurement>,
        op: suspend (OpenScaleMeasurement) -> SyncResult<Unit>
    ): BulkResult {
        val all = measurements.map { it.userId }.distinct().associateWith { measurementsOrNull(it) }
        return loopBulk(measurements) { op(dayValue(it, all[it.userId])) }
    }

    // Lifecycle: connect to the backend, then replay any backlog queued by a previous run.
    suspend fun init() {
        needsLocalNetwork()   // no prompt from here — only so a resulting failure is explained
        // A backend that throws while connecting — a malformed server URL rejected by OkHttp, say —
        // is a connection error for its own banner, never a crash: init() runs straight from the
        // activity's coroutines and from the settings switch, with nothing above to catch it.
        try {
            connect()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "%s.connect() threw", viewModel().getName())
            viewModel().setConnectAvailable(false)
            setErrorMessage(SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e))
            return
        }
        drainQueue()
    }

    /** Whether [origin] is an http(s) URL OkHttp accepts — Retrofit throws on anything else. */
    protected fun isValidServerUrl(origin: String): Boolean = origin.trim().toHttpUrlOrNull() != null

    /**
     * Release what [connect] holds open. Called by the short-lived drivers ([SyncService],
     * [com.health.openscale.sync.core.work.PeriodicSyncWorker]) once their work is done, and when
     * the activity goes away — none of them reuses the instance afterwards. Default: nothing to do.
     */
    open suspend fun close() {}

    /**
     * The one central place a real-time op flows through: run it via [dispatch], and on failure
     * remember the measurement as outstanding so the next init() re-derives and replays it.
     * reconcile() routes its deletes through here too.
     */
    suspend fun submit(op: PendingOp): SyncResult<Unit> {
        // reconcile()'s gate, for the real-time path. INVALID_DATA keeps it out of the ledger and
        // the queue, so correcting the measurement in openScale is enough to get it synced.
        if (op.type == "insert" || op.type == "update") {
            val m = op.toMeasurement()
            if (!m.hasValidWeight()) {
                Timber.w("%s: refusing %s of measurement id=%d (no usable weight: %s)",
                    viewModel().getName(), op.type, op.id, m.weight)
                return SyncResult.Failure(SyncResult.ErrorType.INVALID_DATA, "measurement has no usable weight")
            }
        }
        val result = dispatch(op)
        // INVALID_DATA is the one failure a replay cannot fix — queueing it would retry it on every
        // init() forever. It stays out of the ledger too, so correcting the data in openScale is
        // enough to get it synced on the next run.
        if (result is SyncResult.Failure && result.errorType != SyncResult.ErrorType.INVALID_DATA) {
            dirtyMark(op)
        }
        return result
    }

    /**
     * The backstop every single-item op passes through: a backend must answer with a [SyncResult],
     * never with a throw. It used to be able to — Health Connect validates in its record
     * constructors — and the exception then tore down whatever was driving the op: the foreground
     * service, the queue drain, or a Compose click handler, which is a crash screen for the user
     * (issues #34 and #35).
     */
    private suspend fun dispatch(op: PendingOp): SyncResult<Unit> = try {
        dispatchOp(op)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "%s.%s() threw", viewModel().getName(), op.type)
        SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
    }

    /**
     * Run one op AND keep the export ledger live, so reconcile sees an up-to-date picture and the
     * real-time path can detect moves. An update whose id already sits at a DIFFERENT timestamp in
     * the ledger is a MOVE — backends key records by (user, time), so we drop the stale record at the
     * old time and recreate at the new one. No retry-enqueue here; submit()/drainQueue() own that.
     */
    private suspend fun dispatchOp(op: PendingOp): SyncResult<Unit> {
        // A measurement imported from this backend is the source's: nothing to send, and no ledger
        // entry either, since nothing was exported. Deletes still go out unchanged — suppressing one
        // would only let the next import bring the measurement straight back.
        if ((op.type == "insert" || op.type == "update") && isImported(op.toMeasurement())) {
            return SyncResult.Success(Unit)
        }
        return dispatchWire(op)
    }

    private suspend fun dispatchWire(op: PendingOp): SyncResult<Unit> = when (op.type) {
        "insert" -> op.toMeasurement().let { m ->
            insert(m).also { if (it is SyncResult.Success) ledgerRecord(op.id, m) }
        }
        "update" -> op.toMeasurement().let { m ->
            val prev = ledgerEntry(op.id)
            if (prev != null && prev.dateMs != op.dateMs) {
                runCatching { delete(prev.userId, Date(prev.dateMs)) }   // stale record at the old time
                insert(m).also { if (it is SyncResult.Success) ledgerRecord(op.id, m) }
            } else {
                update(m).also { if (it is SyncResult.Success) ledgerRecord(op.id, m) }
            }
        }
        "delete" -> delete(op.userId, Date(op.dateMs)).also {
            if (it is SyncResult.Success) ledgerForget(op.id)
        }
        "clear"  -> clear(op.userId).also { if (it is SyncResult.Success) ledgerClearUser(op.userId) }
        else     -> SyncResult.Success(Unit)
    }

    /**
     * Replay everything still outstanding. Each id is re-derived against openScale's CURRENT state
     * and the ledger — the same classification [reconcile] uses — rather than replayed from a
     * snapshot taken when the op failed. So an edited measurement goes out with its new values, one
     * deleted in the meantime goes out as a delete instead of being resurrected, and a measurement
     * the backend keeps rejecting blocks nothing but itself.
     *
     * Only a run of [DRAIN_FAILURE_LIMIT] consecutive failures ends the pass: that many in a row
     * means the backend is down, not that these measurements are bad, and hammering it costs battery
     * for nothing. Whatever was not processed simply stays outstanding.
     */
    private suspend fun drainQueue() {
        val dirty = dirtyLoad()
        if (dirty.isEmpty()) return

        if (!::openScaleDataService.isInitialized) {
            Timber.w("%s: %d measurement(s) outstanding but no openScale provider wired -> keeping them",
                viewModel().getName(), dirty.size)
            return
        }

        // openScale is the authority on what these ids currently are. Only the affected users are
        // read, and only when something is actually outstanding — an empty set costs nothing.
        val affectedUsers = dirty.values.toSet()
        val live = runCatching {
            withContext(Dispatchers.IO) {
                openScaleDataService.getUsers()
                    .filter { it.id in affectedUsers }
                    .flatMap { openScaleDataService.getMeasurements(it) }
                    .associateBy { it.id }
            }
        }.getOrElse {
            if (it is CancellationException) throw it
            Timber.w(it, "%s: cannot read openScale -> keeping the outstanding set", viewModel().getName())
            return
        }

        var consecutiveFailures = 0
        // No user gating here: an id only ever enters the set through submit()/reconcile(), which
        // their callers already gate — and re-checking a *current* setting would silently drop work
        // that was legitimately owed when it failed.
        for ((id, _) in dirty) {
            val current = live[id]
            val ledgerEntry = ledgerEntry(id)
            val op = when {
                // dispatch() turns an update whose timestamp moved into delete-old + insert-new.
                current != null -> pendingOp(if (ledgerEntry == null) "insert" else "update", current)
                // Gone from openScale but exported before → the delete never made it out.
                ledgerEntry != null ->
                    PendingOp("delete", id = id, userId = ledgerEntry.userId, dateMs = ledgerEntry.dateMs)
                // Neither side knows it any more: nothing left to push.
                else -> null
            }

            if (op == null) {
                dirtyForget(id)
                continue
            }

            if (dispatch(op) is SyncResult.Success) {
                dirtyForget(id)
                consecutiveFailures = 0
            } else if (++consecutiveFailures >= DRAIN_FAILURE_LIMIT) {
                Timber.w("%s: %d consecutive failures -> backend looks down, stopping this drain",
                    viewModel().getName(), consecutiveFailures)
                break
            }
        }
    }

    // --- Persisted outstanding set (inlined; no separate class) -------------------------
    // Per-service set of measurements this backend still owes the receiver, stored as
    // measurementId → userId. Deliberately NOT a log of the failed ops themselves: an op snapshot
    // ages badly — the measurement can be edited or deleted before the replay gets a chance, and the
    // same measurement failing over and over piled up duplicate entries that then pushed older,
    // still-unsent ops out of the capped queue. An id carries no stale data and can always be
    // re-derived against openScale's current state, which is what [drainQueue] does.
    // Override the key only to keep an existing on-disk file.
    protected open val retryQueueKey: String get() = viewModel().getName()
    private val retryPrefs by lazy {
        context.getSharedPreferences("retry_queue_$retryQueueKey", Context.MODE_PRIVATE)
    }
    private val retryGson = Gson()
    private val dirtyMapType = object : TypeToken<MutableMap<Int, Int>>() {}.type
    private val legacyQueueType = object : TypeToken<List<PendingOp>>() {}.type

    fun pendingOp(type: String, m: OpenScaleMeasurement) =
        PendingOp(type, m.id, m.userId, m.date.time, m.username, m.values)

    /**
     * The outstanding ids, upgrading a queue written by an older version on first read: its ops
     * collapse to the ids they mentioned, which is all the new drain needs (and it heals a backlog
     * that the old head-of-line-blocking drain could never work off).
     */
    @Synchronized
    private fun dirtyLoad(): MutableMap<Int, Int> {
        val json = retryPrefs.getString(DIRTY_KEY, null)
        val map: MutableMap<Int, Int> = if (json == null) LinkedHashMap() else
            runCatching { retryGson.fromJson<MutableMap<Int, Int>>(json, dirtyMapType) ?: LinkedHashMap() }
                .getOrElse { LinkedHashMap() }

        retryPrefs.getString(LEGACY_QUEUE_KEY, null)?.let { legacy ->
            runCatching { retryGson.fromJson<List<PendingOp>>(legacy, legacyQueueType) ?: emptyList() }
                .getOrElse { emptyList() }
                .filter { it.id != 0 }
                .forEach { map.putIfAbsent(it.id, it.userId) }
            retryPrefs.edit {
                remove(LEGACY_QUEUE_KEY)
                putString(DIRTY_KEY, retryGson.toJson(map))
            }
        }
        return map
    }

    @Synchronized
    private fun dirtyStore(map: Map<Int, Int>) =
        retryPrefs.edit { putString(DIRTY_KEY, retryGson.toJson(map)) }

    /** Remember [op]'s measurement as outstanding. */
    @Synchronized
    private fun dirtyMark(op: PendingOp) {
        // A failed clear leaves every measurement we ever exported for that user outstanding; the
        // ledger knows which those are, and they re-derive as deletes on the next drain.
        val ids = if (op.type == "clear")
            ledgerSnapshot().filterValues { it.userId == op.userId }.keys
        else if (op.id != 0) setOf(op.id) else emptySet()

        if (ids.isNotEmpty()) dirtyMark(ids, op.userId)
    }

    @Synchronized
    private fun dirtyMark(ids: Set<Int>, userId: Int) {
        val map = dirtyLoad()
        ids.forEach { map[it] = userId }
        // Past the cap the export ledger takes over: reconcile() re-derives anything dropped here
        // from openScale's current state, so trimming delays a push, it does not lose a measurement.
        while (map.size > RETRY_MAX_SIZE) map.remove(map.keys.first())
        dirtyStore(map)
    }

    @Synchronized
    private fun dirtyForget(id: Int) {
        val map = dirtyLoad()
        if (map.remove(id) != null) dirtyStore(map)
    }

    // --- Minimal read/action API for the UI (the set stays otherwise private) -----------
    /** Number of measurements this backend still owes the receiver. */
    fun pendingRetryCount(): Int = dirtyLoad().size

    /** Replay the backlog now (e.g. user tapped "retry"). Keeps anything that still fails. */
    suspend fun retryPending() = drainQueue()

    /** Drop the whole backlog (e.g. user tapped "discard"). */
    fun clearPending() = dirtyStore(emptyMap())

    /**
     * Forget everything this backend believes about openScale's content.
     *
     * Both the ledger and the outstanding set are keyed by openScale's measurement id, which is a
     * primary key of one particular install's database. Point the app at a different openScale
     * variant and those ids describe other measurements — reconcile() would read the mismatch as
     * edits and deletions and push them out. Starting empty means the next sync re-exports, which
     * is redundant but harmless; keeping the old state would corrupt the receiver.
     */
    fun resetSyncState() {
        synchronized(ledgerLock) { ledgerStore(emptyMap()) }
        dirtyStore(emptyMap())
        synchronized(ledgerLock) { originPrefs.edit { clear() } }   // keyed by that install's user ids
        viewModel().setSelectedUserId(-1)   // user ids belong to that install too
    }

    fun setErrorMessage(message : String) {
        viewModel().setErrorMessage(message)
        Timber.e("[ERROR] %s: %s", viewModel().getName(), message)
    }

    fun setErrorMessage(failure: SyncResult.Failure) {
        var fullMessage : String

        when (failure.errorType) {
            SyncResult.ErrorType.PERMISSION_DENIED -> {
                fullMessage = context.getString(R.string.sync_service_permission_error)
            }
            SyncResult.ErrorType.API_ERROR -> {
                fullMessage = context.getString(R.string.sync_service_api_error)
            }
            SyncResult.ErrorType.INVALID_DATA -> {
                fullMessage = context.getString(R.string.sync_service_invalid_data_error)
            }
            SyncResult.ErrorType.UNKNOWN_ERROR -> {
                fullMessage = context.getString(R.string.sync_service_unknown_error)
            }
        }

        // Without the grant a local connection just times out; name the actual cause.
        if (localNetworkBlocked && failure.errorType != SyncResult.ErrorType.INVALID_DATA) {
            fullMessage = context.getString(R.string.local_network_permission_error)
        } else if (failure.message != null) {
            fullMessage += " (" + failure.message + ")"
        } else if (failure.cause != null) {
            fullMessage += " (" + failure.cause.message + ")"
        }

        setErrorMessage(fullMessage)
    }

    fun setInfoMessage(message : String) {
        viewModel().setInfoMessage(message)
        Timber.i("[INFO] %s: %s", viewModel().getName(), message)
    }

    fun setDebugMessage(message : String) {
        val fullMessage = viewModel().getName() + ": " + message
        viewModel().setDebugMessage(fullMessage)
        Timber.d("[DEBUG] $fullMessage")
    }

    fun clearErrorMessage() {
        viewModel().setErrorMessage("")
    }

    /** Overrides that register launchers of their own call this too: it holds the local network one. */
    open fun registerActivityResultLauncher(activity: ComponentActivity) {
        if (serverAddress == null) return
        localNetworkLauncher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            localNetworkAnswer?.complete(Unit)
        }
    }

    @Composable
    abstract fun ComposeSettings(activity: ComponentActivity)

    /**
     * Shared detail-screen layout: a scrollable form area on top (the given [form] fields +
     * pending-queue card) and a fixed action area pinned to the bottom of the screen (error
     * banner + full-sync / test-connection buttons). The enable toggle lives in the top app bar.
     */
    @Composable
    protected fun DetailScaffold(
        activity: ComponentActivity,
        showActions: Boolean = true,
        testConnecting: Boolean = false,
        onTest: () -> Unit = {},
        form: @Composable ColumnScope.() -> Unit
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                form()
                PendingQueueCard(this@ServiceInterface, activity)
            }
            if (showActions) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val errorMessage by viewModel().errorMessage.observeAsState()
                    if (viewModel().syncEnabled.value) SyncErrorBanner(errorMessage)
                    SyncActionButtons(this@ServiceInterface, activity, testConnecting, onTest)
                }
            }
        }
    }

    companion object {
        /**
         * The latest measurement of [date]'s calendar day in [measurements] with a usable weight,
         * other than one at exactly [date] — which openScale may still list right after deleting it
         * — or null if there is none.
         */
        fun latestOnSameDay(measurements: List<OpenScaleMeasurement>, date: Date): OpenScaleMeasurement? {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getDefault() }
            val target = day.format(date)
            return measurements
                .filter { it.date.time != date.time && it.hasValidWeight() && day.format(it.date) == target }
                .maxByOrNull { it.date.time }
        }

        /** Cap on the outstanding set; past it reconcile() is the healing path (see [dirtyMark]). */
        private const val RETRY_MAX_SIZE = 500
        /** Consecutive failures that make a drain give up on this pass — the backend is down. */
        private const val DRAIN_FAILURE_LIMIT = 3
        private const val DIRTY_KEY = "outstanding"
        /** Pre-0.6 per-op queue, folded into [DIRTY_KEY] on first read. */
        private const val LEGACY_QUEUE_KEY = "queue"

        /** The one-off ask at start has happened (see [requestLocalNetwork]). */
        private const val LOCAL_NETWORK_ASKED_AT_START = "localNetworkAskedAtStart"

        /**
         * Whether [address] (URL, `host:port` or host) is in the local network: a `.local` name —
         * mDNS, which itself needs the grant, so it cannot be resolved to check — or a name that
         * resolves (plain DNS, which the permission exempts) to a private or link-local address,
         * CGNAT (where Tailscale puts its peers) or an IPv6 unique local address.
         */
        private suspend fun isLocalServer(address: String): Boolean {
            val trimmed = address.trim()
            val host = runCatching { URI(if ("://" in trimmed) trimmed else "tcp://$trimmed").host }.getOrNull()
                ?.removeSurrounding("[", "]") ?: return false
            if (host.endsWith(".local", ignoreCase = true)) return true
            return withContext(Dispatchers.IO) {
                runCatching { InetAddress.getAllByName(host) }.getOrDefault(emptyArray()).any { a ->
                    val b = a.address
                    a.isSiteLocalAddress || a.isLinkLocalAddress ||
                        (b.size == 4 && b[0] == 100.toByte() && (b[1].toInt() and 0xC0) == 0x40) ||
                        (b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC)
                }
            }
        }
    }
}
