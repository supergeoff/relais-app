package relay.link

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Messages from the badge to the phone, plus those only the simulator sends. */
sealed interface ToPhone {
    data class Hello(val version: Int, val session: String) : ToPhone

    data class Start(val turn: UInt) : ToPhone

    data class Send(val turn: UInt) : ToPhone

    data class Discard(val turn: UInt) : ToPhone

    data class Mute(val turn: UInt) : ToPhone

    data object Replay : ToPhone

    data class Select(val id: String) : ToPhone

    data object NewConversation : ToPhone

    data object AskMessages : ToPhone

    data object ForgetPhone : ToPhone

    /** Where the simulator plays the voice, in place of the phone detecting earphones. */
    data class Output(val ear: Boolean, val speaker: Boolean) : ToPhone

    /** Charge of the badge, which the simulator does not have. */
    data class Battery(val percent: Int) : ToPhone

    data class AlertReceived(val id: String) : ToPhone

    data class OpenAlert(val id: String) : ToPhone

    /** [question] and [choice] count from 0. */
    data class Choose(val id: String, val question: Int, val choice: Int) : ToPhone

    data class Decide(val id: String, val allow: Boolean) : ToPhone

    /** A [Start] whose sentence answers the question. */
    data class Dictate(val turn: UInt, val id: String, val question: Int) : ToPhone

    /** The badge leaves or returns to rest. */
    data class Awake(val on: Boolean) : ToPhone
}

/** Messages from the phone to the badge. */
sealed interface FromPhone {
    data class Hello(val version: Int) : FromPhone

    data class Link(val on: Boolean) : FromPhone

    data class Phone(val name: String, val canReplay: Boolean) : FromPhone

    data class Current(val id: String?, val title: String) : FromPhone

    /** Ten at most. */
    data class Conversations(val items: List<Conversation>) : FromPhone

    /** Six at most. */
    data class Messages(val items: List<Message>) : FromPhone

    data class Understood(val turn: UInt, val text: String) : FromPhone

    data class Answer(val turn: UInt, val text: String, val cut: Boolean) : FromPhone

    data class Speaking(val turn: UInt, val on: Boolean) : FromPhone

    data class Approval(val turn: UInt) : FromPhone

    data class Failed(val turn: UInt, val failure: Failure) : FromPhone

    /** [turn] is the one of the last `Start` received when the call closed. */
    data class CallClosed(val turn: UInt) : FromPhone

    data class PairingCode(val code: UInt?) : FromPhone

    data class Settings(val beep: Boolean) : FromPhone

    /** The same [id] again replaces what is shown, without a beep. */
    data class Alert(val id: String, val title: String, val sound: Boolean, val ask: AlertAsk) : FromPhone {
        override fun toString() = "Alert(id=$id, sound=$sound, ask=$ask)"
    }

    data class AlertGone(val id: String) : FromPhone

    /** Newest first with the blocking ones ahead, ten at most. [count] is the total. */
    data class Waiting(val items: List<WaitingItem>, val count: Int) : FromPhone

    data class AlertResult(val id: String, val outcome: Outcome) : FromPhone
}

sealed interface AlertAsk {
    /** Twelve choices at most. [other] accepts a free answer. */
    data class Question(
        val index: Int,
        val count: Int,
        val text: String,
        val choices: List<AlertChoice>,
        val other: Boolean,
    ) : AlertAsk {
        override fun toString() = "Question(index=$index, count=$count, other=$other)"
    }

    /** [text] has one "name : value" line per argument. */
    data class Permission(val tool: String, val text: String, val cut: Boolean) : AlertAsk {
        override fun toString() = "Permission(cut=$cut)"
    }

    data class Message(val chat: String, val text: String) : AlertAsk {
        override fun toString() = "Message(chat=$chat)"
    }
}

data class AlertChoice(val label: String, val detail: String) {
    override fun toString() = "AlertChoice"
}

data class WaitingItem(val id: String, val kind: AlertKind, val title: String, val text: String) {
    override fun toString() = "WaitingItem(id=$id, kind=$kind)"
}

enum class AlertKind(val wireName: String) {
    Question("question"),
    Permission("permission"),
    Message("message"),
}

enum class Outcome(val wireName: String) {
    Sent("sent"),
    Allowed("allowed"),
    Refused("refused"),
    AlreadyHandled("already_handled"),
    Choose("choose"),
    NotUnderstood("not_understood"),
    NoNetwork("no_network"),
    SessionExpired("session_expired"),
    Failed("failed"),
}

data class Conversation(val id: String, val title: String, val `when`: String)

data class Message(val mine: Boolean, val text: String)

enum class Failure(val wireName: String) {
    PhoneMissing("phone_missing"),
    NoNetwork("no_network"),
    LinkLost("link_lost"),
    VoiceUnavailable("voice_unavailable"),
    NotUnderstood("not_understood"),
    ModelFailed("model_failed"),
    SessionExpired("session_expired"),
}

private const val MAX_BYTES = 64 * 1024
private const val MAX_DEPTH = 16

/** Returns null for anything that is not a well-formed message of at most 64 KiB. */
fun decode(text: String): ToPhone? {
    if (text.length > MAX_BYTES || text.encodeToByteArray().size > MAX_BYTES) return null
    // The JSON parser recurses and overflows the stack on deeply nested input.
    if (tooDeep(text)) return null
    val json = try {
        Json.parseToJsonElement(text) as? JsonObject ?: return null
    } catch (_: SerializationException) {
        return null
    }
    return when (json.string("type")) {
        "hello" -> {
            val version = json.number("version")?.toIntOrNull()?.takeIf { it >= 0 }
            val session = json.string("session")
            if (version == null || session == null) null else ToPhone.Hello(version, session)
        }
        "start" -> json.turn()?.let(ToPhone::Start)
        "send" -> json.turn()?.let(ToPhone::Send)
        "discard" -> json.turn()?.let(ToPhone::Discard)
        "mute" -> json.turn()?.let(ToPhone::Mute)
        "replay" -> ToPhone.Replay
        "select" -> json.string("id")?.let(ToPhone::Select)
        "new_conversation" -> ToPhone.NewConversation
        "ask_messages" -> ToPhone.AskMessages
        "forget_phone" -> ToPhone.ForgetPhone
        "battery" -> json.number("percent")?.toIntOrNull()?.takeIf { it in 0..100 }?.let(ToPhone::Battery)
        "output" -> {
            val ear = json.boolean("ear")
            val speaker = json.boolean("speaker")
            if (ear == null || speaker == null) null else ToPhone.Output(ear, speaker)
        }
        "alert_received" -> json.string("id")?.let(ToPhone::AlertReceived)
        "open_alert" -> json.string("id")?.let(ToPhone::OpenAlert)
        "choose" -> {
            val id = json.string("id")
            val question = json.index("question")
            val choice = json.index("choice")
            if (id == null || question == null || choice == null) null else ToPhone.Choose(id, question, choice)
        }
        "decide" -> {
            val id = json.string("id")
            val allow = json.boolean("allow")
            if (id == null || allow == null) null else ToPhone.Decide(id, allow)
        }
        "dictate" -> {
            val turn = json.turn()
            val id = json.string("id")
            val question = json.index("question")
            if (turn == null || id == null || question == null) null else ToPhone.Dictate(turn, id, question)
        }
        "awake" -> json.boolean("on")?.let(ToPhone::Awake)
        else -> null
    }
}

private fun tooDeep(text: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        when {
            escaped -> escaped = false
            inString && c == '\\' -> escaped = true
            c == '"' -> inString = !inString
            inString -> {}
            c == '[' || c == '{' -> if (++depth > MAX_DEPTH) return true
            c == ']' || c == '}' -> depth--
        }
    }
    return false
}

fun encode(message: FromPhone): String = buildJsonObject {
    when (message) {
        is FromPhone.Hello -> {
            type("hello")
            put("version", message.version)
        }
        is FromPhone.Link -> {
            type("link")
            put("on", message.on)
        }
        is FromPhone.Phone -> {
            type("phone")
            put("name", message.name)
            put("can_replay", message.canReplay)
        }
        is FromPhone.Current -> {
            type("current")
            put("id", message.id)
            put("title", message.title)
        }
        is FromPhone.Conversations -> {
            type("conversations")
            putJsonArray("items") {
                message.items.forEach {
                    addJsonObject {
                        put("id", it.id)
                        put("title", it.title)
                        put("when", it.`when`)
                    }
                }
            }
        }
        is FromPhone.Messages -> {
            type("messages")
            putJsonArray("items") {
                message.items.forEach {
                    addJsonObject {
                        put("mine", it.mine)
                        put("text", it.text)
                    }
                }
            }
        }
        is FromPhone.Understood -> {
            type("understood")
            turn(message.turn)
            put("text", message.text)
        }
        is FromPhone.Answer -> {
            type("answer")
            turn(message.turn)
            put("text", message.text)
            put("cut", message.cut)
        }
        is FromPhone.Speaking -> {
            type("speaking")
            turn(message.turn)
            put("on", message.on)
        }
        is FromPhone.Approval -> {
            type("approval")
            turn(message.turn)
        }
        is FromPhone.Failed -> {
            type("failed")
            turn(message.turn)
            put("failure", message.failure.wireName)
        }
        is FromPhone.CallClosed -> {
            type("call_closed")
            turn(message.turn)
        }
        is FromPhone.PairingCode -> {
            type("pairing_code")
            put("code", message.code?.let { JsonPrimitive(it.toLong()) } ?: JsonNull)
        }
        is FromPhone.Settings -> {
            type("settings")
            put("beep", message.beep)
        }
        is FromPhone.Alert -> {
            type("alert")
            put("id", message.id)
            put("title", message.title)
            put("sound", message.sound)
            putJsonObject("ask") { ask(message.ask) }
        }
        is FromPhone.AlertGone -> {
            type("alert_gone")
            put("id", message.id)
        }
        is FromPhone.Waiting -> {
            type("waiting")
            putJsonArray("items") {
                message.items.forEach {
                    addJsonObject {
                        put("id", it.id)
                        put("kind", it.kind.wireName)
                        put("title", it.title)
                        put("text", it.text)
                    }
                }
            }
            put("count", message.count)
        }
        is FromPhone.AlertResult -> {
            type("alert_result")
            put("id", message.id)
            put("outcome", message.outcome.wireName)
        }
    }
}.toString()

private fun JsonObjectBuilder.ask(ask: AlertAsk) {
    when (ask) {
        is AlertAsk.Question -> {
            put("kind", AlertKind.Question.wireName)
            put("index", ask.index)
            put("count", ask.count)
            put("text", ask.text)
            putJsonArray("choices") {
                ask.choices.forEach {
                    addJsonObject {
                        put("label", it.label)
                        put("detail", it.detail)
                    }
                }
            }
            put("other", ask.other)
        }
        is AlertAsk.Permission -> {
            put("kind", AlertKind.Permission.wireName)
            put("tool", ask.tool)
            put("text", ask.text)
            put("cut", ask.cut)
        }
        is AlertAsk.Message -> {
            put("kind", AlertKind.Message.wireName)
            put("chat", ask.chat)
            put("text", ask.text)
        }
    }
}

private fun JsonObjectBuilder.type(name: String) {
    put("type", name)
}

private fun JsonObjectBuilder.turn(turn: UInt) {
    put("turn", turn.toLong())
}

private fun JsonObject.primitive(key: String) = this[key] as? JsonPrimitive

private fun JsonObject.string(key: String) = primitive(key)?.takeIf { it.isString }?.content

/** The text of an unquoted value, null for a string or `null`. */
private fun JsonObject.number(key: String) = primitive(key)?.takeIf { !it.isString && it !is JsonNull }?.content

private fun JsonObject.turn() = number("turn")?.toUIntOrNull()

private fun JsonObject.index(key: String) = number(key)?.toIntOrNull()?.takeIf { it >= 0 }

private fun JsonObject.boolean(key: String) = number(key)?.toBooleanStrictOrNull()
