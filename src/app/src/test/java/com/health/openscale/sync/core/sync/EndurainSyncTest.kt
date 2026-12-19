/*
 *  Copyright (C) 2026  Dany Mestas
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
package com.health.openscale.sync.core.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Covers [EndurainSync.buildWeightRequest] — the openScale-values → Endurain-weight-body mapping.
 * Pure logic, no network. Verifies kg conversion for masses, %-passthrough, null omission, that no
 * forbidden keys (bmi/source) are emitted, and that numbers are serialized as JSON numbers.
 */
class EndurainSyncTest {

    // UTC so the formatted calendar date is deterministic regardless of the test host's zone.
    private val dateOnly = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val gson = Gson()

    private fun mv(key: String, unit: String, value: Float) =
        OpenScaleMeasurementValue("builtin.${key.lowercase()}", key, unit, false, value)

    private fun measurement(values: List<OpenScaleMeasurementValue>) =
        OpenScaleMeasurement.fromValues(1, 1, Date(0L), "alice", values)

    @Test
    fun fullMapping_massesInKg_percentagesPassThrough() {
        val m = measurement(listOf(
            mv("WEIGHT", "kg", 80f),
            mv("BODY_FAT", "%", 20f),
            mv("WATER", "%", 55f),
            mv("MUSCLE", "%", 40f),   // % → kg via weight
            mv("BONE", "kg", 3.2f),   // already kg → direct
            mv("VISCERAL_FAT", "", 9f)
        ))

        val req = EndurainSync.buildWeightRequest(m, dateOnly)

        assertEquals("1970-01-01", req.date)
        assertEquals(80f, req.weight!!, 0.0001f)
        assertEquals(20f, req.bodyFat!!, 0.0001f)
        assertEquals(55f, req.bodyWater!!, 0.0001f)
        assertEquals(32f, req.muscleMass!!, 0.0001f)   // 80 * 40 / 100
        assertEquals(3.2f, req.boneMass!!, 0.0001f)
        assertEquals(9f, req.visceralFat!!, 0.0001f)
    }

    @Test
    fun muscleAlreadyKg_passesThrough_boneAsPercentConverted() {
        val m = measurement(listOf(
            mv("WEIGHT", "kg", 100f),
            mv("MUSCLE", "kg", 45f),  // already kg → direct
            mv("BONE", "%", 3f)       // % → kg via weight
        ))

        val req = EndurainSync.buildWeightRequest(m, dateOnly)

        assertEquals(45f, req.muscleMass!!, 0.0001f)
        assertEquals(3f, req.boneMass!!, 0.0001f)   // 100 * 3 / 100
    }

    @Test
    fun absentMetrics_areNull() {
        val m = measurement(listOf(mv("WEIGHT", "kg", 70f)))
        val req = EndurainSync.buildWeightRequest(m, dateOnly)

        assertEquals(70f, req.weight!!, 0.0001f)
        assertNull(req.bodyFat)
        assertNull(req.bodyWater)
        assertNull(req.muscleMass)
        assertNull(req.boneMass)
        assertNull(req.visceralFat)
    }

    @Test
    fun json_omitsNulls_hasNoForbiddenKeys_usesNumbers() {
        val m = measurement(listOf(mv("WEIGHT", "kg", 70f)))
        val json = gson.toJson(EndurainSync.buildWeightRequest(m, dateOnly))

        // present + numeric (not a quoted string)
        assertTrue(json.contains("\"weight_kg\":70"))
        assertFalse(json.contains("\"weight_kg\":\""))
        // absent optionals omitted (Gson drops nulls)
        assertFalse(json.contains("body_fat"))
        assertFalse(json.contains("muscle_mass"))
        assertFalse(json.contains("visceral_fat"))
        // never sent: server auto-calcs bmi; a client cannot set the source
        assertFalse(json.contains("bmi"))
        assertFalse(json.contains("source"))
    }

    @Test
    fun patch_sendsAbsentMetricsAsNull_withoutDate() {
        val req = EndurainSync.WeightRequest(date = "2026-12-15", weight = 70f, bodyFat = 20f)
        val json = gson.fromJson(EndurainSync.buildWeightPatch(req), JsonObject::class.java)

        assertEquals(70f, json["weight_kg"].asFloat, 0.0001f)
        assertEquals(20f, json["body_fat_percent"].asFloat, 0.0001f)
        for (key in listOf("body_water_percent", "muscle_mass_kg", "bone_mass_kg", "visceral_fat")) {
            assertTrue(key, json.has(key) && json[key].isJsonNull)
        }
        assertFalse(json.has("date"))
    }

    @Test
    fun patch_leavesOutMissingWeight_whichCannotBeCleared() {
        val req = EndurainSync.WeightRequest(date = "2026-12-15", bodyFat = 20f)
        val json = gson.fromJson(EndurainSync.buildWeightPatch(req), JsonObject::class.java)

        assertFalse(json.has("weight_kg"))
    }

    // --- Wire protocol against a fake server --------------------------------------------

    @Test
    fun login_sendsPkceChallenge_thenExchangesSessionWithItsVerifier() = runTest {
        val server = FakeServer(
            "POST /api/v1/auth/login" to (200 to """{"next_step":"exchange","session_id":"$SESSION","device_id":"$DEVICE"}"""),
            "POST /api/v1/auth/sessions/$SESSION/tokens" to (200 to tokens("a1", "r1"))
        )
        val store = MemoryTokenStore()

        val result = EndurainSync(ORIGIN, store, server).login("alice", "secret")

        assertEquals(EndurainSync.LoginResult.Success, result)
        val login = form(server.requests[0].body)
        assertEquals("alice", login["username"])
        assertEquals("secret", login["password"])
        assertEquals("S256", login["code_challenge_method"])
        assertEquals("mobile", server.requests[0].request.header("X-Client-Type"))

        val verifier = gson.fromJson(server.requests[1].body, JsonObject::class.java)["code_verifier"].asString
        assertTrue(verifier.length in 43..128)
        assertEquals(login["code_challenge"], EndurainSync.Pkce.challengeOf(verifier))

        assertEquals("a1", store.access)
        assertEquals("r1", store.refresh)
        assertEquals(DEVICE, store.device)
    }

    @Test
    fun login_withMfa_verifiesWithChallenge_thenExchangesWithTheSameVerifier() = runTest {
        val server = FakeServer(
            "POST /api/v1/auth/login" to (200 to """{"next_step":"mfa","mfa_challenge":"$CHALLENGE","methods":["totp"]}"""),
            "POST /api/v1/auth/mfa/verify" to (200 to """{"next_step":"exchange","session_id":"$SESSION"}"""),
            "POST /api/v1/auth/sessions/$SESSION/tokens" to (200 to tokens("a1", "r1"))
        )
        val store = MemoryTokenStore()
        val sync = EndurainSync(ORIGIN, store, server)

        val pending = sync.login("alice", "secret") as EndurainSync.LoginResult.MfaRequired
        assertEquals(CHALLENGE, pending.mfaChallenge)
        assertNull(store.access)

        // A fresh client, as the settings screen builds one per step.
        val result = EndurainSync(ORIGIN, store, server).verifyMfa(pending, " 123456 ")

        assertEquals(EndurainSync.LoginResult.Success, result)
        val verify = gson.fromJson(server.requests[1].body, JsonObject::class.java)
        assertEquals(CHALLENGE, verify["mfa_challenge"].asString)
        assertEquals("123456", verify["mfa_code"].asString)
        val verifier = gson.fromJson(server.requests[2].body, JsonObject::class.java)["code_verifier"].asString
        assertEquals(form(server.requests[0].body)["code_challenge"], EndurainSync.Pkce.challengeOf(verifier))
        assertEquals("a1", store.access)
    }

    @Test
    fun login_sendsKnownDeviceId_andNoAccessToken() = runTest {
        val server = FakeServer("POST /api/v1/auth/login" to (401 to """{"detail":"wrong"}"""))
        val store = MemoryTokenStore(access = "old-access", device = DEVICE)

        val result = EndurainSync(ORIGIN, store, server).login("alice", "wrong")

        assertTrue(result is EndurainSync.LoginResult.Failure)
        assertEquals(DEVICE, server.requests[0].request.header("X-Device-Id"))
        assertNull(server.requests[0].request.header("Authorization"))
    }

    @Test
    fun passwordChangeStep_isReported() = runTest {
        val server = FakeServer(
            "POST /api/v1/auth/login" to (200 to """{"next_step":"password_change","password_change_challenge":"x"}""")
        )

        val result = EndurainSync(ORIGIN, MemoryTokenStore(), server).login("alice", "secret")

        assertEquals(EndurainSync.LoginResult.PasswordChangeRequired, result)
    }

    @Test
    fun answerWithoutNextStep_isReportedAsServerTooOld() = runTest {
        // What Endurain answered before the PKCE sign-in: a bare session, or an MFA request.
        val answers = listOf(
            200 to """{"session_id":"$SESSION","access_token":"a1","refresh_token":"r1","expires_in":900}""",
            202 to """{"mfa_required":true,"username":"alice","message":"MFA verification required"}"""
        )
        for (answer in answers) {
            val store = MemoryTokenStore()

            val result = EndurainSync(ORIGIN, store, FakeServer("POST /api/v1/auth/login" to answer))
                .login("alice", "secret")

            assertEquals(EndurainSync.LoginResult.ServerTooOld, result)
            assertNull(store.access)
        }
    }

    @Test
    fun refresh_sendsRefreshTokenInBody() = runTest {
        val server = FakeServer("POST /api/v1/auth/refresh" to (200 to tokens("a2", "r2")))
        val store = MemoryTokenStore(refresh = "r1")

        assertTrue(EndurainSync(ORIGIN, store, server).ensureFreshAccessToken())

        val refresh = server.requests.single()
        assertEquals("r1", gson.fromJson(refresh.body, JsonObject::class.java)["refresh_token"].asString)
        assertNull(refresh.request.header("Authorization"))
        assertEquals("a2", store.access)
        assertEquals("r2", store.refresh)
    }

    @Test
    fun upsert_newDay_creates() = runTest {
        val server = FakeServer("POST /api/v1/health/weight" to (201 to record(1)))

        val result = EndurainSync(ORIGIN, MemoryTokenStore(access = "a1"), server)
            .upsert(measurement(listOf(mv("WEIGHT", "kg", 70f))))

        assertTrue(result is com.health.openscale.sync.core.service.SyncResult.Success)
        assertEquals("Bearer a1", server.requests.single().request.header("Authorization"))
    }

    @Test
    fun upsert_dayWithRecord_patchesItWithItsVersion() = runTest {
        val server = FakeServer(
            "POST /api/v1/health/weight" to (409 to """{"detail":"date taken"}"""),
            "GET /api/v1/health/weight" to (200 to page(record(3))),
            "PATCH /api/v1/health/weight/$RECORD" to (200 to record(4))
        )

        val result = EndurainSync(ORIGIN, MemoryTokenStore(access = "a1"), server)
            .upsert(measurement(listOf(mv("WEIGHT", "kg", 70f))))

        assertTrue(result is com.health.openscale.sync.core.service.SyncResult.Success)
        val list = server.requests[1].request.url
        assertEquals(DAY, list.queryParameter("start_date"))
        assertEquals(DAY, list.queryParameter("end_date"))
        val patch = server.requests[2]
        assertEquals("\"3\"", patch.request.header("If-Match"))
        val body = gson.fromJson(patch.body, JsonObject::class.java)
        assertEquals(70f, body["weight_kg"].asFloat, 0.0001f)
        assertTrue(body["body_fat_percent"].isJsonNull)
    }

    @Test
    fun delete_sendsIfMatchOfTheDaysRecord() = runTest {
        val server = FakeServer(
            "GET /api/v1/health/weight" to (200 to page(record(2))),
            "DELETE /api/v1/health/weight/$RECORD" to (204 to "")
        )

        val result = EndurainSync(ORIGIN, MemoryTokenStore(access = "a1"), server).delete(Date(0L))

        assertTrue(result is com.health.openscale.sync.core.service.SyncResult.Success)
        assertEquals("\"2\"", server.requests[1].request.header("If-Match"))
    }

    // --- Fakes ------------------------------------------------------------------------------

    private class Recorded(val request: Request, val body: String)

    /** Answers each "METHOD /path" with a fixed status and body, and records what it was sent. */
    private class FakeServer(vararg routes: Pair<String, Pair<Int, String>>) : Interceptor {
        private val routes = routes.toMap()
        val requests = mutableListOf<Recorded>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val body = req.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() } ?: ""
            requests += Recorded(req, body)
            val (code, json) = routes["${req.method} ${req.url.encodedPath}"] ?: (404 to """{"detail":"no route"}""")
            return Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(json.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private class MemoryTokenStore(
        var access: String? = null,
        var refresh: String? = null,
        var device: String? = null
    ) : TokenStore {
        override fun getAccessToken() = access
        override fun getRefreshToken() = refresh
        override fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long, refreshExpiresIn: Long) {
            access = accessToken
            refresh = refreshToken
        }
        override fun isAccessTokenExpired() = access == null
        override fun isRefreshTokenExpired() = false
        override fun getDeviceId() = device
        override fun saveDeviceId(deviceId: String) { device = deviceId }
    }

    private fun form(body: String): Map<String, String> =
        body.split("&").associate { pair ->
            val (k, v) = pair.split("=", limit = 2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    private fun tokens(access: String, refresh: String) =
        """{"next_step":"tokens","session_id":"$SESSION","access_token":"$access","refresh_token":"$refresh",""" +
            """"token_type":"bearer","expires_in":900,"refresh_token_expires_in":604800}"""

    // The device's local day of Date(0), as EndurainSync formats it.
    private val DAY = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(0L))

    private fun record(version: Int) =
        """{"id":"$RECORD","date":"$DAY","weight_kg":70.0,"version":$version}"""

    private fun page(vararg records: String) =
        """{"items":[${records.joinToString(",")}],"total":${records.size},"page":1,"num_records":100}"""

    private companion object {
        const val ORIGIN = "https://endurain.example"
        const val SESSION = "5f0c6a52-3a6f-4b5e-9a57-6c1d1f3b2a10"
        const val RECORD = "8b7e3c1a-2d4f-4e6a-9c0b-1a2b3c4d5e6f"
        const val DEVICE = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCd"
        const val CHALLENGE = "mfa-challenge-0123456789-abcdefghijklmnopqrstuvwxyz"
    }
}
