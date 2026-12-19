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

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.aggregate.AggregationResultGroupedByDuration
import androidx.health.connect.client.aggregate.AggregationResultGroupedByPeriod
import androidx.health.connect.client.response.ChangesResponse
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.InsertRecordsResponse
import androidx.health.connect.client.response.ReadRecordResponse
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Mass
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.hivemq.client.mqtt.MqttClientState
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5SubscribeBuilder
import com.hivemq.client.mqtt.mqtt5.message.unsubscribe.Mqtt5UnsubscribeBuilder
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.Optional
import java.util.TimeZone
import java.util.UUID
import kotlin.reflect.KClass

/**
 * A stand-in for one sync destination that keeps state the way the real one does, so a test can
 * ask what a user would see there after a sequence of sync operations.
 */
abstract class Remote {
    /** Keyed by calendar day (one value per day) rather than by instant. */
    open val byDay: Boolean = false

    /** When set, every request fails the way an unreachable server does. */
    @Volatile var offline = false

    /** What this app has put there for [user] as the destination shows it now: key → kg. */
    abstract fun ours(user: Int): Map<String, Float>

    /** A reading another app or client put there. Inbound destinations only. */
    open fun seedForeign(user: Int, timeMs: Long, kg: Float): Unit = error("no inbound")

    /** Data loss on the receiving side: server reinstalled, database wiped, broker restarted. */
    abstract fun wipe()

    open fun close() {}
}

/** A destination behind a real local HTTP server, so the backend's own OkHttp/Retrofit stack runs. */
abstract class HttpRemote : Remote() {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    protected val gson = Gson()

    val origin: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val query = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
            val (code, response) = if (offline) 503 to "offline" else synchronized(this) {
                runCatching { handle(ex.requestMethod, ex.requestURI.path, query, body, ex.requestHeaders) }
                    .getOrElse { 500 to "${it.message}" }
            }
            ex.responseHeaders.add("Content-Type", "application/json")
            if (code == 204) {
                ex.sendResponseHeaders(204, -1)
            } else {
                val bytes = response.toByteArray()
                ex.sendResponseHeaders(code, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
    }

    protected abstract fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String>

    /** [handle] for a remote that reads request headers too. */
    protected open fun handle(
        method: String, path: String, query: Map<String, String>, body: String, headers: Headers
    ): Pair<Int, String> = handle(method, path, query, body)

    protected fun json(body: String): JsonObject = JsonParser.parseString(body).asJsonObject

    override fun close() = server.stop(0)
}

/**
 * wger's weight entry API: any number of entries per day, matched by their date-time. wger keeps no
 * data origin, so the test remembers which entries this app wrote (created or patched).
 */
class WgerRemote : HttpRemote() {
    private class Entry(val id: String, var date: String, var weight: Float, var ours: Boolean = true)
    private val entries = mutableListOf<Entry>()

    private fun ms(date: String) = OffsetDateTime.parse(date).toInstant().toEpochMilli()

    override fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> {
        val p = path.removePrefix("/api/v2/").trimEnd('/')
        return when {
            p == "userprofile" -> 200 to """{"weight_unit":"kg"}"""
            p == "weightentry" && method == "GET" -> {
                var list = entries.sortedBy { ms(it.date) }
                query["date__gte"]?.let { g -> list = list.filter { ms(it.date) >= ms(g) } }
                query["date__lt"]?.let { l -> list = list.filter { ms(it.date) < ms(l) } }
                val offset = query["offset"]?.toInt() ?: 0
                val page = list.drop(offset).take(query["limit"]?.toInt() ?: list.size)
                val next = if (offset + page.size < list.size) "next" else null
                200 to gson.toJson(mapOf(
                    "count" to list.size, "next" to next,
                    "results" to page.map { mapOf("id" to it.id, "date" to it.date, "weight" to it.weight) }
                ))
            }
            p == "weightentry" && method == "POST" -> {
                val o = json(body)
                entries += Entry(UUID.randomUUID().toString(), o["date"].asString, o["weight"].asFloat)
                201 to "{}"
            }
            p.startsWith("weightentry/") && method == "PATCH" -> {
                val e = entries.firstOrNull { it.id == p.removePrefix("weightentry/") } ?: return 404 to "{}"
                val o = json(body)
                o["date"]?.let { e.date = it.asString }
                o["weight"]?.let { e.weight = it.asFloat }
                e.ours = true
                200 to "{}"
            }
            p.startsWith("weightentry/") && method == "DELETE" ->
                if (entries.removeIf { it.id == p.removePrefix("weightentry/") }) 204 to "" else 404 to "{}"
            else -> 404 to "{}"
        }
    }

    override fun ours(user: Int) = synchronized(this) {
        entries.filter { it.ours }.associate { ms(it.date).toString() to it.weight }
    }

    override fun seedForeign(user: Int, timeMs: Long, kg: Float) = synchronized(this) {
        entries += Entry(
            UUID.randomUUID().toString(),
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(timeMs), ZoneId.systemDefault()).toString(), kg,
            ours = false
        )
    }

    override fun wipe() = synchronized(this) { entries.clear() }
}

/** InfluxDB v2: points keyed by series (user tag) and time, deletes by time range and predicate. */
class InfluxRemote : HttpRemote() {
    private val points = HashMap<Pair<Int, Long>, Float>()

    override fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> =
        when (path) {
            "/ping" -> 204 to ""
            "/api/v2/write" -> {
                body.lines().filter { it.isNotBlank() }.forEach { line ->
                    val (series, fields, ts) = line.split(' ')
                    val user = series.split(',').first { it.startsWith("user_id=") }.substringAfter('=').toInt()
                    val weight = fields.split(',').first { it.startsWith("weight=") }.substringAfter('=').toFloat()
                    points[user to ts.toLong() / 1_000_000L] = weight
                }
                204 to ""
            }
            "/api/v2/delete" -> {
                val o = json(body)
                val start = Instant.parse(o["start"].asString).toEpochMilli()
                val stop = Instant.parse(o["stop"].asString).toEpochMilli()
                val user = Regex("user_id=\"(\\d+)\"").find(o["predicate"].asString)!!.groupValues[1].toInt()
                points.keys.removeIf { (u, t) -> u == user && t >= start && t < stop }
                204 to ""
            }
            else -> 404 to "{}"
        }

    override fun ours(user: Int) = synchronized(this) {
        points.filterKeys { it.first == user }.mapKeys { it.key.second.toString() }
    }

    override fun wipe() = synchronized(this) { points.clear() }
}

/** A webhook receiver that keeps its own copy by replaying every event it was sent. */
class WebhookRemote : HttpRemote() {
    private val events = mutableListOf<JsonObject>()
    private val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    override fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> {
        events += json(body)
        return 200 to "{}"
    }

    override fun ours(user: Int): Map<String, Float> = synchronized(this) {
        val state = HashMap<String, Float>()
        fun put(m: JsonObject) {
            if (m["userId"].asInt == user) state[utc.parse(m["date"].asString)!!.time.toString()] = m["weight"].asFloat
        }
        for (e in events) when (e["event"]?.asString) {
            "insert", "update" -> if (e.has("measurements")) e["measurements"].asJsonArray.forEach { put(it.asJsonObject) } else put(e)
            "delete" -> if (e["userId"].asInt == user) state.remove(utc.parse(e["date"].asString)!!.time.toString())
            "clear" -> if (e["userId"].asInt == user) state.clear()
        }
        state
    }

    override fun wipe() = synchronized(this) { events.clear() }
}

/**
 * Endurain: one weight record per calendar day under a UUID id. POST only creates (a taken date is
 * 409); PATCH and DELETE name the record by id and must carry its version as `If-Match`.
 */
class EndurainRemote : HttpRemote() {
    override val byDay = true
    private class Record(val date: String, var weight: Float, var version: Int = 1)
    private val records = linkedMapOf<String, Record>()

    override fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> =
        error("Endurain reads headers")

    override fun handle(
        method: String, path: String, query: Map<String, String>, body: String, headers: Headers
    ): Pair<Int, String> {
        val p = path.removePrefix("/api/v1/")
        val id = p.removePrefix("health/weight/")
        val record = records[id]
        // A write to a record needs its version: 428 without If-Match, 412 for another one.
        val failedPrecondition = record?.let {
            when (headers.getFirst("If-Match")) {
                null -> 428
                "\"${it.version}\"" -> null
                else -> 412
            }
        }
        return when {
            p == "health/weight" && method == "GET" -> {
                val size = query["num_records"]?.toInt() ?: 25
                val page = query["page_number"]?.toInt() ?: 1
                val matching = records.entries.filter { (_, r) ->
                    query["start_date"]?.let { r.date >= it } != false && query["end_date"]?.let { r.date <= it } != false
                }
                val slice = matching.drop((page - 1) * size).take(size)
                200 to gson.toJson(mapOf(
                    "total" to matching.size, "page" to page, "num_records" to size,
                    "items" to slice.map { (key, r) -> mapOf("id" to key, "date" to r.date, "version" to r.version) }
                ))
            }
            p == "health/weight" && method == "POST" -> {
                val o = json(body)
                val date = o["date"].asString
                if (records.values.any { it.date == date }) 409 to """{"detail":"date taken"}"""
                else {
                    val newId = UUID.randomUUID().toString()
                    records[newId] = Record(date, o["weight_kg"].asFloat)
                    201 to gson.toJson(mapOf("id" to newId, "date" to date, "version" to 1))
                }
            }
            p.startsWith("health/weight/") && method == "PATCH" -> when {
                record == null -> 404 to "{}"
                failedPrecondition != null -> failedPrecondition to "{}"
                else -> {
                    json(body)["weight_kg"]?.takeUnless { it.isJsonNull }?.let { record.weight = it.asFloat }
                    record.version++
                    200 to gson.toJson(mapOf("id" to id, "date" to record.date, "version" to record.version))
                }
            }
            p.startsWith("health/weight/") && method == "DELETE" -> when {
                record == null -> 404 to "{}"
                failedPrecondition != null -> failedPrecondition to "{}"
                else -> { records.remove(id); 204 to "" }
            }
            else -> 404 to "{}"
        }
    }

    override fun ours(user: Int) = synchronized(this) { records.values.associate { it.date to it.weight } }

    override fun wipe() = synchronized(this) { records.clear() }
}

/** SparkyFitness: one check-in row per day (column upsert, null clears) plus custom entries. */
class SparkyRemote : HttpRemote() {
    override val byDay = true
    private val rows = sortedMapOf<String, MutableMap<String, Float>>()
    private val categories = mutableListOf<Pair<String, String>>()
    private class Entry(val id: String, val category: String, var value: Float, val date: String, val source: String)
    private val entries = mutableListOf<Entry>()

    override fun handle(method: String, path: String, query: Map<String, String>, body: String): Pair<Int, String> {
        val p = path.removePrefix("/api/measurements/")
        return when {
            p == "check-in" && method == "POST" -> {
                val o = json(body)
                val row = rows.getOrPut(o["entry_date"].asString) { HashMap() }
                o.entrySet().filter { it.key != "entry_date" }.forEach { (k, v) ->
                    if (v.isJsonNull) row.remove(k) else row[k] = v.asFloat
                }
                200 to "{}"
            }
            p.startsWith("check-in-measurements-range/") -> {
                val (start, end) = p.removePrefix("check-in-measurements-range/").split('/')
                200 to gson.toJson(rows.keys.filter { it in start..end }.map { mapOf("entry_date" to it) })
            }
            p == "custom-categories" && method == "GET" ->
                200 to gson.toJson(categories.map { mapOf("id" to it.first, "name" to it.second) })
            p == "custom-categories" && method == "POST" -> {
                val id = UUID.randomUUID().toString()
                categories += id to json(body)["name"].asString
                201 to gson.toJson(mapOf("id" to id))
            }
            p == "custom-entries" && method == "POST" -> {
                val o = json(body)
                val category = o["category_id"].asString
                val date = o["entry_date"].asString
                val source = o["source"].asString
                entries.firstOrNull { it.category == category && it.date == date && it.source == source }
                    ?.let { it.value = o["value"].asFloat }
                    ?: run { entries += Entry(UUID.randomUUID().toString(), category, o["value"].asFloat, date, source) }
                200 to "{}"
            }
            p == "custom-entries" && method == "GET" ->
                200 to gson.toJson(entries.map { mapOf("id" to it.id, "source" to it.source) })
            p.startsWith("custom-entries/") && method == "GET" -> {
                val date = p.removePrefix("custom-entries/")
                200 to gson.toJson(entries.filter { it.date == date }.map { mapOf("id" to it.id, "source" to it.source) })
            }
            p.startsWith("custom-entries/") && method == "DELETE" ->
                if (entries.removeIf { it.id == p.removePrefix("custom-entries/") }) 200 to "{}" else 404 to "{}"
            else -> 404 to "{}"
        }
    }

    override fun ours(user: Int) = synchronized(this) {
        rows.filterValues { "weight" in it }.mapValues { it.value.getValue("weight") }
    }

    override fun wipe() = synchronized(this) { rows.clear(); categories.clear(); entries.clear() }
}

/**
 * Health Connect: records carry the writing app as their data origin, a write with a known
 * clientRecordId replaces that app's record, and an app can only delete its own records.
 */
class HealthConnectRemote(private val ownPackage: String) : Remote() {
    private val records = mutableListOf<Record>()

    private fun timeOf(r: Record) = r.javaClass.getMethod("getTime").invoke(r) as Instant
    private fun originOf(r: Record) = r.metadata.dataOrigin.packageName

    private fun setOrigin(r: Record, pkg: String) {
        Metadata::class.java.getDeclaredField("dataOrigin").apply { isAccessible = true }
            .set(r.metadata, DataOrigin(pkg))
    }

    val client: HealthConnectClient = object : HealthConnectClient {
        override val features = object : HealthConnectFeatures {
            override fun getFeatureStatus(feature: Int) = HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE
        }

        override val permissionController = object : PermissionController {
            override suspend fun getGrantedPermissions(): Set<String> = TYPES.flatMap {
                listOf(HealthPermission.getReadPermission(it), HealthPermission.getWritePermission(it))
            }.toSet()
            override suspend fun revokeAllPermissions() {}
        }

        override suspend fun insertRecords(records: List<Record>): InsertRecordsResponse = synchronized(this@HealthConnectRemote) {
            if (offline) throw IOException("Health Connect unavailable")
            records.forEach { r ->
                setOrigin(r, ownPackage)
                this@HealthConnectRemote.records.removeIf {
                    it::class == r::class && originOf(it) == ownPackage &&
                        it.metadata.clientRecordId == r.metadata.clientRecordId
                }
                this@HealthConnectRemote.records += r
            }
            InsertRecordsResponse(records.map { it.metadata.clientRecordId.orEmpty() })
        }

        override suspend fun deleteRecords(recordType: KClass<out Record>, timeRangeFilter: TimeRangeFilter) =
            synchronized(this@HealthConnectRemote) {
                if (offline) throw IOException("Health Connect unavailable")
                val start = timeRangeFilter.startTime ?: Instant.MIN
                val end = timeRangeFilter.endTime ?: Instant.MAX
                records.removeIf {
                    recordType.isInstance(it) && originOf(it) == ownPackage &&
                        !timeOf(it).isBefore(start) && timeOf(it).isBefore(end)
                }
                Unit
            }

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> =
            synchronized(this@HealthConnectRemote) {
                if (offline) throw IOException("Health Connect unavailable")
                val start = request.timeRangeFilter.startTime ?: Instant.MIN
                val end = request.timeRangeFilter.endTime ?: Instant.MAX
                val page = records.filter {
                    request.recordType.isInstance(it) && !timeOf(it).isBefore(start) && timeOf(it).isBefore(end)
                }
                ReadRecordsResponse(page as List<T>, null)
            }

        override suspend fun updateRecords(records: List<Record>) = error("not used")
        override suspend fun deleteRecords(
            recordType: KClass<out Record>, recordIdsList: List<String>, clientRecordIdsList: List<String>
        ) = error("not used")
        override suspend fun <T : Record> readRecord(recordType: KClass<T>, recordId: String): ReadRecordResponse<T> = error("not used")
        override suspend fun aggregate(request: AggregateRequest): AggregationResult = error("not used")
        override suspend fun aggregateGroupByDuration(request: AggregateGroupByDurationRequest): List<AggregationResultGroupedByDuration> = error("not used")
        override suspend fun aggregateGroupByPeriod(request: AggregateGroupByPeriodRequest): List<AggregationResultGroupedByPeriod> = error("not used")
        override suspend fun getChangesToken(request: ChangesTokenRequest): String = error("not used")
        override suspend fun getChanges(changesToken: String): ChangesResponse = error("not used")
    }

    /** Only the weight records this app wrote — what openScale put into Health Connect. */
    override fun ours(user: Int) = synchronized(this) {
        records.filterIsInstance<WeightRecord>().filter { originOf(it) == ownPackage }
            .associate { it.time.toEpochMilli().toString() to it.weight.inKilograms.toFloat() }
    }

    override fun seedForeign(user: Int, timeMs: Long, kg: Float) = synchronized(this) {
        val r = WeightRecord(Instant.ofEpochMilli(timeMs), null, Mass.kilograms(kg.toDouble()), Metadata.manualEntry())
        setOrigin(r, "com.withings.wiscale2")
        records += r
    }

    /** The user deleted openScale's data in the Health Connect settings. */
    override fun wipe() = synchronized(this) { records.removeIf { originOf(it) == ownPackage }; Unit }

    companion object {
        private val TYPES = listOf(
            WeightRecord::class, BodyFatRecord::class, BodyWaterMassRecord::class,
            BoneMassRecord::class, LeanBodyMassRecord::class, BasalMetabolicRateRecord::class
        )
    }
}

/**
 * An MQTT broker with one consumer that keeps a copy: it starts from the latest retained history
 * snapshot and applies the insert/update/delete/clear events published after it. Other clients'
 * readings sit as retained messages on the inbound tree, and every subscription gets them again.
 */
class MqttRemote : Remote() {
    private class Msg(val topic: String, val payload: String)
    private val published = mutableListOf<Msg>()
    private val inbound = mutableListOf<Msg>()
    private val gson = Gson()

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(type: Class<T>, handler: (Method, Array<Any?>) -> Any? = { _, _ -> null }): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, m, args ->
            when (m.name) {
                "toString" -> type.simpleName
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.get(0)
                else -> handler(m, args ?: emptyArray()) ?: when {
                    m.returnType == Optional::class.java -> Optional.empty<Any>()
                    m.returnType == Boolean::class.javaPrimitiveType -> false
                    m.returnType.isInterface -> proxy(m.returnType)
                    else -> null
                }
            }
        } as T

    private fun builder(vararg steps: Class<*>): Any =
        Proxy.newProxyInstance(steps[0].classLoader, steps) { self, m, _ ->
            if (m.returnType.isInstance(self)) self else null
        }

    val client: Mqtt5BlockingClient = proxy(Mqtt5BlockingClient::class.java) { m, args ->
        when (m.name) {
            "getState" -> MqttClientState.CONNECTED
            "publish" -> synchronized(this) {
                if (offline) throw IllegalStateException("broker unreachable")
                val p = args[0] as Mqtt5Publish
                published += Msg(p.topic.toString(), String(p.payloadAsBytes))
                null
            }
            // Fluent builders: each step returns the builder itself, typed as the next step.
            "subscribeWith" -> builder(Mqtt5SubscribeBuilder.Send.Start::class.java, Mqtt5SubscribeBuilder.Send.Start.Complete::class.java, Mqtt5SubscribeBuilder.Send.Complete::class.java)
            "unsubscribeWith" -> builder(Mqtt5UnsubscribeBuilder.Send.Start::class.java, Mqtt5UnsubscribeBuilder.Send.Complete::class.java)
            "publishes" -> {
                val pending = synchronized(this) { ArrayDeque(inbound) }
                proxy(Mqtt5BlockingClient.Mqtt5Publishes::class.java) { r, _ ->
                    if (r.name != "receive") null
                    else Optional.ofNullable(pending.removeFirstOrNull()?.let {
                        Mqtt5Publish.builder().topic(it.topic).payload(it.payload.toByteArray()).retain(true).build()
                    })
                }
            }
            else -> null
        }
    }

    override fun ours(user: Int): Map<String, Float> = synchronized(this) {
        var state = HashMap<String, Float>()
        for (msg in published) {
            val parts = msg.topic.removePrefix("openScaleSync/").split('/')
            if (parts.size != 3 || parts[0] != "$user" || parts[1] != "measurements") continue
            when (parts[2]) {
                "history" -> {
                    val o = JsonParser.parseString(msg.payload).asJsonObject
                    val col = o["fields"].asJsonArray.map { it.asString }.indexOf("weight")
                    state = HashMap(o["rows"].asJsonArray.associate {
                        val row = it.asJsonArray
                        row[0].asLong.toString() to row[col].asFloat
                    })
                }
                "insert", "update" -> gson.fromJson(msg.payload, OpenScaleMeasurement::class.java)
                    .let { state[it.date.time.toString()] = it.weight }
                "delete" -> state.remove(
                    gson.fromJson(JsonParser.parseString(msg.payload).asJsonObject["dateTime"], Date::class.java).time.toString()
                )
                "clear" -> state.clear()
            }
        }
        state
    }

    override fun seedForeign(user: Int, timeMs: Long, kg: Float) = synchronized(this) {
        inbound += Msg("openScaleSync/inbound/$user/scale", """{"date":$timeMs,"weight":$kg}""")
    }

    override fun wipe() = synchronized(this) { published.clear() }
}
