package relay.call

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** The other tests rely on the fake server's strictness. */
class FakeRealtimeTest {
    private val pushed = mutableListOf<JsonObject>()
    private val server = FakeRealtime { pushed += it }

    private fun respond(itemId: String) = server.receive(event("bridge.respond") { put("item_id", itemId) })

    @Test
    fun refusesAnExtraField() {
        server.receive(
            event("bridge.ping") {
                put("event_id", "1")
            },
        )
        assertEquals(1, server.refused.size)
    }

    @Test
    fun refusesAnUnknownItem() {
        respond("never-heard")
        assertEquals(1, server.refused.size)
    }

    @Test
    fun refusesASecondAnswerToAnItem() {
        server.hear("a", "hello")
        respond("a")
        server.created("r1")
        server.done("r1")
        respond("a")
        assertEquals(1, server.refused.size)
    }

    @Test
    fun refusesAResponseWhileOneIsActive() {
        server.hear("a", "hello")
        server.hear("b", "again")
        respond("a")
        respond("b")
        assertEquals(1, server.refused.size)
        assertEquals("bridge.error", pushed.last().kind())
    }
}
