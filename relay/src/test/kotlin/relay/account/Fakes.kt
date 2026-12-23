package relay.account

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class FakeClock(var now: Instant = Instant.ofEpochSecond(1_000_000)) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

class MemoryStore(@Volatile var value: Stored? = null) : SessionStore {
    override fun load() = value
    override fun save(value: Stored) {
        this.value = value
    }
    override fun clear() {
        value = null
    }
}

const val SESSION_ID = "0b6f7c2e-3d1a-4f57-9a0e-2c5d8b1e4a90"

fun reply(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

fun credentials(token: String, refresh: String, expiresAt: Long) = reply(
    """{"session_id":"$SESSION_ID","token":"$token","token_type":"Bearer","expires_at":$expiresAt,"refresh_token":"$refresh","refresh_expires_at":9999999}""",
)

fun RecordedRequest.field(name: String): String =
    Json.parseToJsonElement(body!!.utf8()).jsonObject.getValue(name).jsonPrimitive.content
