package relay.mac

import java.time.Clock
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.webui.Answer
import relay.webui.Ask
import relay.webui.Change
import relay.webui.Live
import relay.webui.LiveEvent
import relay.webui.Reply
import relay.webui.WaitingRequest
import relay.webui.WebUi
import relay.webui.pendingRequest

/** What `repondre` can do with a request. */
internal val ACTIONS = setOf("premier", "autre", "autoriser", "refuser")

/** Only a chat made for a trial is ever answered. */
private const val TRIAL_TITLE = "Essai badge"
private const val OTHER_TEXT = "Essai du badge"

private fun short(chatId: String) = chatId.take(8)

private suspend fun WebUi.pending(chatId: String): WaitingRequest? = pendingRequest(chatId, chat(chatId))

/** Null when [action] does not fit what is asked. */
private fun decision(action: String, ask: Ask): Reply? = when (ask) {
    is Ask.Permission -> when (action) {
        "autoriser" -> Reply.Approve
        "refuser" -> Reply.Reject
        else -> null
    }
    is Ask.Questions -> {
        val values = ask.list.mapNotNull { question ->
            val answer = when (action) {
                "premier" -> question.options.firstOrNull()?.let { Answer.Choice(0, it) }
                "autre" -> Answer.Other(OTHER_TEXT).takeIf { question.other }
                else -> null
            }
            answer?.let { question.id to it }
        }
        if (values.size == ask.list.size) Reply.Answers(values.toMap()) else null
    }
}

/**
 * Applies [action] to the only request that waits. Returns the exit status. A request noted in [sent]
 * is left alone: its reply may have been lost, and a decision is not sent a second time. With
 * [expected], the key of a request, no other one is answered.
 */
internal suspend fun reply(
    web: WebUi,
    action: String,
    out: (String) -> Unit,
    sent: MutableSet<Triple<String, String, String>> = mutableSetOf(),
    expected: Triple<String, String, String>? = null,
): Int {
    fun refuse(why: String): Int {
        out("Refusé : $why.")
        return 1
    }
    val requests = web.waiting().mapNotNull { web.pending(it) }
    val request = requests.singleOrNull()
        ?: return refuse(if (requests.isEmpty()) "aucune demande en attente" else "plusieurs demandes en attente")
    if (expected != null && expected != request.key) {
        return refuse("la demande en attente n'est pas celle affichée")
    }
    // Read after the request: the title is the one of the chat as it is now.
    val title = (web.chat(request.chatId)["title"] as? JsonPrimitive)?.contentOrNull
    if (title?.startsWith(TRIAL_TITLE) != true) {
        return refuse("le titre de la conversation ne commence pas par « $TRIAL_TITLE »")
    }
    val decided = decision(action, request.ask) ?: return refuse("cette action ne correspond pas à la demande")
    if (!sent.add(request.key)) return 0
    val taken = web.resolve(request, decided)
    out("${if (taken) "réponse envoyée" else "déjà traité"} ${short(request.chatId)}")
    return 0
}

/**
 * Shows each signal and what the chat then waits for, until it is cancelled. With [action], each request
 * that arrives is answered as [reply] does, and sent only once.
 */
internal suspend fun alerts(live: Live, web: WebUi, clock: Clock, out: (String) -> Unit, action: String? = null): Int {
    val times = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(clock.zone)
    fun say(text: String) = out("${times.format(clock.instant())} $text")
    val sent = mutableSetOf<Triple<String, String, String>>()
    // An HTTP read marks the account as active: an output only reads a chat where something waits.
    val waiting = mutableSetOf<String>()

    /** A read that fails now may pass at the next signal. Only the status is shown: no address, no text. */
    suspend fun attempt(failed: () -> String, block: suspend () -> Unit) {
        try {
            block()
        } catch (failure: ServerError) {
            say("${failed()} (HTTP ${failure.status})")
        } catch (_: ServerUnreachable) {
            say("${failed()} (le serveur ne répond pas)")
        }
    }

    /** [none] is said when no request can be read. */
    suspend fun read(chatId: String, none: String) {
        val id = short(chatId)
        attempt({ "$id : lecture impossible" }) {
            val request = web.pending(chatId)
            if (request == null) waiting.remove(chatId) else waiting.add(chatId)
            val waits = when (val ask = request?.ask) {
                null -> none
                is Ask.Questions -> "question (${ask.list.size})"
                is Ask.Permission -> "autorisation"
            }
            say("$id : $waits")
            val displayed = request?.key
            if (action != null && displayed != null && displayed !in sent) {
                // Noted in [sent] right before the decision leaves.
                attempt({ if (displayed in sent) "$id : réponse non confirmée" else "$id : rien envoyé, lecture impossible" }) {
                    reply(web, action, ::say, sent, displayed)
                }
            }
        }
    }

    // Said to wait by the server: a request that is not found there is one that cannot be read.
    val unreadable = "demande illisible ou déjà traitée"

    live.events().collect { event ->
        when (event) {
            LiveEvent.Joined -> {
                say("connecté")
                attempt({ "lecture des demandes impossible" }) {
                    val listed = web.waiting()
                    waiting.retainAll(listed.toSet())
                    listed.forEach { read(it, unreadable) }
                }
            }
            LiveEvent.Lost -> say("coupure")
            // The event may be late: only the chat says what it waits for now.
            is LiveEvent.Changed -> {
                val kind = when (event.change) {
                    Change.BLOCKED -> "bloqué"
                    Change.OUTPUT -> "sortie"
                    Change.FINISHED -> "terminé"
                    Change.FAILED -> "erreur"
                    // A chat that was only read says nothing new.
                    Change.READ -> return@collect
                }
                say("$kind ${short(event.chatId)}")
                // A read after the end would mark the account as active.
                when (event.change) {
                    Change.BLOCKED -> read(event.chatId, unreadable)
                    Change.OUTPUT -> if (event.chatId in waiting) read(event.chatId, "plus rien en attente")
                    Change.FINISHED, Change.FAILED -> waiting.remove(event.chatId)
                    Change.READ -> {}
                }
            }
        }
    }
    return 0
}
