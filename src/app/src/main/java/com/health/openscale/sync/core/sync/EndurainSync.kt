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
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.service.SyncResult
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Narrow token accessor the wire layer depends on, so it never references the Android ViewModel that
 * actually stores the tokens ([com.health.openscale.sync.core.model.EndurainViewModel]).
 */
interface TokenStore {
    fun getAccessToken(): String?
    fun getRefreshToken(): String?
    fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long, refreshExpiresIn: Long)
    fun isAccessTokenExpired(): Boolean
    fun isRefreshTokenExpired(): Boolean

    /** The device id Endurain issued at an earlier sign-in, or null before the first one. */
    fun getDeviceId(): String? = null
    fun saveDeviceId(deviceId: String) {}
}

/**
 * Wire layer for Endurain's health-weight REST API (export only).
 *
 * Auth model (clean-room from Endurain's own server spec, NOT copied from the AGPL Gadgetbridge
 * client). Every request carries `X-Client-Type: mobile`. A mobile password sign-in is a PKCE flow:
 * `auth/login` takes the username, password and an S256 `code_challenge`, and answers a `next_step`:
 * `mfa` (send the code with the returned `mfa_challenge` to `auth/mfa/verify`, which answers the
 * next step in turn), `exchange` (redeem the `session_id` with the `code_verifier` at
 * `auth/sessions/{session_id}/tokens`) or `password_change` (not handled here). The exchange
 * returns a short-lived JWT access token and a rotating refresh token. The sign-in steps also carry
 * `X-Device-Id`, the device id the server issued at an earlier sign-in, so it recognises this device.
 *
 * Non-auth requests carry `Authorization: Bearer <access>`, injected by the interceptor from the
 * [tokenStore] on each call (so a token refreshed mid-batch is picked up automatically). A refresh
 * sends the refresh token in its JSON body. On a 401 we refresh once and retry (reactive path).
 *
 * @param serverOrigin bare origin the user entered (e.g. https://endurain.example.com); the
 *  `/api/v1/` prefix is appended here.
 * @param transport extra interceptor run after the header one; tests answer requests with it.
 */
class EndurainSync(
    serverOrigin: String,
    private val tokenStore: TokenStore,
    transport: Interceptor? = null
) : SyncInterface() {

    // Locale.US: API wire format, must stay ASCII regardless of device locale. Endurain's `date`
    // column is a calendar date (YYYY-MM-DD), formatted in the device's local time zone.
    private val dateOnly = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getDefault() }

    private val api: EndurainApi

    init {
        val baseUrl = serverOrigin.trim().trimEnd('/') + "/api/v1/"
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val original = chain.request()
                val builder = original.newBuilder().header("X-Client-Type", "mobile")
                // Auth endpoints authenticate themselves (sign-in = PKCE, refresh = refresh token in
                // its body) — never send them the access token.
                if (original.url.encodedPath.contains("/auth/")) {
                    tokenStore.getDeviceId()?.let { builder.header(DEVICE_HEADER, it) }
                } else if (original.header("Authorization") == null) {
                    tokenStore.getAccessToken()?.let { builder.header("Authorization", "Bearer $it") }
                }
                chain.proceed(builder.build())
            }
            .apply { transport?.let { addInterceptor(it) } }
            .build()
        api = Retrofit.Builder()
            .client(client)
            .baseUrl(baseUrl)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(EndurainApi::class.java)
    }

    // --- Auth ---------------------------------------------------------------------------

    /** Outcome of a login / MFA-verify attempt. */
    sealed class LoginResult {
        /** Tokens obtained and persisted. */
        object Success : LoginResult()
        /** Server requires a second factor; pass this result and the code to [verifyMfa]. */
        data class MfaRequired(val mfaChallenge: String, val codeVerifier: String) : LoginResult()
        /** An administrator set the password; Endurain wants a new one before it opens a session. */
        object PasswordChangeRequired : LoginResult()
        /** The answer names no `next_step`: an Endurain from before the PKCE sign-in, which is not supported. */
        object ServerTooOld : LoginResult()
        /** [signInAgain]: the sign-in in progress is over (e.g. its MFA challenge expired); start anew. */
        data class Failure(val message: String, val signInAgain: Boolean = false) : LoginResult()
    }

    suspend fun login(username: String, password: String): LoginResult = try {
        val pkce = Pkce.generate()
        nextStep(api.login(username, password, pkce.challenge, PKCE_METHOD), pkce.codeVerifier)
    } catch (e: Exception) {
        LoginResult.Failure(e.message ?: "unknown error")
    }

    /** Finish the sign-in [pending] started with the second-factor [code]. */
    suspend fun verifyMfa(pending: LoginResult.MfaRequired, code: String): LoginResult = try {
        // Backup codes are upper case; TOTP codes are digits and unaffected.
        val request = MfaRequest(pending.mfaChallenge, code.trim().uppercase(Locale.ROOT))
        nextStep(api.verifyMfa(request), pending.codeVerifier)
    } catch (e: Exception) {
        LoginResult.Failure(e.message ?: "unknown error")
    }

    /**
     * Follow one sign-in answer: save the tokens, redeem a session with the PKCE [codeVerifier], or
     * hand back the step the user has to take. [exchanged] stops a second exchange.
     */
    private suspend fun nextStep(
        resp: Response<AuthResponse>,
        codeVerifier: String,
        exchanged: Boolean = false
    ): LoginResult {
        val body = resp.body()
        if (!resp.isSuccessful) return LoginResult.Failure(httpError(resp), signInAgain = resp.code() == 401)
        if (body == null) return LoginResult.Failure("empty response")
        body.device_id?.let { tokenStore.saveDeviceId(it) }
        return when (body.next_step) {
            "tokens" -> if (saveTokens(body)) LoginResult.Success else LoginResult.Failure("no tokens returned")
            "exchange" -> {
                val sessionId = body.session_id
                if (sessionId == null || exchanged) LoginResult.Failure("no session to exchange")
                else nextStep(api.exchangeTokens(sessionId, TokenExchangeRequest(codeVerifier)), codeVerifier, true)
            }
            "mfa" -> body.mfa_challenge?.let { LoginResult.MfaRequired(it, codeVerifier) }
                ?: LoginResult.Failure("no MFA challenge returned")
            "password_change" -> LoginResult.PasswordChangeRequired
            null -> LoginResult.ServerTooOld
            else -> LoginResult.Failure("unexpected sign-in step: ${body.next_step}")
        }
    }

    /** Persist the token pair of [body]; false if it carries none. */
    private fun saveTokens(body: AuthResponse): Boolean {
        val access = body.access_token ?: return false
        val refresh = body.refresh_token ?: return false
        tokenStore.saveTokens(access, refresh, body.expires_in ?: 0L, body.refresh_token_expires_in ?: 0L)
        return true
    }

    /** Exchange the refresh token for a fresh access/refresh pair. Returns true on success. */
    private suspend fun refreshAccessToken(): Boolean {
        val refresh = tokenStore.getRefreshToken() ?: return false
        if (tokenStore.isRefreshTokenExpired()) return false
        return try {
            val resp = api.refresh(RefreshTokenRequest(refresh))
            val body = resp.body()
            resp.isSuccessful && body != null && saveTokens(body)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Proactive refresh used by the service before a sync run: if the access token is expired (or
     * missing) and a valid refresh token exists, mint a new pair. Returns true if a usable access
     * token is available afterwards.
     */
    suspend fun ensureFreshAccessToken(): Boolean {
        if (!tokenStore.isAccessTokenExpired() && tokenStore.getAccessToken() != null) return true
        return refreshAccessToken()
    }

    /** Run an authenticated call; on 401, refresh once and retry. */
    private suspend fun <T> withAuthRetry(call: suspend () -> Response<T>): Response<T> {
        val resp = call()
        return if (resp.code() == 401 && refreshAccessToken()) call() else resp
    }

    // --- Connectivity / permission check ------------------------------------------------

    /** GET a single page to verify the server, token and health:read scope. */
    suspend fun testConnection(): SyncResult<Unit> = try {
        val resp = withAuthRetry { api.getWeight(1, 1, null, null) }
        when {
            resp.isSuccessful -> SyncResult.Success(Unit)
            resp.code() == 401 || resp.code() == 403 ->
                SyncResult.Failure(SyncResult.ErrorType.PERMISSION_DENIED, "HTTP ${resp.code()}")
            else -> SyncResult.Failure(SyncResult.ErrorType.API_ERROR, httpError(resp))
        }
    } catch (e: Exception) {
        SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
    }

    // --- Export -------------------------------------------------------------------------

    /**
     * Write [measurement] as its day's record. POST only creates: a day that already has a record
     * is answered 409, and that record is then changed in place.
     */
    suspend fun upsert(measurement: OpenScaleMeasurement): SyncResult<Unit> = try {
        val request = buildWeightRequest(measurement, dateOnly)
        val created = withAuthRetry { api.postWeight(request) }
        when {
            created.isSuccessful -> SyncResult.Success(Unit)
            created.code() == 409 -> update(request)
            else -> SyncResult.Failure(
                SyncResult.ErrorType.API_ERROR, "endurain ${request.date} create error ${httpError(created)}"
            )
        }
    } catch (e: Exception) {
        SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
    }

    /** Change the existing record of [request]'s day to [request]'s values. */
    private suspend fun update(request: WeightRequest): SyncResult<Unit> {
        val existing = findByDate(request.date)
            ?: return SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "endurain ${request.date} record not found for update")
        val body = buildWeightPatch(request).toRequestBody(JSON)
        val resp = withAuthRetry { api.patchWeight(existing.id, etag(existing.version), body) }
        return if (resp.isSuccessful) SyncResult.Success(Unit)
        else SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "endurain ${request.date} update error ${httpError(resp)}")
    }

    /**
     * Remove the record of [date]'s day. When openScale still has a measurement that day
     * ([remaining]), the day is written from it again afterwards, so it keeps a value; deleting
     * first keeps values the remaining measurement does not have from surviving.
     */
    suspend fun delete(date: Date, remaining: OpenScaleMeasurement? = null): SyncResult<Unit> = try {
        val existing = findByDate(dateOnly.format(date))
        // Already absent → deletion is a no-op success (keeps reconcile idempotent).
        val deleted = if (existing == null) null
        else withAuthRetry { api.deleteWeight(existing.id, etag(existing.version)) }
        when {
            deleted != null && !deleted.isSuccessful ->
                SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "endurain delete error HTTP ${deleted.code()}")
            remaining != null -> upsert(remaining)
            else -> SyncResult.Success(Unit)
        }
    } catch (e: Exception) {
        SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
    }

    /** Delete every weight record of the authenticated user (records are token-scoped server-side). */
    suspend fun clear(): SyncResult<Unit> {
        return try {
            // Always fetch the first page: each pass deletes it, so the next records shift up.
            // Bounded by CLEAR_MAX_PAGES as a backstop against a server that never drains.
            var page = 0
            while (page < CLEAR_MAX_PAGES) {
                page++
                val resp = withAuthRetry { api.getWeight(1, PAGE_SIZE, null, null) }
                if (!resp.isSuccessful) {
                    return SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "endurain clear list error HTTP ${resp.code()}")
                }
                val records = resp.body()?.items.orEmpty()
                if (records.isEmpty()) return SyncResult.Success(Unit)
                for (r in records) {
                    val del = withAuthRetry { api.deleteWeight(r.id, etag(r.version)) }
                    if (!del.isSuccessful) {
                        return SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "endurain clear delete error HTTP ${del.code()}")
                    }
                }
            }
            SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "endurain clear exceeded page limit")
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR, null, e)
        }
    }

    /**
     * The record of the calendar day [dateStr] (one per day), listed with a one-day date range.
     * Null means the server has no record that day; a failed lookup throws instead, since taking it
     * for "no record" would report a delete as done that never happened.
     */
    private suspend fun findByDate(dateStr: String): WeightRead? {
        val resp = withAuthRetry { api.getWeight(1, PAGE_SIZE, dateStr, dateStr) }
        if (!resp.isSuccessful) throw IOException("endurain weight list error HTTP ${resp.code()}")
        return resp.body()?.items.orEmpty().firstOrNull { it.date == dateStr }
    }

    private fun httpError(resp: Response<*>): String =
        "HTTP ${resp.code()}: ${resp.errorBody()?.string()?.take(200)}"

    // --- Retrofit contract + DTOs -------------------------------------------------------

    interface EndurainApi {
        @FormUrlEncoded
        @POST("auth/login")
        suspend fun login(
            @Field("username") username: String,
            @Field("password") password: String,
            @Field("code_challenge") codeChallenge: String,
            @Field("code_challenge_method") codeChallengeMethod: String
        ): Response<AuthResponse>

        @POST("auth/mfa/verify")
        suspend fun verifyMfa(@Body body: MfaRequest): Response<AuthResponse>

        @POST("auth/sessions/{session_id}/tokens")
        suspend fun exchangeTokens(
            @Path("session_id") sessionId: String,
            @Body body: TokenExchangeRequest
        ): Response<AuthResponse>

        @POST("auth/refresh")
        suspend fun refresh(@Body body: RefreshTokenRequest): Response<AuthResponse>

        @POST("health/weight")
        suspend fun postWeight(@Body body: WeightRequest): Response<WeightRead>

        @PATCH("health/weight/{id}")
        suspend fun patchWeight(
            @Path("id") id: String,
            @Header("If-Match") ifMatch: String,
            @Body body: RequestBody
        ): Response<WeightRead>

        @GET("health/weight")
        suspend fun getWeight(
            @Query("page_number") pageNumber: Int?,
            @Query("num_records") numRecords: Int?,
            @Query("start_date") startDate: String?,
            @Query("end_date") endDate: String?
        ): Response<WeightListResponse>

        @DELETE("health/weight/{id}")
        suspend fun deleteWeight(@Path("id") id: String, @Header("If-Match") ifMatch: String): Response<Unit>
    }

    /** Any answer of a sign-in step, a token exchange or a refresh; [next_step] says which. */
    data class AuthResponse(
        @SerializedName("next_step") val next_step: String? = null,
        @SerializedName("session_id") val session_id: String? = null,
        @SerializedName("mfa_challenge") val mfa_challenge: String? = null,
        @SerializedName("device_id") val device_id: String? = null,
        @SerializedName("access_token") val access_token: String? = null,
        @SerializedName("refresh_token") val refresh_token: String? = null,
        @SerializedName("expires_in") val expires_in: Long? = null,
        @SerializedName("refresh_token_expires_in") val refresh_token_expires_in: Long? = null,
        @SerializedName("token_type") val token_type: String? = null
    )

    data class MfaRequest(
        @SerializedName("mfa_challenge") val mfa_challenge: String,
        @SerializedName("mfa_code") val mfa_code: String
    )

    data class TokenExchangeRequest(
        @SerializedName("code_verifier") val code_verifier: String
    )

    data class RefreshTokenRequest(
        @SerializedName("refresh_token") val refresh_token: String
    )

    // Nullable fields are omitted by Gson (nulls are not serialized by default), so only present
    // metrics are sent — matching Endurain's forbid-extra / optional-field schema.
    data class WeightRequest(
        @SerializedName("date") val date: String,
        @SerializedName("weight_kg") val weight: Float? = null,
        @SerializedName("body_fat_percent") val bodyFat: Float? = null,
        @SerializedName("body_water_percent") val bodyWater: Float? = null,
        @SerializedName("muscle_mass_kg") val muscleMass: Float? = null,
        @SerializedName("bone_mass_kg") val boneMass: Float? = null,
        @SerializedName("visceral_fat") val visceralFat: Float? = null
    )

    data class WeightRead(
        @SerializedName("id") val id: String = "",
        @SerializedName("date") val date: String? = null,
        @SerializedName("version") val version: Int = 1
    )

    data class WeightListResponse(
        @SerializedName("total") val total: Int? = null,
        @SerializedName("items") val items: List<WeightRead>? = null
    )

    /** An S256 PKCE pair (RFC 7636): the verifier stays here, the challenge goes to the server. */
    class Pkce(val codeVerifier: String, val challenge: String) {
        companion object {
            private val random = SecureRandom()

            fun generate(): Pkce {
                // 32 random bytes → 43 base64url characters, the shortest verifier RFC 7636 allows.
                val bytes = ByteArray(32).also { random.nextBytes(it) }
                val verifier = base64Url(bytes)
                return Pkce(verifier, challengeOf(verifier))
            }

            fun challengeOf(verifier: String): String =
                base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

            private fun base64Url(bytes: ByteArray): String =
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }

    companion object {
        private const val PAGE_SIZE = 100
        private const val CLEAR_MAX_PAGES = 1000
        private const val PKCE_METHOD = "S256"
        private const val DEVICE_HEADER = "X-Device-Id"
        private val JSON = "application/json".toMediaType()

        // Writes explicit nulls: a PATCH clears a field only when the field is sent as null.
        private val PATCH_GSON: Gson = GsonBuilder().serializeNulls().create()

        /** The strong ETag Endurain gives a record of [version], sent back as `If-Match`. */
        fun etag(version: Int): String = "\"$version\""

        /**
         * The PATCH body that makes an existing record hold [request]'s values: every metric this
         * app writes is sent, an absent one as null so a value from an earlier write does not
         * survive. The date is left out (the path names the record), and so is a missing weight,
         * which Endurain refuses to clear.
         */
        fun buildWeightPatch(request: WeightRequest): String {
            val json = PATCH_GSON.toJsonTree(request).asJsonObject
            json.remove("date")
            if (json.get("weight_kg")?.isJsonNull != false) json.remove("weight_kg")
            return PATCH_GSON.toJson(json)
        }

        /**
         * Maps an openScale measurement to Endurain's weight body. Reads the self-describing generic
         * [OpenScaleMeasurement.values] (unit-aware) rather than the sync-app convenience fields,
         * which are all normalised to %. Endurain wants weight/masses in kg and fat/water in %. Only
         * present values are set; null fields are omitted by Gson (Endurain's schema forbids unknown
         * keys but accepts missing optional ones). `bmi` is left for the server to auto-calculate;
         * `source`, `physique_rating`, `metabolic_age` are omitted (a client cannot set the source;
         * openScale has no physique rating or metabolic age). Pure/static so it is unit-testable
         * without a network client.
         */
        fun buildWeightRequest(m: OpenScaleMeasurement, dateOnly: SimpleDateFormat): WeightRequest {
            // backendKey derives from the identity — one rule for every type.
            val byKey = m.values.associateBy { it.backendKey() }

            // Defensive fallback for an empty value set: use the convenience
            // fields (fat/water are %; muscle/bone are % → convert to kg via weight).
            if (byKey.isEmpty()) {
                val w = m.weight.takeIf { it > 0f }
                return WeightRequest(
                    date = dateOnly.format(m.date),
                    weight = w,
                    bodyFat = m.body_fat?.takeIf { it > 0f },
                    bodyWater = m.water?.takeIf { it > 0f },
                    muscleMass = if (w != null) m.muscle?.takeIf { it > 0f }?.let { w * it / 100f } else null,
                    boneMass = if (w != null) m.bone?.takeIf { it > 0f }?.let { w * it / 100f } else null,
                    visceralFat = null
                )
            }

            val weight = byKey["weight"]?.value?.takeIf { it > 0f }

            // A composition value as a percentage of body weight.
            fun asPercent(key: String): Float? {
                val v = byKey[key] ?: return null
                val value = v.value ?: return null
                return when {
                    v.unit == "%" -> value
                    weight != null -> value / weight * 100f
                    else -> null
                }
            }

            // A composition value as an absolute mass in kg.
            fun asKg(key: String): Float? {
                val v = byKey[key] ?: return null
                val value = v.value ?: return null
                return when {
                    v.unit == "kg" -> value
                    weight != null -> weight * value / 100f
                    else -> null
                }
            }

            return WeightRequest(
                date = dateOnly.format(m.date),
                weight = weight,
                bodyFat = asPercent("body_fat"),
                bodyWater = asPercent("water"),
                muscleMass = asKg("muscle"),
                boneMass = asKg("bone"),
                visceralFat = byKey["visceral_fat"]?.value  // unitless rating, passed through
            )
        }
    }
}
