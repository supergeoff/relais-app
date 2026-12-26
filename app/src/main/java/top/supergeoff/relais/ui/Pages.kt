package top.supergeoff.relais.ui

import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import relay.SUPPORTED_VERSION
import relay.isNewer
import top.supergeoff.relais.Account
import top.supergeoff.relais.Chosen
import top.supergeoff.relais.LinkStatus
import top.supergeoff.relais.LinkTest
import top.supergeoff.relais.Mode
import top.supergeoff.relais.Output
import top.supergeoff.relais.R
import top.supergeoff.relais.Settings
import top.supergeoff.relais.TrialState

/** Everything a page shows: it is drawn again only when this changes. */
data class Shown(
    val page: Page,
    val sheet: Sheet?,
    val home: Home,
    val account: Account,
    val status: LinkStatus,
    val problem: String?,
    val signInError: String?,
    val version: String?,
    val health: Health,
    val server: String?,
    val hasBadge: Boolean,
    val needsRepair: Boolean,
    val associating: Boolean,
    val linkOn: Boolean,
    val linkDetail: String,
    val battery: Int?,
    val beep: Boolean,
    val mode: Mode,
    val model: String?,
    val device: Chosen?,
    val idleSeconds: Int,
    /** The level of the microphone is left out: the bars are moved without a new page. */
    val trial: TrialState,
    val linkTest: LinkTest,
    val lastError: String,
    /** Null while they are asked for. */
    val models: Result<List<String>>?,
    val outputs: List<Output>,
)

/** What the pages ask for. */
interface Actions {
    fun open(page: Page)
    fun sheet(sheet: Sheet?)
    fun typed(address: String)
    fun signIn()
    fun cancelSignIn()
    fun reopenBrowser()
    fun signOut()
    fun associate()
    fun cancelAssociation()
    fun forget()
    fun keepLink(on: Boolean)
    fun model(model: String?)
    fun mode(mode: Mode)
    fun device(device: Chosen?)
    fun idle(seconds: Int)
    fun beep(on: Boolean)
    fun fix(fix: Fix)
    fun startTrial()
    fun sendTrial()
    fun closeTrial()
    fun tryLink()
    fun appSettings()
}

/** The pages of the mockup, thin over [Shown]. */
class Pages(private val ui: Ui, private val context: android.content.Context, private val actions: Actions) {
    /** The views that change without a new page, set by [body]. */
    var level: Ui.Level? = null
        private set
    var address: EditText? = null
        private set
    private lateinit var typedAddress: String

    fun header(shown: Shown): View {
        val row = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        if (shown.page == Page.HOME) {
            row.setPadding(ui.dp(16), ui.dp(12), ui.dp(12), ui.dp(12))
            row.addView(ui.icon(R.drawable.ic_mark, 32, null))
            val name = ui.text("RELAIS", 16, 700, line = 1.25f, tracking = 0.08f).apply { isAccessibilityHeading = true }
            row.addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = ui.dp(12) })
            row.addView(ui.pill().also { ui.paint(it, shown.home.pill, shown.home.tone, dot = true) })
        } else {
            row.setPadding(ui.dp(4), ui.dp(4), ui.dp(12), ui.dp(4))
            row.addView(ui.back { actions.open(Page.HOME) })
            val title = ui.title(shown.page.title).apply { isAccessibilityHeading = true }
            row.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = ui.dp(4) })
        }
        return row
    }

    fun body(shown: Shown, address: String): View {
        level = null
        this.address = null
        typedAddress = address
        val parts = when (shown.page) {
            Page.HOME -> home(shown)
            Page.BADGE -> badgePage(shown)
            Page.ACCOUNT -> accountPage(shown)
            Page.CONVERSATION -> listOf(conversation(shown))
            Page.DIAGNOSTIC -> listOf(diagnostic(shown))
            Page.HELP -> help(shown)
        }
        return ui.column(24, *parts.toTypedArray()).apply {
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(24))
            clipToPadding = false
        }
    }

    private fun button(label: String, kind: Ui.Kind = Ui.Kind.SECONDARY, action: () -> Unit) =
        ui.button(label, kind, compact = true, action = action)

    private fun notice(text: NoticeText): View {
        val buttons = text.fix?.let { fix ->
            val kind = if (fix == Fix.TRY_CALL) Ui.Kind.SECONDARY else Ui.Kind.PRIMARY
            arrayOf(button(fixLabel(fix), kind) { actions.fix(fix) })
        } ?: emptyArray()
        return ui.Notice(*buttons).apply { show(text.text, text.tone) }.view
    }

    private fun line(title: String, detail: String? = null, trailing: View? = null) =
        ui.Row(title, detail, trailing).view

    /** A line that opens something else, with its value at the right. */
    private fun nav(title: String, detail: String?, value: String? = null, action: () -> Unit): View {
        val end = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        value?.let {
            val text = ui.text(it, 14, 500, R.color.muted_foreground).apply {
                maxWidth = ui.dp(VALUE_WIDTH)
                gravity = android.view.Gravity.END
                setPadding(0, 0, ui.dp(6), 0)
            }
            end.addView(text)
        }
        end.addView(ui.icon(R.drawable.ic_chevron, 18, R.color.muted_foreground))
        return ui.Row(title, detail, end, action).view
    }

    private fun block(vararg children: View) = ui.column(14, *children).apply {
        setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14))
    }

    private fun home(shown: Shown): List<View> {
        val home = shown.home
        val parts = mutableListOf<View>()
        // While pairing, the problem is said on the line of the badge.
        val said = if (home.step == Step.PAIR) home.notice else problemNotice(home.notice, shown.problem)
        said?.let { parts += notice(it) }
        when (home.step) {
            Step.READY -> {
                parts += ui.section(
                    "",
                    nav("Badge", home.badge) { actions.open(Page.BADGE) },
                    nav("Compte", home.account) { actions.open(Page.ACCOUNT) },
                    nav("Conversation", home.conversation) { actions.open(Page.CONVERSATION) },
                )
                parts += ui.section(
                    "",
                    nav("Diagnostic", "Essayer un appel ou la liaison") { actions.open(Page.DIAGNOSTIC) },
                    helpLine(shown),
                )
            }
            Step.PAIR -> {
                parts += pairing(shown)
                parts += account(shown, "Compte")
            }
            Step.SIGN_IN, Step.WAIT_BROWSER -> if (shown.hasBadge) {
                parts += account(shown, "Compte")
                parts += ui.section(
                    "",
                    nav("Badge", home.badge) { actions.open(Page.BADGE) },
                    helpLine(shown),
                )
            } else {
                parts += welcome()
                parts += account(shown, "Compte")
            }
        }
        return parts
    }

    private fun helpLine(shown: Shown) = nav("Aide", healthSummary(shown.health)) { actions.open(Page.HELP) }

    private fun welcome(): View {
        val disc = ui.disc(R.drawable.ic_notification)
        val title = ui.title("Relie ton compte Open WebUI").apply { gravity = android.view.Gravity.CENTER }
        val body = ui.body("Le badge capte ta voix, le téléphone mène la conversation dans ton compte.").apply {
            gravity = android.view.Gravity.CENTER
        }
        return ui.column(8).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(16), ui.dp(32), ui.dp(16), ui.dp(8))
            addView(disc, LinearLayout.LayoutParams(ui.dp(72), ui.dp(72)).apply { bottomMargin = ui.dp(12) })
            addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(body, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    /** The account: signed in, waiting for the browser, or to sign in. */
    private fun account(shown: Shown, title: String): View {
        val account = shown.account
        if (account is Account.In) {
            val host = host(account.server)
            val signOut = button("Se déconnecter") { actions.signOut() }
            val line = if (account.name.isEmpty()) line(host, null, signOut) else line(account.name, host, signOut)
            return ui.section(title, line)
        }
        if (account is Account.Waiting) {
            val buttons = ui.row(
                button("Annuler") { actions.cancelSignIn() },
                button("Rouvrir la page", Ui.Kind.PRIMARY) { actions.reopenBrowser() },
            )
            return ui.section(
                title,
                line("Termine dans le navigateur", "Cette page se met à jour dès que tu as accepté."),
                block(buttons),
            )
        }
        val label = ui.text("Adresse d'Open WebUI", 14, 600)
        val field = ui.input(
            "Adresse d'Open WebUI", typedAddress, "https://chat.exemple.fr", actions::typed, actions::signIn,
        )
        address = field
        val connect = button(if (shown.server == null) "Se connecter" else "Se reconnecter", Ui.Kind.PRIMARY) {
            actions.signIn()
        }
        val error = shown.signInError?.let { notice(NoticeText(it, Tone.DANGER)) }
        return ui.section(title, block(*listOfNotNull(label, field, connect, error).toTypedArray()))
    }

    private fun pairing(shown: Shown): View {
        val cancel = { button("Annuler") { actions.cancelAssociation() } }
        val line = when {
            shown.associating && shown.status == LinkStatus.SEARCHING ->
                line("Recherche du badge", "Allume le badge", cancel())
            shown.associating -> line("Badge trouvé", "En attente du code", cancel())
            else -> line(
                "Aucun badge associé",
                shown.problem ?: "Allume le badge, puis touche Associer",
                // The message above has the button when the badge is to be associated again.
                if (shown.needsRepair && shown.account is Account.In) null
                else button("Associer", Ui.Kind.PRIMARY) { actions.associate() },
            )
        }
        return ui.section("Badge", line)
    }

    private fun badgePage(shown: Shown): List<View> {
        if (!shown.hasBadge || shown.needsRepair || shown.associating) {
            val again = if (shown.needsRepair && !shown.associating) {
                notice(NoticeText(top.supergeoff.relais.REPAIR_TEXT, Tone.DANGER, Fix.ASSOCIATE))
            } else {
                null
            }
            return listOfNotNull(again, pairing(shown))
        }
        val battery = ui.text(shown.battery?.let { "$it %" } ?: "Inconnue", 14, 600)
        val card = ui.section(
            "",
            line("Garder la liaison", shown.linkDetail, ui.switch("Garder la liaison", shown.linkOn, actions::keepLink)),
            line("Batterie", if (shown.status == LinkStatus.LINKED) null else "Au dernier réveil", battery),
            line("Oublier ce badge", null, button("Oublier", Ui.Kind.DANGER) { actions.forget() }),
        )
        return listOfNotNull(shown.problem?.let { notice(NoticeText(it, Tone.DANGER)) }, card)
    }

    private fun accountPage(shown: Shown): List<View> {
        if (shown.account !is Account.In) {
            val expired = shown.home.notice.takeIf { shown.account == Account.Expired }
            return listOfNotNull(expired?.let(::notice), account(shown, ""))
        }
        val version = shown.version
        val detail = when {
            version == null -> null
            isNewer(version) -> "Plus récente que RELAIS"
            version == SUPPORTED_VERSION -> "Vérifiée avec RELAIS"
            else -> null
        }
        val value = ui.text(version ?: "Inconnue", 14, 500, R.color.muted_foreground)
        return listOf(account(shown, ""), ui.section("", line("Version du serveur", detail, value)))
    }

    private fun conversation(shown: Shown): View {
        val rows = mutableListOf<View>()
        rows += nav("Modèle", null, shown.model ?: ACCOUNT_MODEL) { actions.sheet(Sheet.MODEL) }
        rows += choices(
            "Son de la réponse",
            if (shown.mode == Mode.LOUD) "À voix haute, sur l'appareil choisi"
            else "Dans tes écouteurs, sinon écrite sur le badge",
            listOf("Discret", "Haut-parleur"),
            shown.mode.ordinal,
        ) { actions.mode(Mode.entries[it]) }
        if (shown.mode == Mode.LOUD) {
            rows += nav("Appareil", null, shown.device?.name ?: PHONE) { actions.sheet(Sheet.DEVICE) }
        }
        rows += choices(
            "Fermer l'appel après",
            "Sans activité de ta part",
            Settings.IDLE_CHOICES.map { "$it s" },
            Settings.IDLE_CHOICES.indexOf(shown.idleSeconds),
        ) { actions.idle(Settings.IDLE_CHOICES[it]) }
        rows += line("Bip du badge", "Quand tu peux parler", ui.switch("Bip du badge", shown.beep, actions::beep))
        return ui.section("", *rows.toTypedArray())
    }

    private fun choices(
        title: String, detail: String, options: List<String>, selected: Int, choose: (Int) -> Unit,
    ): View = ui.column(10, ui.text(title, 15, 500), ui.text(detail, 13, 500, R.color.muted_foreground, 1.45f)).apply {
        addView(ui.segmented(title, options, selected, choose), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
    }

    private fun diagnostic(shown: Shown): View {
        val rows = trial(shown.trial).toMutableList()
        val test = shown.linkTest
        val result = when (test) {
            LinkTest.Idle -> "Le badge doit être allumé"
            LinkTest.Running -> "Essai en cours…"
            is LinkTest.Done -> "Réussi, en ${seconds(test.delayMs)}"
            is LinkTest.Failed -> test.text
        }
        val again = if (test == LinkTest.Running) null else button("Essayer") { actions.tryLink() }
        rows += line("Liaison Bluetooth", result, again)
        rows += line("Dernière erreur", shown.lastError)
        return ui.section("", *rows.toTypedArray())
    }

    private fun said(title: String, text: String) =
        ui.column(2, ui.text(title, 13, 500, R.color.muted_foreground), ui.text(text, 15, 400, line = 1.5f))

    private fun trial(state: TrialState): List<View> {
        fun cancel() = button("Annuler") { actions.closeTrial() }
        fun close() = button("Fermer") { actions.closeTrial() }
        fun again() = button("Parler encore", Ui.Kind.PRIMARY) { actions.startTrial() }
        fun under(title: String) = line("Appel vocal", title)
        return when (state) {
            TrialState.Idle -> listOf(
                line(
                    "Appel vocal", "Avec le micro du téléphone",
                    button("Essayer") { actions.startTrial() },
                ),
            )
            is TrialState.Talking -> {
                val bars = ui.Level()
                level = bars
                val send = button("Envoyer", Ui.Kind.PRIMARY) { actions.sendTrial() }
                listOf(under("Le micro du téléphone est ouvert"), block(bars.view, ui.row(cancel(), send)))
            }
            TrialState.Thinking -> listOf(under("Réponse en cours…"), block(cancel()))
            TrialState.Waiting -> listOf(under("À valider dans Open WebUI"), block(cancel()))
            is TrialState.Done -> {
                val badge = ui.pill().also { ui.paint(it, "Réussi", Tone.SUCCESS) }
                listOf(
                    line("Appel vocal", null, badge),
                    block(
                        said("Phrase comprise, en ${seconds(state.saidMs)}", state.said),
                        said("Réponse, en ${seconds(state.answerMs)}", state.answer),
                        ui.row(close(), again()),
                    ),
                )
            }
            is TrialState.Failed -> listOf(under(state.text), block(ui.row(close(), again())))
        }
    }

    private fun help(shown: Shown): List<View> {
        fun checked(title: String, right: Boolean, fix: Fix): View {
            val end = if (right) ui.pill().also { ui.paint(it, "Vérifié", Tone.SUCCESS) }
            else button(fixLabel(fix), Ui.Kind.PRIMARY) { actions.fix(fix) }
            return line(title, null, end)
        }
        return listOf(
            ui.section(
                "Vérifié par RELAIS",
                checked("Autorisation Bluetooth", shown.health.bluetooth, Fix.BLUETOOTH),
                checked("Notifications", shown.health.notifications, Fix.NOTIFICATIONS),
                checked("Batterie sans restriction", shown.health.battery, Fix.BATTERY),
            ),
            ui.section(
                "À faire une fois",
                line("Démarrage automatique", "Dans la fiche de l'application, active « Démarrage automatique »."),
                line(
                    "Applications récentes",
                    "Ouvre les applications récentes, appuie longuement sur RELAIS, puis touche le cadenas.",
                ),
                nav("Ouvrir la fiche de l'application", null) { actions.appSettings() },
            ),
        )
    }

    /** The content of the list open over a page. */
    fun sheet(shown: Shown): View {
        val options = mutableListOf<View>()
        var note: String? = null
        val title = if (shown.sheet == Sheet.MODEL) {
            options += ui.option(ACCOUNT_MODEL, null, shown.model == null) { actions.model(null) }
            val models = shown.models
            if (models == null) note = "Chargement…"
            else if (models.isFailure) note = "La liste des modèles n'est pas disponible."
            models?.getOrNull()?.forEach { model ->
                options += ui.option(model, null, shown.model == model) { actions.model(model) }
            }
            "Modèle des nouvelles conversations"
        } else {
            val chosen = shown.device
            options += ui.option(PHONE, "Haut-parleur intégré", chosen == null) { actions.device(null) }
            shown.outputs.forEach { output ->
                val selected = chosen != null &&
                    if (chosen.address.isEmpty() || output.address.isEmpty()) chosen.name == output.name
                    else chosen.address == output.address
                val detail = if (output.bluetooth) "Connectés en Bluetooth" else "Branchés au téléphone"
                options += ui.option(output.name, detail, selected) {
                    actions.device(Chosen(output.address, output.name))
                }
            }
            "Appareil de sortie"
        }
        val heading = ui.title(title).apply {
            isAccessibilityHeading = true
            setPadding(ui.dp(4), 0, ui.dp(4), 0)
        }
        val parts = listOfNotNull(heading, ui.section("", *options.toTypedArray()), note?.let(ui::body))
        return ui.column(12, *parts.toTypedArray()).apply {
            setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(28))
        }
    }

    private companion object {
        const val PHONE = "Téléphone"
        const val VALUE_WIDTH = 180
    }
}
