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

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.model.EndurainViewModel
import com.health.openscale.sync.core.model.InfluxDbViewModel
import com.health.openscale.sync.core.model.SparkyFitnessViewModel
import com.health.openscale.sync.core.model.SyncDirection
import com.health.openscale.sync.core.model.WebhookViewModel
import com.health.openscale.sync.core.model.WgerViewModel
import com.health.openscale.sync.core.sync.MQTTSync
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

/**
 * Every sync scenario against every backend, end to end: the real service class, its real wire
 * code, and a destination that keeps state the way the real one does ([Remote]). After each
 * scenario the destination must show what openScale holds — per instant, or for day-keyed
 * destinations the latest measurement of each day; Health Connect leaves out imports the user has
 * not changed, since those are the source app's own records.
 *
 * openScale's side is driven the way the app drives it: [live] is SyncService reacting to
 * openScale's broadcast, [periodic] is PeriodicSyncWorker, [manualFullSync] the "Sync now" button.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SyncMatrixTest(private val backend: String) {

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun backends() = listOf(
            "Health Connect", "Wger", "MQTT", "InfluxDB", "Webhook", "Endurain", "SparkyFitness"
        ).map { arrayOf<Any>(it) }

        private val zone = ZoneId.systemDefault()

        /** A local time in December 2026, at second precision (MQTT's JSON dates drop millis). */
        fun at(day: Int, hour: Int): Long =
            LocalDate.of(2026, 12, day).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

        fun day(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
    }

    private lateinit var ctx: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var openScale: FakeDataProvider
    private lateinit var service: ServiceInterface
    private lateinit var remote: Remote

    /** What was seeded on the destination by another app, by time: an import still equal to it is unchanged. */
    private val foreign = HashMap<Long, Float>()
    private var nextId = 1

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        prefs = ctx.getSharedPreferences("matrix", Context.MODE_PRIVATE)
        openScale = FakeDataProvider(ctx, prefs)
        build(backend).let { (s, r) -> service = s; remote = r }
    }

    /** The real service for [name], wired to a fresh destination and to [openScale], connected. */
    private fun build(name: String): Pair<ServiceInterface, Remote> {
        val (service, remote) = when (name) {
            "Health Connect" -> HealthConnectRemote(ctx.packageName).let { r ->
                HealthConnectService(ctx, prefs, r.client) to r
            }
            "Wger" -> WgerRemote().let { r ->
                WgerService(ctx, prefs).also {
                    (it.viewModel() as WgerViewModel).apply { setWgerServer("${r.origin}/api/v2/"); setWgerApiToken("t") }
                } to r
            }
            "MQTT" -> MqttRemote().let { r ->
                MQTTService(ctx, prefs).also { s ->
                    // No broker in a unit test: hand the service a connected client, as connect() would.
                    MQTTService::class.java.getDeclaredField("mqttClient").apply { isAccessible = true }.set(s, r.client)
                    MQTTService::class.java.getDeclaredField("mqttSync").apply { isAccessible = true }.set(s, MQTTSync(r.client))
                } to r
            }
            "InfluxDB" -> InfluxRemote().let { r ->
                InfluxDbService(ctx, prefs).also {
                    (it.viewModel() as InfluxDbViewModel).apply { setUrl(r.origin); setOrg("o"); setBucket("b"); setToken("t") }
                } to r
            }
            "Webhook" -> WebhookRemote().let { r ->
                WebhookService(ctx, prefs).also { (it.viewModel() as WebhookViewModel).setUrl("${r.origin}/hook") } to r
            }
            "Endurain" -> EndurainRemote().let { r ->
                EndurainService(ctx, prefs).also {
                    (it.viewModel() as EndurainViewModel).apply {
                        setEndurainServer(r.origin)
                        saveTokens("access", "refresh", 3600, 86400)
                    }
                } to r
            }
            "SparkyFitness" -> SparkyRemote().let { r ->
                SparkyFitnessService(ctx, prefs).also {
                    (it.viewModel() as SparkyFitnessViewModel).apply { setServer(r.origin); setApiKey("k") }
                } to r
            }
            else -> error(name)
        }
        others += remote
        services += service
        service.openScaleDataService = openScale
        service.viewModel().apply {
            setSyncEnabled(true)
            setSelectedUserId(1)
            setSyncDirection(if (service.supportsInbound) SyncDirection.BOTH else SyncDirection.EXPORT)
            setConnectAvailable(true)
        }
        runBlocking {
            if (service is HealthConnectService) service.checkAllPermissionsGranted() else service.init()
        }
        return service to remote
    }

    /** Every destination built, closed after the test. */
    private val others = mutableListOf<Remote>()

    /** Every service built: the one under test, and a second one where a test adds it. */
    private val services = mutableListOf<ServiceInterface>()

    /** A second, importing backend next to the one under test: Health Connect, or MQTT for Health Connect. */
    private fun secondSource(): Remote = build(if (backend == "Health Connect") "MQTT" else "Health Connect").second

    @After
    fun tearDown() = others.forEach { it.close() }

    // --- Driving openScale and the app -----------------------------------------------------

    private fun m(time: Long, kg: Float, user: Int = 1) = OpenScaleMeasurement.fromValues(
        nextId++, user, Date(time), "",
        listOf(OpenScaleMeasurementValue("builtin.weight", "Weight", "kg", false, kg)), "manual"
    )

    private fun OpenScaleMeasurement.withWeight(kg: Float) = OpenScaleMeasurement.fromValues(
        id, userId, date, username,
        values.map { if (it.isBuiltin("WEIGHT")) it.copy(value = kg) else it }, source
    )

    private fun OpenScaleMeasurement.movedTo(time: Long) =
        OpenScaleMeasurement.fromValues(id, userId, Date(time), username, values, source)

    /** openScale changed a measurement and SyncService passes its broadcast on to every backend. */
    private suspend fun live(type: String, m: OpenScaleMeasurement) {
        if (type == "delete") openScale.measurements.remove(m.id) else openScale.put(m)
        for (s in services.filter { it.shouldSync(m.userId) }) s.submit(
            if (type == "delete") PendingOp("delete", id = m.id, userId = m.userId, dateMs = m.date.time)
            else s.pendingOp(type, m)
        )
    }

    private suspend fun liveClear(user: Int) {
        openScale.measurements.values.removeIf { it.userId == user }
        for (s in services) {
            s.forgetImports(user)
            if (s.shouldSync(user)) s.submit(PendingOp("clear", userId = user))
        }
    }

    /** One run of PeriodicSyncWorker: every backend imports first, then every backend exports. */
    private suspend fun periodic() {
        for (s in services.filter { it.importEnabled() }) {
            val r = s.runInbound(s.viewModel().selectedUserId.value)
            assertTrue("${s.viewModel().getName()} inbound: $r", r is SyncResult.Success)
        }
        val all = openScale.getUsers().flatMap { openScale.getMeasurements(it) }
        for (s in services.filter { it.exportEnabled() }) {
            val selected = s.viewModel().selectedUserId.value
            val r = s.reconcile(if (s.isMultiUser) all else all.filter { it.userId == selected })
            assertTrue("${s.viewModel().getName()} reconcile: $r", r is SyncResult.Success)
        }
    }

    private suspend fun manualFullSync() {
        assertTrue("$backend full sync failed", service.runFullSync() != null)
    }

    private fun seed(time: Long, kg: Float, on: Remote = remote) {
        foreign[time] = kg
        on.seedForeign(1, time, kg)
    }

    // --- Expectation ------------------------------------------------------------------------

    /** Imported from the backend under test and not changed since: its source's record, not ours. */
    private fun isUnchangedImport(m: OpenScaleMeasurement) =
        m.source == "provider:${ctx.packageName}/${service.viewModel().getName()}" && foreign[m.date.time] == m.weight

    private fun expected(user: Int): Map<String, Float> {
        if (!service.isMultiUser && user != service.viewModel().selectedUserId.value) return emptyMap()
        val ms = openScale.measurements.values.filter { it.userId == user }
            .filterNot { !service.exportsUnchangedImports && isUnchangedImport(it) }
        return if (remote.byDay) ms.groupBy { day(it.date.time) }.mapValues { (_, d) -> d.maxBy { it.date.time }.weight }
        else ms.associate { it.date.time.toString() to it.weight }
    }

    private fun assertBackendShowsOpenScale(user: Int = 1) {
        assertEquals("$backend, user $user", expected(user), remote.ours(user))
        assertEquals("$backend: ops still outstanding", 0, service.pendingRetryCount())
    }

    private fun openScaleWeights() = openScale.measurements.values.sortedBy { it.date }.map { it.weight }

    // --- Real-time path ---------------------------------------------------------------------

    @Test
    fun insert() = runTest {
        live("insert", m(at(10, 8), 80.5f))
        assertBackendShowsOpenScale()
    }

    @Test
    fun update_replacesTheValueWithoutADuplicate() = runTest {
        val a = m(at(10, 8), 80.5f)
        live("insert", a)
        live("update", a.withWeight(79.5f))
        assertBackendShowsOpenScale()
    }

    @Test
    fun timeChange_movesIt() = runTest {
        val a = m(at(10, 8), 80.5f)
        live("insert", a)
        live("update", a.movedTo(at(11, 9)))
        assertBackendShowsOpenScale()
    }

    @Test
    fun delete() = runTest {
        val a = m(at(10, 8), 80.5f)
        live("insert", a)
        live("insert", m(at(11, 8), 81f))
        live("delete", a)
        assertBackendShowsOpenScale()
    }

    @Test
    fun clear() = runTest {
        live("insert", m(at(10, 8), 80.5f))
        live("insert", m(at(11, 8), 81f))
        val before = remote.ours(1)
        liveClear(1)
        // SparkyFitness cannot tell our check-in values from the user's own, so clear leaves them (by design).
        if (backend == "SparkyFitness") assertEquals(before, remote.ours(1)) else assertBackendShowsOpenScale()
    }

    @Test
    fun sameDay_deletingOne_keepsTheOther() = runTest {
        live("insert", m(at(10, 8), 80.5f))
        val evening = m(at(10, 20), 81f)
        live("insert", evening)
        live("delete", evening)
        assertBackendShowsOpenScale()
    }

    @Test
    fun sameDay_editingTheEarlierOne_keepsTheLatestOnTheDay() = runTest {
        val morning = m(at(10, 8), 80.5f)
        live("insert", morning)
        live("insert", m(at(10, 20), 81f))
        live("update", morning.withWeight(79.5f))
        assertBackendShowsOpenScale()
    }

    @Test
    fun offline_opsAreReplayedOnceReachable() = runTest {
        val a = m(at(10, 8), 80.5f)
        live("insert", a)
        remote.offline = true
        live("update", a.withWeight(79.5f))
        live("insert", m(at(11, 8), 81f))
        live("delete", a)
        assertTrue("$backend: nothing queued while offline", service.pendingRetryCount() > 0)
        remote.offline = false
        service.retryPending()
        assertBackendShowsOpenScale()
    }

    // --- Periodic and manual sync -----------------------------------------------------------

    @Test
    fun periodic_exportsWhatWasNeverSent() = runTest {
        openScale.put(m(at(9, 8), 80.5f), m(at(10, 8), 81f), m(at(10, 20), 81.5f))
        periodic()
        assertBackendShowsOpenScale()
    }

    @Test
    fun periodic_healsAMissedDelete() = runTest {
        val a = m(at(10, 8), 80.5f)
        live("insert", a)
        live("insert", m(at(11, 8), 81f))
        openScale.measurements.remove(a.id)   // the broadcast never reached sync
        periodic()
        assertBackendShowsOpenScale()
    }

    @Test
    fun periodic_healsAMissedEdit() = runTest {
        val a = m(at(10, 8), 80.5f)
        live("insert", a)
        openScale.put(a.withWeight(79.5f))
        periodic()
        assertBackendShowsOpenScale()
    }

    @Test
    fun periodic_twice_changesNothing() = runTest {
        openScale.put(m(at(9, 8), 80.5f), m(at(10, 8), 81f))
        periodic()
        val first = remote.ours(1)
        periodic()
        assertEquals(first, remote.ours(1))
        assertBackendShowsOpenScale()
    }

    @Test
    fun manualFullSync_restoresWhatTheDestinationLost() = runTest {
        live("insert", m(at(9, 8), 80.5f))
        live("insert", m(at(10, 8), 81f))
        remote.wipe()
        manualFullSync()
        assertBackendShowsOpenScale()
    }

    @Test
    fun users_eachBackendGetsTheUsersItServes() = runTest {
        live("insert", m(at(10, 8), 80.5f, user = 1))
        live("insert", m(at(10, 9), 60.5f, user = 2))
        periodic()
        assertBackendShowsOpenScale(1)
        if (service.isMultiUser) assertBackendShowsOpenScale(2)
    }

    // --- Import (backends that read back) ---------------------------------------------------

    @Test
    fun import_bringsAForeignReadingIn_withoutEchoingIt() = runTest {
        assumeTrue(service.supportsInbound)
        seed(at(9, 7), 80.5f)
        periodic()
        assertEquals(listOf(80.5f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun import_twice_staysOneMeasurement() = runTest {
        assumeTrue(service.supportsInbound)
        seed(at(9, 7), 80.5f)
        periodic()
        periodic()
        assertEquals(listOf(80.5f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun editedImport_goesOut_andSurvivesTheNextImport() = runTest {
        assumeTrue(service.supportsInbound)
        seed(at(9, 7), 80.5f)
        periodic()
        live("update", openScale.measurements.values.single().withWeight(65f))
        periodic()
        assertEquals(listOf(65f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun deletedImport_staysDeleted() = runTest {
        assumeTrue(service.supportsInbound)
        seed(at(9, 7), 80.5f)
        periodic()
        live("delete", openScale.measurements.values.single())
        periodic()
        assertEquals(emptyList<Float>(), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun clear_thenImportBringsEverythingBackIn() = runTest {
        assumeTrue(service.supportsInbound)
        seed(at(9, 7), 80.5f)
        periodic()
        liveClear(1)
        periodic()
        // wger's clear deletes every entry there, the foreign ones included: nothing left to import.
        assertEquals(if (backend == "Wger") emptyList() else listOf(80.5f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun lostImportLedger_stillNoEcho() = runTest {
        assumeTrue(service.supportsInbound)
        seed(at(9, 7), 80.5f)
        periodic()
        ctx.getSharedPreferences("inbound_origin_${service.viewModel().getName()}", Context.MODE_PRIVATE)
            .edit().clear().commit()
        periodic()
        assertEquals(listOf(80.5f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun ownAndImported_sideBySide() = runTest {
        assumeTrue(service.supportsInbound)
        live("insert", m(at(10, 8), 81f))
        seed(at(9, 7), 80.5f)
        periodic()
        assertEquals(listOf(80.5f, 81f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    // --- Sync direction (backends that read back) ---------------------------------------------

    @Test
    fun importOnly_bringsIn_butSendsNothing() = runTest {
        assumeTrue(service.supportsInbound)
        service.viewModel().setSyncDirection(SyncDirection.IMPORT)
        live("insert", m(at(10, 8), 81f))
        seed(at(9, 7), 80.5f)
        periodic()
        assertEquals(listOf(80.5f, 81f), openScaleWeights())
        assertEquals(emptyMap<String, Float>(), remote.ours(1))
    }

    @Test
    fun exportOnly_sendsOut_butBringsNothingIn() = runTest {
        assumeTrue(service.supportsInbound)
        service.viewModel().setSyncDirection(SyncDirection.EXPORT)
        seed(at(9, 7), 80.5f)
        live("insert", m(at(10, 8), 81f))
        periodic()
        assertEquals(listOf(81f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    // --- Two backends in one run ---------------------------------------------------------------

    @Test
    fun importFromAnotherBackend_goesOutHere_inTheSameRun() = runTest {
        seed(at(9, 7), 80.5f, on = secondSource())
        periodic()
        assertEquals(listOf(80.5f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun importFromAnotherBackend_editedHere_reachesThisBackend() = runTest {
        seed(at(9, 7), 80.5f, on = secondSource())
        periodic()
        live("update", openScale.measurements.values.single().withWeight(65f))
        periodic()
        assertEquals(listOf(65f), openScaleWeights())
        assertBackendShowsOpenScale()
    }

    @Test
    fun importFromAnotherBackend_deletedHere_staysDeleted() = runTest {
        seed(at(9, 7), 80.5f, on = secondSource())
        periodic()
        live("delete", openScale.measurements.values.single())
        periodic()
        assertEquals(emptyList<Float>(), openScaleWeights())
        assertBackendShowsOpenScale()
    }
}
