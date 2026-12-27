package relay.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class MessagesTest {
    @Test
    fun decodesEveryMessageForThePhone() {
        val cases = mapOf(
            """{"type":"hello","version":1,"session":"3f0c"}""" to ToPhone.Hello(1, "3f0c"),
            """{"type":"start","turn":3}""" to ToPhone.Start(3u),
            """{"type":"send","turn":3}""" to ToPhone.Send(3u),
            """{"type":"discard","turn":3}""" to ToPhone.Discard(3u),
            """{"type":"mute","turn":3}""" to ToPhone.Mute(3u),
            """{"type":"replay"}""" to ToPhone.Replay,
            """{"type":"select","id":"a"}""" to ToPhone.Select("a"),
            """{"type":"new_conversation"}""" to ToPhone.NewConversation,
            """{"type":"ask_messages"}""" to ToPhone.AskMessages,
            """{"type":"forget_phone"}""" to ToPhone.ForgetPhone,
            """{"type":"output","ear":true,"speaker":false}""" to ToPhone.Output(ear = true, speaker = false),
            """{"type":"battery","percent":82}""" to ToPhone.Battery(82),
        )
        cases.forEach { (text, message) -> assertEquals(message, decode(text), text) }
    }

    @Test
    fun acceptsTheWholeTurnRange() {
        assertEquals(ToPhone.Start(UInt.MAX_VALUE), decode("""{"type":"start","turn":4294967295}"""))
    }

    @Test
    fun ignoresUnknownFields() {
        assertEquals(ToPhone.Replay, decode("""{"type":"replay","extra":{"a":1}}"""))
    }

    @Test
    fun refusesMissingOrMistypedFields() {
        listOf(
            """{}""",
            """{"turn":3}""",
            """{"type":"hello","session":"a"}""",
            """{"type":"hello","version":1}""",
            """{"type":"start"}""",
            """{"type":"send"}""",
            """{"type":"discard"}""",
            """{"type":"mute"}""",
            """{"type":"select"}""",
            """{"type":"output","ear":true}""",
            """{"type":"output","speaker":true}""",
            """{"type":"start","turn":"3"}""",
            """{"type":"start","turn":null}""",
            """{"type":"start","turn":1.5}""",
            """{"type":"start","turn":4294967296}""",
            """{"type":"select","id":3}""",
            """{"type":"select","id":null}""",
            """{"type":"output","ear":"true","speaker":false}""",
            """{"type":3}""",
            """{"type":"battery"}""",
            """{"type":"battery","percent":101}""",
            """{"type":"battery","percent":-1}""",
            """{"type":"battery","percent":"82"}""",
        ).forEach { assertNull(decode(it), it) }
    }

    @Test
    fun refusesNegativeNumbers() {
        assertNull(decode("""{"type":"start","turn":-1}"""))
        assertNull(decode("""{"type":"hello","version":-1,"session":"a"}"""))
    }

    @Test
    fun refusesUnknownTypesAndBrokenJson() {
        listOf("""{"type":"dance"}""", "", "[]", "3", "{", """{"type":"replay"} x""")
            .forEach { assertNull(decode(it), it) }
    }

    @Test
    fun refusesDeeplyNestedInput() {
        assertNull(decode("[".repeat(60_000)))
    }

    @Test
    fun refusesTextOver64KiB() {
        fun select(id: String) = """{"type":"select","id":"$id"}"""
        val room = 64 * 1024 - select("").length
        assertEquals(ToPhone.Select("a".repeat(room)), decode(select("a".repeat(room))))
        assertNull(decode(select("a".repeat(room + 1))))
        // The limit counts bytes, not characters.
        assertNull(decode(select("é".repeat(room / 2 + 1))))
    }

    @Test
    fun encodesEveryMessageFromThePhone() {
        val cases = listOf(
            FromPhone.Hello(1) to """{"type":"hello","version":1}""",
            FromPhone.Settings(beep = false) to """{"type":"settings","beep":false}""",
            FromPhone.Link(true) to """{"type":"link","on":true}""",
            FromPhone.Phone("Mac", canReplay = false) to """{"type":"phone","name":"Mac","can_replay":false}""",
            FromPhone.Current("a", "T") to """{"type":"current","id":"a","title":"T"}""",
            FromPhone.Current(null, "") to """{"type":"current","id":null,"title":""}""",
            FromPhone.Conversations(listOf(Conversation("a", "T", "Hier"))) to
                """{"type":"conversations","items":[{"id":"a","title":"T","when":"Hier"}]}""",
            FromPhone.Messages(listOf(Message(mine = true, text = "Q"))) to
                """{"type":"messages","items":[{"mine":true,"text":"Q"}]}""",
            FromPhone.Understood(3u, "Q") to """{"type":"understood","turn":3,"text":"Q"}""",
            FromPhone.Answer(3u, "R \"x\"\n", cut = true) to
                """{"type":"answer","turn":3,"text":"R \"x\"\n","cut":true}""",
            FromPhone.Speaking(3u, false) to """{"type":"speaking","turn":3,"on":false}""",
            FromPhone.Approval(3u) to """{"type":"approval","turn":3}""",
            FromPhone.Failed(3u, Failure.NoNetwork) to """{"type":"failed","turn":3,"failure":"no_network"}""",
            FromPhone.CallClosed(UInt.MAX_VALUE) to """{"type":"call_closed","turn":4294967295}""",
            FromPhone.PairingCode(123456u) to """{"type":"pairing_code","code":123456}""",
            FromPhone.PairingCode(null) to """{"type":"pairing_code","code":null}""",
        )
        cases.forEach { (message, text) -> assertEquals(text, encode(message)) }
    }

    @Test
    fun namesEveryFailureLikeTheBadge() {
        assertEquals(
            listOf(
                "phone_missing", "no_network", "link_lost", "voice_unavailable",
                "not_understood", "model_failed", "session_expired",
            ),
            Failure.entries.map { it.wireName },
        )
    }

    private val alertLines = javaClass.getResource("/alert-messages.txt")!!.readText().lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }

    private val toBadge = listOf(
        FromPhone.Alert(
            "a1",
            "Voyage à Lyon",
            sound = true,
            AlertAsk.Question(
                index = 0,
                count = 2,
                "Quel jour ?",
                listOf(AlertChoice("Lundi", "Départ à 8 h"), AlertChoice("Mardi", "")),
                other = true,
            ),
        ),
        FromPhone.Alert(
            "a2",
            "Serveur",
            sound = false,
            AlertAsk.Permission("run_command", "command : echo **essai**\ndelay : 5", cut = false),
        ),
        FromPhone.Alert("a3", "Recette", sound = true, AlertAsk.Message("c-3", "Voici la recette.")),
        FromPhone.AlertGone("a1"),
        FromPhone.Waiting(
            listOf(
                WaitingItem("a1", AlertKind.Question, "Voyage à Lyon", "Quel jour ?"),
                WaitingItem("a2", AlertKind.Permission, "Serveur", "run_command"),
                WaitingItem("a3", AlertKind.Message, "Recette", "Voici la recette."),
            ),
            count = 12,
        ),
        FromPhone.Waiting(emptyList(), count = 0),
        FromPhone.AlertResult("a1", Outcome.Sent),
        FromPhone.AlertResult("a2", Outcome.Allowed),
        FromPhone.AlertResult("a2", Outcome.Refused),
        FromPhone.AlertResult("a2", Outcome.AlreadyHandled),
        FromPhone.AlertResult("a1", Outcome.Choose),
        FromPhone.AlertResult("a1", Outcome.NotUnderstood),
        FromPhone.AlertResult("a1", Outcome.NoNetwork),
        FromPhone.AlertResult("a1", Outcome.SessionExpired),
        FromPhone.AlertResult("a1", Outcome.Failed),
    )

    private val toPhone = listOf(
        ToPhone.AlertReceived("a1"),
        ToPhone.OpenAlert("a1"),
        ToPhone.Choose("a1", question = 1, choice = 2),
        ToPhone.Decide("a2", allow = true),
        ToPhone.Decide("a2", allow = false),
        ToPhone.Dictate(7u, "a1", question = 0),
        ToPhone.Awake(true),
        ToPhone.Awake(false),
    )

    @Test
    fun everyAlertMessageRoundTrips() {
        assertEquals(toBadge.size + toPhone.size, alertLines.size)
        toBadge.zip(alertLines).forEach { (message, line) -> assertEquals(line, encode(message)) }
        toPhone.zip(alertLines.drop(toBadge.size)).forEach { (message, line) -> assertEquals(message, decode(line), line) }
    }

    @Test
    fun alertTextsStayOutOfLogs() {
        val shown = toBadge.joinToString()
        listOf(
            "Voyage", "Serveur", "Recette", "Quel jour", "Lundi", "Mardi", "Départ",
            "run_command", "echo", "Voici",
        ).forEach { assertFalse(it in shown, it) }
    }

    @Test
    fun anIncompleteAlertIsIgnored() {
        listOf(
            """{"type":"alert_received"}""",
            """{"type":"open_alert"}""",
            """{"type":"choose","question":0,"choice":0}""",
            """{"type":"choose","id":"a","choice":0}""",
            """{"type":"choose","id":"a","question":0}""",
            """{"type":"choose","id":"a","question":-1,"choice":0}""",
            """{"type":"choose","id":"a","question":0,"choice":-1}""",
            """{"type":"decide","allow":true}""",
            """{"type":"decide","id":"a"}""",
            """{"type":"decide","id":"a","allow":"true"}""",
            """{"type":"dictate","id":"a","question":0}""",
            """{"type":"dictate","turn":1,"question":0}""",
            """{"type":"dictate","turn":1,"id":"a"}""",
            """{"type":"dictate","turn":1,"id":"a","question":-1}""",
            """{"type":"awake"}""",
            // An alert only goes to the badge, whatever its kind.
            """{"type":"alert","id":"a","title":"T","sound":true,"ask":{"kind":"dance"}}""",
        ).forEach { assertNull(decode(it), it) }
    }
}
