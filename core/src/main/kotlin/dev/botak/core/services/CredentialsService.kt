package dev.botak.core.services

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Instant
import java.util.Date

/**
 * An OAuth access token together with the moment it stops being valid.
 *
 * @property tokenValue The bearer token string sent in the `Authorization` header.
 * @property expirationTime When the token expires, or `null` when unknown (treated as expired).
 */
data class AccessToken(
    val tokenValue: String,
    val expirationTime: Date?,
)

/**
 * Manages OAuth access tokens used to authenticate against the Google Cloud Text-to-Speech API.
 *
 * Tokens are issued by a remote token-issuer function (see `tokenIssuerUrl` in the configuration)
 * and cached until they expire. The cached token is replaced whenever it is expired, so callers
 * can always obtain a fresh, valid token via [obtainAccessToken].
 *
 * @param accessToken The initial access token; defaults to an empty token with no expiration,
 *   which forces a fetch on first use.
 */
class CredentialsService(
    private var accessToken: AccessToken = AccessToken("", null),
) {
    companion object {
        private val LOGGER = org.slf4j.LoggerFactory.getLogger(CredentialsService::class.java)

        /**
         * How long before its true expiration an access token is proactively treated as expired.
         *
         * This safety margin closes a time-of-check/time-of-use race in [isTokenExpired]: without
         * it, a token that reads as "valid" with only seconds left could lapse while an in-flight
         * Text-to-Speech request is still using it. A bare access token cannot self-refresh, so an
         * expired token surfaces as a failed (`UNAUTHENTICATED`) request rather than a transparent
         * refresh.
         * Five minutes mirrors the conservative refresh lead time used by Google's own auth
         * libraries.
         */
        internal const val TOKEN_SAFETY_MARGIN_MS: Long = 5 * 60 * 1000L

        private val MAPPER = ObjectMapper()
    }

    private val client by lazy { OkHttpClient() }

    /**
     * Returns a valid [AccessToken] for the Google Cloud TTS API, fetching a new one from the
     * token issuer first if the cached one has expired (or is about to).
     *
     * Synchronized so concurrent callers share a single refresh instead of each fetching a token.
     *
     * @return the cached or freshly issued access token.
     * @throws RuntimeException if a new token is needed and could not be fetched.
     */
    @Synchronized
    fun obtainAccessToken(): AccessToken {
        if (isTokenExpired()) {
            accessToken = fetchAccessToken()
        }
        return accessToken
    }

    /** Returns `true` when the currently cached access token is still valid (not expired). */
    fun isCredentialsValid(): Boolean = !isTokenExpired()

    /**
     * Determines whether the cached access token is expired or close enough to expiring that it
     * should be refreshed before use.
     *
     * A token with no [AccessToken.expirationTime] is treated as expired. Otherwise the token is
     * considered expired once it lies within [TOKEN_SAFETY_MARGIN_MS] of its true expiration, so
     * callers never build a request on a credential that might lapse mid-flight.
     *
     * Visibility is `internal` so unit tests can exercise the expiry logic directly without
     * having to drive a full HTTP refresh. Production callers treat this as private.
     *
     * @return `true` if the token has expired (or is about to), or has no expiration time.
     */
    internal fun isTokenExpired(): Boolean {
        val expirationTime =
            accessToken.expirationTime ?: run {
                LOGGER.debug("Access token has no expiration time; treating as expired")
                return true
            }
        val now = System.currentTimeMillis()
        val msUntilExpiry = expirationTime.time - now
        val isExpired = msUntilExpiry <= TOKEN_SAFETY_MARGIN_MS
        LOGGER.debug(
            "Access token is ${if (isExpired) "expired" else "active"} " +
                "(expires in $msUntilExpiry ms, safety margin is $TOKEN_SAFETY_MARGIN_MS ms)",
        )
        return isExpired
    }

    /**
     * Requests a new access token from the configured token-issuer endpoint.
     *
     * The endpoint is expected to return a JSON body containing the token string and an
     * expiration timestamp (in seconds since the epoch).
     *
     * Visibility is `internal` so unit tests can invoke the HTTP path directly against an
     * OkHttp `MockWebServer` without exercising the caching layer. Production callers treat
     * this as private.
     *
     * @return a freshly issued [AccessToken] with its expiration time.
     * @throws RuntimeException if the request fails or the response body lacks a token or
     *   expiration timestamp.
     * @throws com.fasterxml.jackson.core.JsonProcessingException if the response body is not JSON.
     */
    internal fun fetchAccessToken(): AccessToken {
        LOGGER.debug("Fetching new access token...")

        val url = ConfigService.getString("tokenIssuerUrl")
        val request =
            Request
                .Builder()
                .url(url)
                .get()
                .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw RuntimeException("Failed to fetch access token: HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw RuntimeException("Empty response body")
            val tokenBody = MAPPER.readTree(body)
            val tokenValue =
                tokenBody.path("accessToken").takeIf { it.isTextual }?.asText()
                    ?: throw RuntimeException("Token response is missing accessToken")
            val expirationTimestamp =
                tokenBody.path("expirationTimestamp").takeIf { it.isIntegralNumber }?.asLong()
                    ?: throw RuntimeException("Token response is missing expirationTimestamp")

            val expirationInstant = Instant.ofEpochMilli(expirationTimestamp * 1000)
            val dateExpiration = Date.from(expirationInstant)

            LOGGER.debug("Successfully fetched new access token, expiring at $dateExpiration")

            return AccessToken(tokenValue, dateExpiration)
        }
    }
}
