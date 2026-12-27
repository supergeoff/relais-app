package relay.mac

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import relay.SUPPORTED_VERSION
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.account.Session
import relay.account.SessionExpired
import relay.account.SignIn
import relay.account.SignInFailed
import relay.account.revoke
import relay.call.Auth
import relay.call.Call
import relay.call.SocketBridge
import relay.isNewer
import relay.webui.Live
import relay.webui.WebUi

private const val HELP = """Usage: badge-relais <commande>

  relais [--muet]      relie la page du simulateur à Open WebUI ; c'est la commande sans argument
                       (--muet : la réponse se déroule sans aucun son)
  connexion <adresse>  se connecte à Open WebUI avec le navigateur
  etat                 affiche le compte, l'expiration et la version du serveur
  deconnexion          révoque la session et l'efface
  modeles              affiche les modèles utilisables et celui qui serait choisi
  essai [--modele <id>] <fichier.wav>…
                       mène un appel vocal avec ces fichiers, sans rien écrire dans le compte
  alertes [--repondre <action>]
                       écoute les demandes d'Open WebUI (--repondre : répond à chacune)
  repondre <action>    répond à la seule demande en attente, dans une conversation « Essai badge »
                       (action : premier, autre, autoriser ou refuser)"""

private const val HOW_TO_SIGN_IN = "Aucune session. Lancez : badge-relais connexion <adresse>"

fun main(args: Array<String>) {
    val directory = Path.of(System.getProperty("user.home"), "Library", "Application Support", "badge-relais")
    val relay = if ("--muet" in args) {
        // As on a Mac without an output: the voice goes on at the real pace, unheard.
        Relay(PORT, CompletableDeferred(), { null }, { false })
    } else {
        Relay(PORT, CompletableDeferred(), ::defaultLine, ::hasOutput)
    }
    val finished = CountDownLatch(1)
    if (args.isEmpty() || args[0] == "relais") {
        // Ctrl-C: the relay closes its link, its call and its sound before the program ends.
        Runtime.getRuntime().addShutdownHook(
            Thread {
                relay.stop.complete(Unit)
                finished.await(10, TimeUnit.SECONDS)
            },
        )
    }
    // The address is an argument of its own: no shell reads it.
    val status = command(args.toList(), directory, ::println, relay) { url -> succeeds(listOf("open", url)) }
    finished.countDown()
    exitProcess(status)
}

/** True when the program ends with status 0 within [seconds]. */
internal fun succeeds(program: List<String>, seconds: Long = 5): Boolean = runCatching {
    val process = ProcessBuilder(program).start()
    process.waitFor(seconds, TimeUnit.SECONDS) && process.exitValue() == 0
}.getOrDefault(false)

/** Runs one command and returns the exit status. [directory] holds the session and the lock. */
internal fun command(args: List<String>, directory: Path, out: (String) -> Unit, relay: Relay? = null, open: (String) -> Boolean): Int {
    val name = args.firstOrNull() ?: "relais"
    val known = when (name) {
        "relais" -> args.size <= 1 || args.drop(1) == listOf("--muet")
        "connexion" -> args.size == 2
        "etat", "deconnexion", "modeles" -> args.size == 1
        "repondre" -> args.size == 2 && args[1] in ACTIONS
        "alertes" -> args.size == 1 || (args.size == 3 && args[1] == "--repondre" && args[2] in ACTIONS)
        "essai" -> if (args.getOrNull(1) == "--modele") args.size > 3 else args.size > 1
        else -> false
    }
    if (!known) {
        out(HELP)
        return if (args == listOf("--help")) 0 else 2
    }
    fun fail(text: String): Int {
        out(text)
        return 1
    }
    val model = args.getOrNull(2).takeIf { name == "essai" && args[1] == "--modele" }
    val files = if (name != "essai") {
        emptyList()
    } else {
        args.drop(if (model == null) 1 else 3).map { path ->
            // The name alone: the output is often pasted elsewhere.
            val name = Path.of(path).fileName.toString()
            val bytes = runCatching { Files.readAllBytes(Path.of(path)) }.getOrNull()
                ?: return fail("Fichier illisible : $name")
            name to (readWav(bytes) ?: return fail("$name n'est pas un fichier WAV PCM 16 bits mono à 16 kHz."))
        }
    }
    return try {
        val held = lock(directory) ?: return fail("Un relais utilise déjà la session. Arrêtez-le, puis recommencez.")
        held.use {
            val store = FileStore(directory)
            val http = OkHttpClient()
            val clock = Clock.systemDefaultZone()
            val session = Session(store, http, clock)
            runBlocking {
                when (name) {
                    "connexion" -> {
                        val previous = store.load()
                        SignIn(http, clock).begin(args[1], "Relais du badge", "dans le Terminal").use { attempt ->
                            out("Approuvez la connexion dans le navigateur.")
                            if (!open(attempt.url)) out("Le navigateur ne s'est pas ouvert. Allez à :\n${attempt.url}")
                            attempt.await(store::save)
                        }
                        if (previous != null && !revoke(previous, http, clock)) {
                            out("Le serveur n'a pas confirmé la révocation de l'ancienne session.")
                        }
                        out("Connecté au compte ${session.accountName()}.")
                        0
                    }
                    "etat" -> {
                        if (store.load() == null) return@runBlocking fail(HOW_TO_SIGN_IN)
                        val name = session.accountName()
                        val stored = store.load()!!
                        val dates = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(ZoneId.systemDefault())
                        fun date(seconds: Long) = dates.format(Instant.ofEpochSecond(seconds))
                        val version = session.serverVersion()
                        out("Compte : $name")
                        out(
                            stored.refreshExpiresAt?.let { "Session valable jusqu'au ${date(it)}." }
                                ?: "Accès valable jusqu'au ${date(stored.expiresAt)}, puis renouvelé automatiquement.",
                        )
                        out("Serveur : Open WebUI $version")
                        if (isNewer(version)) {
                            out("Attention : ce serveur est plus récent que $SUPPORTED_VERSION, la version prise en charge.")
                        }
                        0
                    }
                    "relais" -> {
                        if (store.load() == null) return@runBlocking fail(HOW_TO_SIGN_IN)
                        val settings = settings(directory) ?: return@runBlocking fail(
                            "Le fichier reglages.json du dossier de la session est invalide. Corrigez-le ou effacez-le.",
                        )
                        relay(relay ?: error("no relay"), store, http, clock, settings, out)
                    }
                    "alertes", "repondre" -> {
                        if (store.load() == null) return@runBlocking fail(HOW_TO_SIGN_IN)
                        val web = WebUi(session, http, clock, { UUID.randomUUID().toString() })
                        if (name == "repondre") {
                            reply(web, args[1], out)
                        } else {
                            alerts(Live(session, http) { System.nanoTime() / 1_000_000 }, web, clock, out, args.getOrNull(2))
                        }
                    }
                    "modeles", "essai" -> {
                        val server = store.load()?.server ?: return@runBlocking fail(HOW_TO_SIGN_IN)
                        // Renewed here when needed, as the call asks for the same margin.
                        session.token(5.minutes)
                        val known = WebUi(session, http, clock, { UUID.randomUUID().toString() })
                            .models(choose = model == null)
                        if (model != null && model !in known.listed) {
                            return@runBlocking fail(
                                "Le modèle $model n'est pas dans la liste du serveur. Voyez : badge-relais modeles",
                            )
                        }
                        known.discarded.forEach { (id, why) -> out("Choix par défaut écarté, $id : $why") }
                        val chosen = model ?: known.chosen ?: return@runBlocking fail(
                            "Aucun modèle utilisable sans machine sur ce compte. Choisissez-en un avec --modele <id>.",
                        )
                        if (name == "modeles") {
                            known.usable.forEach { out(if (it == chosen) "$it  (choix par défaut)" else it) }
                            return@runBlocking 0
                        }
                        out("Modèle : $chosen")
                        val calls = Job(coroutineContext.job)
                        val call = Call(
                            CoroutineScope(coroutineContext + calls),
                            clock,
                            { SocketBridge(http) },
                            { Auth(server, session.token(5.minutes), chosen) },
                        )
                        try {
                            trial(call, files, clock, out)
                        } finally {
                            calls.cancel()
                        }
                    }
                    else -> when {
                        store.load() == null -> {
                            store.clear()
                            out("Aucune session à fermer.")
                            0
                        }
                        session.signOut() -> {
                            out("Session révoquée et effacée.")
                            0
                        }
                        else -> fail("La session est effacée de ce Mac, mais le serveur n'a pas confirmé sa révocation.")
                    }
                }
            }
        }
    } catch (failure: SignInFailed) {
        fail(
            when (failure.reason) {
                SignInFailed.Reason.BAD_ADDRESS -> "Adresse refusée : elle doit être en HTTPS (HTTP seulement pour 127.0.0.1)."
                SignInFailed.Reason.REFUSED -> "La connexion a été refusée. Recommencez avec la commande connexion."
                SignInFailed.Reason.TIMED_OUT -> "Aucune approbation reçue en 10 minutes. Recommencez."
                SignInFailed.Reason.NOT_SAVED -> "La session n'a pas pu être enregistrée sur ce Mac. Recommencez."
            },
        )
    } catch (_: SessionExpired) {
        fail("La session n'est plus valable. $HOW_TO_SIGN_IN")
    } catch (_: ServerUnreachable) {
        fail("Le serveur ne répond pas. Réessayez plus tard.")
    } catch (failure: ServerError) {
        fail("Le serveur a répondu de façon inattendue (HTTP ${failure.status}).")
    } catch (failure: Exception) {
        // The class alone: a message often names the server.
        fail("Erreur inattendue (${failure.javaClass.simpleName}).")
    }
}
