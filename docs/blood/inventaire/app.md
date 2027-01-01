# Inventaire des comportements observables du module `app/`

Code de la version 2.3. Fichiers Kotlin cités par leur nom : dans `app/src/main/java/top/supergeoff/relais/` (et `ui/` pour Home, Health, Navigator, Pages, Ui). Ressources dans `app/src/main/res/`, `relay/…` dans `relay/src/main/kotlin/`.


## Démarrage, identité et manifeste

- **A-001** Paquet et applicationId `top.supergeoff.relais`, minSdk 31, targetSdk 35, compileSdk 35, versionCode 8, versionName `2.3.0` (12 et `2.5.2` depuis la version 2.5.2) — `app/build.gradle.kts:9-17`
- **A-002** Bluetooth LE est une fonction matérielle requise (`android.hardware.bluetooth_le`, required=true) — `AndroidManifest.xml:4`
- **A-003** Application `.App`, libellé `RELAIS`, icône `@mipmap/ic_launcher`, thème `@style/Relais`, `enableOnBackInvokedCallback=true` — `AndroidManifest.xml:20-27`
- **A-004** Aucune sauvegarde : `allowBackup=false` et règles d'extraction excluant les 9 domaines (root, file, database, sharedpref, external et device_root/file/database/sharedpref) en cloud et en transfert — `AndroidManifest.xml:22-24, data_extraction_rules.xml:4-25`
- **A-005** MainActivity exportée, `launchMode=singleTop`, `windowSoftInputMode=adjustResize`, MAIN + LAUNCHER — `AndroidManifest.xml:28-37`
- **A-006** RelayService non exporté, `foregroundServiceType=connectedDevice` — `AndroidManifest.xml:38-41`
- **A-007** AlarmReceiver non exporté, sans filtre — `AndroidManifest.xml:42`
- **A-008** BootReceiver non exporté, filtre `BOOT_COMPLETED` et `MY_PACKAGE_REPLACED` — `AndroidManifest.xml:43-48`
- **A-009** Au démarrage du téléphone ou après mise à jour, et pour ces deux actions seulement, BootReceiver appelle `RelayService.refresh` — `BootReceiver.kt:8-14`
- **A-010** Les objets partagés du processus (settings, badgeOutput, sound, watch, engine, micTrial) sont créés paresseusement ; `sound` et `engine` d'abord depuis le fil principal — `App.kt:25-79`
- **A-011** Le moteur tourne sur un répartiteur à une tâche à la fois (`limitedParallelism(1)`) avec SupervisorJob ; une exception non rattrapée est journalisée `Log.e("RELAIS", nom de classe)` seulement — `App.kt:39-45`
- **A-012** Le nom du téléphone transmis au relais est `Build.MODEL` — `App.kt:55`
- **A-013** « audible » est vrai seulement si `currentInterruptionFilter == INTERRUPTION_FILTER_ALL` (sinon pas de son d'alerte) — `App.kt:56-59`
- **A-014** À la création du moteur, les notifications « bloqué » d'un passage antérieur sont effacées ; celles de réponse terminée restent — `App.kt:85-87`
- **A-015** Les événements du moteur sont souscrits avant tout badge (UNDISPATCHED) et routés : Alert → alert, Gone → gone, Cleared → clear — `App.kt:89-97`
- **A-016** Tout changement d'appel ouvert, de compte, de type d'état d'essai ou de voix d'essai appelle `RelayService.refresh` sur le fil principal — `App.kt:72-77, App.kt:100-107`

## Permissions

- **A-017** Permissions déclarées : BLUETOOTH_SCAN (neverForLocation), BLUETOOTH_CONNECT, POST_NOTIFICATIONS, FOREGROUND_SERVICE, FOREGROUND_SERVICE_CONNECTED_DEVICE, CHANGE_NETWORK_STATE, RECEIVE_BOOT_COMPLETED, WAKE_LOCK, INTERNET, ACCESS_NETWORK_STATE, RECORD_AUDIO, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS — `AndroidManifest.xml:6-18`
- **A-018** CHANGE_NETWORK_STATE sert à autoriser le service connectedDevice sans badge — `AndroidManifest.xml:11-12`
- **A-019** Codes de demande : associer 1, Bluetooth 2, notifications 3, micro 4 — `MainActivity.kt:59-62`
- **A-020** « Associer » demande BLUETOOTH_SCAN + BLUETOOTH_CONNECT, plus POST_NOTIFICATIONS si SDK ≥ 33 — `MainActivity.kt:438-443`
- **A-021** Avant chaque demande, l'app retient les permissions déjà demandées et sans justification à montrer (« silencieuses »), puis marque toutes les permissions demandées — `MainActivity.kt:445-450, Home.kt:127-128`
- **A-022** Un refus est définitif si la permission est refusée, concernée, silencieuse avant et toujours sans justification ; la fiche de l'application est alors ouverte — `Home.kt:134-139, MainActivity.kt:457-486`
- **A-023** Une réponse vide (demande interrompue) est ignorée — `MainActivity.kt:454`
- **A-024** Réponse au code 1 : association lancée si SCAN et CONNECT accordées, sinon problème « Autorise les appareils à proximité. » — `MainActivity.kt:466-472`
- **A-025** Réponses aux codes 2 et 3 : `RelayService.refresh` dans tous les cas — `MainActivity.kt:473-480`
- **A-026** Réponse au code 4 : l'essai démarre même après refus, pour afficher la raison — `MainActivity.kt:481-485`
- **A-027** L'essai demande RECORD_AUDIO si absent, et POST_NOTIFICATIONS une seule fois dans la vie de l'app (SDK ≥ 33, non accordée, jamais demandée) — `Home.kt:149-153, MainActivity.kt:573-583`
- **A-028** Santé lue à chaque onResume : bluetooth = SCAN et CONNECT ; notifications = `areNotificationsEnabled` ; batterie = `isIgnoringBatteryOptimizations` — `MainActivity.kt:227-233`
- **A-029** Quand le Bluetooth devient autorisé, les sorties audio sont relues et le refus affiché est effacé — `MainActivity.kt:235-237`
- **A-030** Corriger Notifications : demande de permission si SDK ≥ 33 et non accordée, sinon réglages de notification de l'app — `MainActivity.kt:542-550`
- **A-031** Corriger Batterie : `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` avec `package:<nom>`, repli sur la liste d'optimisation, puis sur la fiche de l'app — `MainActivity.kt:551-567`
- **A-032** Ouvrir la fiche : `ACTION_APPLICATION_DETAILS_SETTINGS` avec `package:<nom>` — `MainActivity.kt:569-571`

## Réglages et préférences (fichier `relais`, MODE_PRIVATE)

- **A-033** Le fichier de préférences s'appelle `relais` ; toutes les écritures utilisent `apply()` — `App.kt:25, Settings.kt:133-135`
- **A-034** `model` (String) : modèle choisi ; absent = celui du compte — `Settings.kt:16-18`
- **A-035** `answer` (String `SILENT`/`BADGE`/`PHONE`) ; valeur inconnue = SILENT — `Settings.kt:21-27`
- **A-036** Migration : si `answer` est absent, l'ancien `mode` = `LOUD` donne PHONE, sinon SILENT ; l'ancienne clé n'est jamais effacée — `Settings.kt:22-24`
- **A-037** `deviceAddress` et `deviceName` (String) : appareil choisi, nul si l'un manque ; null efface les deux — `Settings.kt:29-34`
- **A-038** Une adresse stockée commençant par `XX:` est lue comme vide — `Settings.kt:31, Route.kt:31`
- **A-039** `idleSeconds` (Int) : 10, 20, 40 ou 60 ; défaut 20, aussi pour une valeur hors liste — `Settings.kt:36-38, Settings.kt:139-140`
- **A-040** `beepOn` (String `NONE`/`BADGE`/`PHONE`) ; valeur inconnue = BADGE — `Settings.kt:41-47`
- **A-041** Migration : si `beepOn` est absent, l'ancien booléen `beep` (défaut true) donne BADGE, false donne NONE — `Settings.kt:43-44`
- **A-042** `server` (String) : adresse du serveur, gardée après déconnexion — `Settings.kt:49-51, Engine.kt:581-583`
- **A-043** `account` (String) : nom du compte ; `""` = connecté sans nom connu, absent = aucun compte — `Settings.kt:53-55, Engine.kt:287-293`
- **A-044** `calledVersion` (String) : dernière version de serveur ayant répondu à un appel — `Settings.kt:58-60`
- **A-045** `alertsSeen` (Long, secondes du serveur) ; null retire la clé — `Settings.kt:63-69`
- **A-046** `badge` (String) : adresse Bluetooth du badge associé — `Settings.kt:72-74`
- **A-047** `badgeVersion` (Int ≥ 0) : version d'un badge incompatible, null retire la clé — `Settings.kt:77-83`
- **A-048** `badgeWithoutVoice` (Boolean, défaut false) — `Settings.kt:86-88`
- **A-049** `needsRepair` (Boolean, défaut false) — `Settings.kt:90-92`
- **A-050** `linkOn` (Boolean, défaut true) — `Settings.kt:94-96`
- **A-051** `battery` (Int) : pourcentage, lu seulement dans 0..100 — `Settings.kt:99-105`
- **A-052** `lastWake` (Long, ms depuis l'époque) — `Settings.kt:107-113`
- **A-053** `errorText` (String) et `errorTime` (Long, ms) : dernière erreur ; nulle sans texte — `Settings.kt:116-125`
- **A-054** `asked:<permission>` (Boolean) : permission déjà demandée — `Settings.kt:128-131`

## Coffre de session (Keystore)

- **A-055** Session chiffrée dans `filesDir/session`, fichier temporaire `session.tmp` — `App.kt:48, Vault.kt:31`
- **A-056** Format du fichier : IV de 12 octets puis sortie AES-GCM (étiquette de 128 bits à la fin) ; clair = JSON de `Stored` — `Vault.kt:24-26, Vault.kt:52-57`
- **A-057** Clé `AndroidKeyStore`, alias `session`, AES 256, GCM, sans bourrage, chiffrer + déchiffrer, sans authentification exigée — `Vault.kt:96-107`
- **A-058** L'IV est tiré par le Cipher : le Keystore refuse un IV fourni — `Vault.kt:54-56`
- **A-059** Une clé illisible (`UnrecoverableKeyException`) ou absente est remplacée par une nouvelle — `Vault.kt:88-93`
- **A-060** Lecture : null si fichier absent, plus court que 28 octets, ou étiquette fausse (`AEADBadTagException`) — `Vault.kt:37-50`
- **A-061** Une panne du Keystore devient `IOException("keystore")`, jamais une session absente — `Vault.kt:73-79`
- **A-062** Écriture atomique : fsync du temporaire, `ATOMIC_MOVE`, fsync du dossier, puis suppression du temporaire — `Vault.kt:58-70`
- **A-063** `clear` supprime le fichier et le temporaire — `Vault.kt:81-84`

## Compte et moteur

- **A-064** États du compte : None, Waiting(url), In(nom, serveur), Expired — `Engine.kt:64-74`
- **A-065** Au lancement, sans réseau : session lue → In ; pas de nom → None ; coffre en panne mais nom connu → In ; sinon Expired — `Engine.kt:285-295`
- **A-066** Se connecter ouvre une demande nommée `RELAIS` / `dans RELAIS`, publie l'URL à ouvrir puis attend l'approbation — `Engine.kt:462-471`
- **A-067** L'erreur précédente est effacée au moment même du toucher — `Engine.kt:451-455`
- **A-068** Une nouvelle demande remplace l'ancienne ; une approbation arrivée après annulation n'est pas enregistrée — `Engine.kt:457-461, Engine.kt:485-493`
- **A-069** Erreur : « Adresse refusée : elle doit commencer par https:// » — `Engine.kt:652`
- **A-070** Erreur : « La connexion a été refusée. Recommence. » — `Engine.kt:653`
- **A-071** Erreur : « Aucune approbation reçue en 10 minutes. Recommence. » — `Engine.kt:654`
- **A-072** Erreur : « La session n'a pas pu être enregistrée sur ce téléphone. Recommence. » — `Engine.kt:655`
- **A-073** Erreur : « Le serveur ne répond pas. Réessaie plus tard. » — `Engine.kt:657`
- **A-074** Erreur : « Le serveur a répondu de façon inattendue (HTTP <code>). » — `Engine.kt:658`
- **A-075** Erreur : « Erreur inattendue (<classe Java>). » : le nom de classe Kotlin est visible, donc à reproduire ou à décider — `Engine.kt:660`
- **A-076** Après connexion, l'ancienne session est révoquée et les notifications sont effacées — `Engine.kt:495-498`
- **A-077** Un autre serveur, ou un autre nom de compte, efface `model` et `alertsSeen` — `Engine.kt:501-506, Engine.kt:529-534`
- **A-078** Tant que le compte n'est pas confirmé par son nom, `alertsSeen` n'est ni lu ni écrit — `Engine.kt:193-203, Engine.kt:511`
- **A-079** L'état reste Waiting jusqu'à la lecture du nom et de la version, ou leur échec — `Engine.kt:514-520`
- **A-080** Se déconnecter efface session, `account`, `model`, `alertsSeen`, les notifications, puis révoque la session sur le serveur — `Engine.kt:572-589`
- **A-081** Une session expirée passe In à Expired une seule fois — `Engine.kt:443-448`
- **A-082** Modèle d'une conversation : réglage, sinon modèle trouvé pour le compte (gardé en mémoire), sinon échec NoModel — `Engine.kt:177-179`
- **A-083** Changement de compte : nouveau relais, voix arrêtée, badge informé par `Link(false)`, ancien appel fermé en 6 s au plus — `Engine.kt:302-323, Engine.kt:392-405, Engine.kt:51`
- **A-084** Les signaux du serveur sont suivis seulement si un badge est voulu et le compte In — `Engine.kt:326-331`
- **A-085** Retour du réseau : reconnexion complète ; contrôle : reconnexion si le suivi est terminé, sinon vérification — `Engine.kt:382-390`
- **A-086** Après chaque réponse, la version du serveur est relue et gardée dans `calledVersion` — `Engine.kt:418-431`
- **A-087** L'URL d'une notification est `<serveur>/c/<chat>` — `Engine.kt:435-440`
- **A-088** Une approbation est notifiée par l'appel seulement si les signaux du serveur ne sont pas joints — `Engine.kt:172-173`
- **A-089** Le dernier badge pris remplace le précédent ; un essai est refusé tant qu'un vrai badge est là — `Engine.kt:607-625`
- **A-090** Un message `Output` venu du badge est ignoré — `Engine.kt:638-642`
- **A-091** Rien n'est envoyé au badge avant le message `Link` du téléphone — `Engine.kt:211-216, Engine.kt:407-415`
- **A-092** Une action du moteur qui échoue n'arrête pas le moteur — `Engine.kt:265-278`

## Service de premier plan

- **A-093** Canal `link`, nom « Liaison avec le badge », importance LOW, notification d'identifiant 1 — `RelayService.kt:120-122, RelayService.kt:236-237`
- **A-094** `startForeground` avec le type CONNECTED_DEVICE est appelé en premier dans onStartCommand, qui renvoie START_STICKY — `RelayService.kt:141-163`
- **A-095** Démarrage refusé (IllegalStateException ou SecurityException) : problème « Android a refusé de démarrer la liaison. », essai de liaison en échec, START_NOT_STICKY — `RelayService.kt:147-171, RelayService.kt:330-345`
- **A-096** Actions d'intention : `associate`, `stop`, `test`, ou aucune — `RelayService.kt:153-162, RelayService.kt:238-240`
- **A-097** L'action `stop` met `linkOn` à false — `RelayService.kt:158`
- **A-098** Le service tourne si : connexion en attente, essai en cours, voix d'essai, ou badge voulu (`badge` présent, `linkOn`, pas `needsRepair`) — `RelayService.kt:67, RelayService.kt:98-103`
- **A-099** Sans permission Bluetooth, le badge seul ne justifie pas le service ; une association en cours le justifie toujours — `RelayService.kt:262-270`
- **A-100** Quand plus rien ne le justifie : retrait de la notification puis `stopSelf(dernier startId)` — `RelayService.kt:193-203`
- **A-101** Le lien Bluetooth vit sur un fil dédié `link` (HandlerThread) — `RelayService.kt:123-124`
- **A-102** Un service en fin de vie ne modifie pas l'état de son successeur — `RelayService.kt:127-134, RelayService.kt:173-182`
- **A-103** Notification permanente : ordre essai, code d'association, connexion au compte, aucun compte, puis état du lien — `RelayService.kt:51-64`
- **A-104** Textes : « Essai d'appel en cours », « Tape le code à six chiffres affiché sur le badge. », « Connexion au compte », « Aucun compte relié » — `RelayService.kt:52-55, RelayService.kt:43`
- **A-105** Textes : « Badge relié, appel en cours », « Badge relié », « En attente du badge », « Liaison arrêtée », « Aucun badge associé » — `RelayService.kt:57-60`
- **A-106** Textes : « Le badge ne reconnaît plus ce téléphone. Associe-le de nouveau. », sinon le mot de la pastille — `RelayService.kt:61-62, RelayService.kt:45`
- **A-107** Notification : icône `ic_notification`, continue, une seule alerte ; toucher ouvre MainActivity avec l'action `top.supergeoff.relais.HOME` — `RelayService.kt:205-223, MainActivity.kt:608`
- **A-108** Bouton « Ouvrir RELAIS » sans compte ; sinon « Arrêter » si `linkOn` et badge présent ; sinon aucun — `RelayService.kt:224-231`
- **A-109** Pastille : Arrêtée, Aucun badge, Recherche…, Connexion…, Association, En attente (neutres) — `RelayService.kt:30-35`
- **A-110** Pastille : Relié (succès), À associer (danger), Bluetooth coupé (neutre), Mets à jour le badge (danger), Mets à jour RELAIS (danger) — `RelayService.kt:36-40`
- **A-111** État sans connexion : REPAIR, puis NO_BADGE, puis OFF, puis WAITING ou mise à jour selon `badgeVersion` — `RelayService.kt:70-78`
- **A-112** Badge voulu sans permission : affiché « Arrêtée », avec le problème « Autorise les appareils à proximité. » — `RelayService.kt:81-82, RelayService.kt:273-281`
- **A-113** Associer force `linkOn` à true ; annuler rétablit la valeur trouvée au premier toucher — `RelayService.kt:283-298`
- **A-114** Oublier : efface badge, badgeVersion, badgeWithoutVoice, needsRepair, battery, lastWake, puis retire l'appairage Android — `RelayService.kt:300-317`
- **A-115** Appairage impossible à retirer : « Retire le badge dans les réglages Bluetooth d'Android. » — `RelayService.kt:44, RelayService.kt:313-315`
- **A-116** Refus d'essai de liaison : « Liaison arrêtée. », texte de réparation, « Aucun badge associé. », permission, « Active le Bluetooth. », ou mot de la pastille — `RelayService.kt:85-96`
- **A-117** Le problème affiché est effacé quand le badge est relié — `RelayService.kt:131`

## Notifications d'alerte

- **A-118** Canal `alerts`, nom « Alertes », importance DEFAULT — `Notices.kt:13, Notices.kt:34-36`
- **A-119** Identifiants : bloqué 2, connexion 3, réponse 4 ; l'étiquette des alertes est l'identifiant de la conversation (fin de l'URL) — `Notices.kt:14-19, Notices.kt:47-48`
- **A-120** Alerte sans contenu connu : titre « À valider dans Open WebUI », sans texte — `Notices.kt:23`
- **A-121** Permission : « Autorisation demandée : <texte> » ; question : « Question : <texte> » ; titre = conversation — `Notices.kt:24-25`
- **A-122** Message terminé : son texte, ou « Réponse terminée » s'il est vide — `Notices.kt:26`
- **A-123** Toucher une alerte ouvre l'URL (`ACTION_VIEW`) ; bouton « Ouvrir la conversation » — `Notices.kt:43-48`
- **A-124** Disparition d'une alerte : annulation des identifiants 2 et 4 pour la conversation — `Notices.kt:51`
- **A-125** L'effacement général s'appuie sur `activeNotifications`, donc aussi sur celles d'un passage antérieur — `Notices.kt:54-56`
- **A-126** Session expirée : « Reconnecte-toi à Open WebUI », bouton « Ouvrir RELAIS », action `top.supergeoff.relais.ACCOUNT` — `Notices.kt:65-69, MainActivity.kt:609`
- **A-127** Elle n'est postée que sur le passage In → Expired ; elle reste pendant une nouvelle connexion et part dès que l'état n'est plus Expired — `Notices.kt:30, Notices.kt:58-64`
- **A-128** Style : BigText si texte, annulation au toucher, une seule alerte sonore, bouton sans icône, FLAG_IMMUTABLE — `Notices.kt:72-82`

## Réveil, alarmes et réseau

- **A-129** Verrous partiels `relais:event`, `relais:delay`, `relais:check`, non comptés, toujours limités — `Watch.kt:139-147, Watch.kt:168-177`
- **A-130** Événement du serveur : 45 s ; sortie en cours ou lecture ailleurs : 5 s, sans raccourcir un maintien plus long — `Watch.kt:21-23, Watch.kt:81-94`
- **A-131** Pertes répétées : seule la première tient le processeur — `Watch.kt:82-84`
- **A-132** Délais en cours : 60 s renouvelées ; retour à zéro : 10 s — `Watch.kt:25-27, Watch.kt:97-105`
- **A-133** Alarme non exacte toutes les 15 min (`setAndAllowWhileIdle`, ELAPSED_REALTIME_WAKEUP), reposée à chaque passage — `Watch.kt:30, Watch.kt:115-118, Watch.kt:180-188`
- **A-134** Alarme et écran allumé : contrôle de la connexion avec 15 s de verrou — `Watch.kt:29, Watch.kt:108-112, Watch.kt:149-151`
- **A-135** Réseau par défaut disponible : reconnexion et 15 s de verrou, sauf le premier signalé si la connexion est déjà jointe — `Watch.kt:121-129`
- **A-136** Écoute SCREEN_ON (non exporté dès SDK 33) et réseau posées et retirées avec le suivi — `Watch.kt:190-209`
- **A-137** L'arrêt du suivi annule l'alarme et relâche les trois verrous — `Watch.kt:64-77`
- **A-138** AlarmReceiver construit le moteur s'il n'existe pas, puis contrôle — `Watch.kt:212-219`

## BLE : découverte et appairage

- **A-139** Nom annoncé `RELAIS` et service `6f1d0001-5b0e-4c55-9d0a-3f2b7c1e8a40` exigés ensemble ; filtre fait par l'app, pas par le scanner — `BadgeLink.kt:589-592, relay/link/Wire.kt:15-16`
- **A-140** Caractéristiques : VOICE …0002, TO_PHONE …0003 (notifiées), TO_BADGE …0004 (écriture avec réponse), SPEAKER …0005 (sans réponse), même suffixe — `relay/link/Wire.kt:18-28`
- **A-141** Descripteur CCCD `00002902-0000-1000-8000-00805f9b34fb` — `BadgeLink.kt:364`
- **A-142** Recherche en SCAN_MODE_LOW_LATENCY, limite 30 s, échec « Badge introuvable » — `BadgeLink.kt:609-610, BadgeLink.kt:440`
- **A-143** Échec du scanner : « Recherche impossible (<code>) » — `BadgeLink.kt:603-606`
- **A-144** Badge trouvé : arrêt du scan, état CONNECTING, limite d'appairage 60 s, échec « Association sans réponse » — `BadgeLink.kt:594-600, BadgeLink.kt:441`
- **A-145** Un ancien appairage Android est retiré avant (méthode cachée `removeBond` par réflexion), et la connexion attend BOND_NONE — `BadgeLink.kt:376-387, BadgeLink.kt:617-621, BadgeLink.kt:463-472`
- **A-146** Connexion d'association : `connectGatt(autoConnect=false, TRANSPORT_LE, PHY_LE_1M_MASK, handler)` — `BadgeLink.kt:675-682`
- **A-147** Non appairé pendant une association : état PAIRING puis `createBond` ; Android saisit le code dans sa propre fenêtre — `BadgeLink.kt:772-780`
- **A-148** Échecs : « Association impossible », « Association refusée », « Association échouée (<code>) », « Service du badge absent » — `BadgeLink.kt:420, BadgeLink.kt:476-481, BadgeLink.kt:680, BadgeLink.kt:715, BadgeLink.kt:778, BadgeLink.kt:797`
- **A-149** Bluetooth coupé pendant l'association : « Active le Bluetooth » ; permission absente : texte de permission — `BadgeLink.kt:449, BadgeLink.kt:581-586`
- **A-150** Le badge n'est gardé qu'après l'abonnement réussi à TO_PHONE ; un badge différent efface `badgeVersion` — `BadgeLink.kt:803-813`
- **A-151** Un échec d'association est affiché avec point et gardé sans point dans la dernière erreur, puis l'ancien badge est repris — `BadgeLink.kt:644-660`
- **A-152** Annuler une association ferme tout, efface le problème et revient au badge d'avant — `BadgeLink.kt:562-572`

## BLE : liaison et reconnexion

- **A-153** Attente du badge : `connectGatt(autoConnect=true)` sur l'appareil appairé, sinon adresse aléatoire (SDK ≥ 33) ou `getRemoteDevice` — `BadgeLink.kt:510-532`
- **A-154** Séquence : MTU 247, priorité HIGH, découverte des services, abonnement VOICE, abonnement TO_PHONE — `BadgeLink.kt:784-817`
- **A-155** Une opération GATT à la fois, délai maximal 10 s ; codes internes -1 (délai) et -2 (non démarrée) — `GattQueue.kt:39-60`
- **A-156** Une écriture de voix refusée ou échouée ne coupe pas le lien ; tout autre échec le coupe — `GattQueue.kt:13-31, BadgeLink.kt:834-854`
- **A-157** Coupure normale (statut 0 ou 0x13 après connexion) : attente reprise aussitôt ; autre coupure : nouvel essai après 5 s — `BadgeLink.kt:713-723, BadgeLink.kt:697-705`
- **A-158** Verrou `relais:retry` de 15 s pendant l'attente de 5 s — `BadgeLink.kt:425-426, BadgeLink.kt:701-704`
- **A-159** Statuts 0x05, 0x06, 0x0f, 0x3d, 0x89 hors association : badge à associer de nouveau — `BadgeLink.kt:362, BadgeLink.kt:716`
- **A-160** Clé manquante (`android.bluetooth.device.action.KEY_MISSING`), BOND_NONE ou connexion sans appairage : à associer de nouveau — `BadgeLink.kt:356, BadgeLink.kt:474-482, BadgeLink.kt:771`
- **A-161** Bluetooth éteint : lien fermé, état « Bluetooth coupé » ; rallumé : reprise après 5 s — `BadgeLink.kt:446-459`
- **A-162** Récepteur Bluetooth exporté dès SDK 33, livré sur le fil `link` — `BadgeLink.kt:494-505`
- **A-163** Service, VOICE, TO_PHONE ou TO_BADGE absent hors association : nouvel essai ; SPEAKER est facultatif — `BadgeLink.kt:793-800`
- **A-164** Verrou `relais:session` : 10 min tant que le badge est éveillé, 10 s quand il dit se reposer — `BadgeLink.kt:366-369, BadgeLink.kt:110, BadgeLink.kt:148-151`
- **A-165** Écritures et lectures selon la version : API à tableau d'octets dès SDK 33, ancienne API (`value`) en 31 et 32 — `BadgeLink.kt:745-753, BadgeLink.kt:819-874`

## Protocole de session du badge

- **A-166** Rien ne passe avant le `Hello` du badge ; l'app répond par sa version (1) puis le réglage du bip — `BadgeLink.kt:135-147, BadgeLink.kt:301-311`
- **A-167** Version plus petite : « Mets à jour le badge » ; plus grande : « Mets à jour RELAIS » ; version gardée, pas de liaison — `BadgeLink.kt:304-310`
- **A-168** Hello valide : `lastWake` daté, badge remis au moteur, état Relié — `BadgeLink.kt:312-321`
- **A-169** MTU de 23 par défaut, plafonné à 515 — `BadgeLink.kt:53, BadgeLink.kt:66, BadgeLink.kt:228-230`
- **A-170** Voix vers le badge seulement si SPEAKER existe et MTU ≥ 172 (9 + 160 + 3) — `BadgeLink.kt:55, BadgeLink.kt:318-319`
- **A-171** Un fragment écrit à la fois ; un message attend au plus une trame de voix, puis 2 trames passent entre deux fragments — `BadgeLink.kt:60, BadgeLink.kt:232-240, BadgeLink.kt:339-353`
- **A-172** 20 trames de voix en attente au plus (400 ms) ; la plus ancienne est jetée — `BadgeLink.kt:58, BadgeLink.kt:180-189`
- **A-173** Trame d'arrêt (9 octets) réessayée jusqu'à 50 fois ; 10 ms après un refus — `BadgeLink.kt:56-64, BadgeLink.kt:203-215, BadgeLink.kt:842`
- **A-174** Fermer une ligne jette ses trames en attente puis envoie l'arrêt éventuel — `BadgeLink.kt:192-200`
- **A-175** Message Battery : pourcentage gardé — `BadgeLink.kt:153`
- **A-176** Message ForgetPhone : `needsRepair`, version oubliée, lien fermé — `BadgeLink.kt:154-160`
- **A-177** Un échec dit au badge est gardé comme dernière erreur — `BadgeLink.kt:138`
- **A-178** Le badge reçoit le réglage du bip au Hello et à chaque changement (vrai si `beepOn` = BADGE) — `BadgeLink.kt:265-267, BadgeLink.kt:323-328`
- **A-179** Essai de liaison : durée jusqu'au Hello, ou jusqu'à la dernière écriture si déjà relié — `BadgeLink.kt:271-278, BadgeLink.kt:297-299, BadgeLink.kt:316`
- **A-180** Essai échoué après 30 s : « Badge introuvable. Allume-le, puis recommence. » — `BadgeLink.kt:52, BadgeLink.kt:67, BadgeLink.kt:282-287`
- **A-181** Bilan de voix en Log.d `RELAIS` : `voice: N frames sent, M dropped in T ms` — `BadgeLink.kt:219-225`

## Voix vers le badge

- **A-182** Entrée 24 kHz convertie en 16 kHz, blocs ADPCM de 320 échantillons (20 ms, 160 octets) — `BadgeLine.kt:54, BadgeLine.kt:70-74, BadgeLine.kt:121`
- **A-183** Avance maximale 400 ms sur l'horloge, et 8 trames au plus par 60 ms — `BadgeLine.kt:43, BadgeLine.kt:51-52, BadgeLine.kt:89-99`
- **A-184** Lecture estimée : début 220 ms après la première trame, et de nouveau après 200 ms à sec — `BadgeLine.kt:45-47, BadgeLine.kt:109-119`
- **A-185** Après 100 ms sans écriture, le dernier bloc est complété par du silence — `BadgeLine.kt:49, BadgeLine.kt:143-151`
- **A-186** La position ne recule jamais — `BadgeLine.kt:137-141`
- **A-187** Fermeture : trame d'arrêt seulement si des trames sont parties et que la voix n'est pas finie — `BadgeLine.kt:131-135`
- **A-188** Numéro de trame sur 16 bits, un nouveau flux par ligne depuis un départ aléatoire — `BadgeLine.kt:166, Sound.kt:62, Sound.kt:207`

## Audio du téléphone

- **A-189** Réponse : AudioTrack 24 kHz, 16 bits, mono, MODE_STREAM, tampon ≥ 4800 octets, USAGE_ASSISTANT + CONTENT_TYPE_SPEECH — `Sound.kt:219-222, Sound.kt:368-383, relay/call/LineSpeaker.kt:5-7`
- **A-190** Focus AUDIOFOCUS_GAIN_TRANSIENT pour la voix ; LOSS ou LOSS_TRANSIENT coupe la voix, pas le « duck » — `Sound.kt:224-232, Sound.kt:362-366`
- **A-191** Pas de voix si le mode audio n'est pas MODE_NORMAL ou si le focus est refusé — `Route.kt:108-109, Sound.kt:235-236`
- **A-192** Aucun focus pour la voix du badge ni pour les bips — `Sound.kt:204-208, Sound.kt:268`
- **A-193** Le silence est joué jusqu'à ce que la piste soit routée vers l'appareil demandé ; échec après 500 ms — `Route.kt:90, Route.kt:98-103, Sound.kt:334-352`
- **A-194** Un appareil qui échoue est écarté jusqu'au changement de route ou à la fin de l'appel — `Sound.kt:64-65, Sound.kt:122-125, Sound.kt:241-244`
- **A-195** Une piste reroutée ailleurs est mise en pause aussitôt — `Sound.kt:406, Sound.kt:451-459`
- **A-196** Écouteurs débranchés (`ACTION_AUDIO_BECOMING_NOISY`) ou retirés : silence avant toute autre route — `Sound.kt:100-108, Route.kt:112-121`
- **A-197** Route : PHONE → appareil choisi ; BADGE → badge s'il peut parler, sinon silence ; SILENT → silence — `Route.kt:50-54`
- **A-198** Appareil choisi absent : silence, jamais de repli sur le haut-parleur ; sans choix : haut-parleur intégré — `Route.kt:57-70`
- **A-199** Appareil retrouvé par adresse, sinon par nom si l'une des adresses est masquée — `Route.kt:62-67`
- **A-200** Sorties retenues : haut-parleur intégré, casque filaire (2 types), USB, A2DP, BLE, appareil auditif ; SCO exclu ; tri par id — `Route.kt:37-44, Route.kt:73-82`
- **A-201** Une montre est reconnue par la classe Bluetooth WEARABLE_WRIST_WATCH, si la permission existe — `Sound.kt:174-196`
- **A-202** Même sans route sonore, une relecture demandée sur le badge sort sur le haut-parleur — `Sound.kt:210-213`
- **A-203** Bips : fichiers bruts 16 kHz, 16 bits petit-boutiste, gain ×4 avec écrêtage — `Beep.kt:8-19`
- **A-204** Durées : open 200 ms, sent 600 ms, cancelled 560 ms, alert 800 ms (tailles 6400, 19200, 17920, 25600 octets) — `app/src/main/res/raw, Sound.kt:77-85`
- **A-205** Bip sur le téléphone seulement si `beepOn` = PHONE, mode normal et appareil présent — `Beep.kt:22-26`
- **A-206** Bip : USAGE_ASSISTANT + CONTENT_TYPE_SONIFICATION, 30 ms de zéros à la fin, limite durée + 1 s, puis 100 ms d'écoulement — `Sound.kt:39-42, Sound.kt:281-324`
- **A-207** Un nouveau bip remplace celui qui joue ; un bip s'arrête si l'appareil ou le mode change — `Sound.kt:128-133, Sound.kt:272-314, Beep.kt:29-30`
- **A-208** Retard du premier échantillon en Log.d `RELAIS` : `chime <cue>: first sample after N ms` — `Sound.kt:316`

## Micro et essai d'appel

- **A-209** AudioRecord VOICE_RECOGNITION, 16 kHz, mono, 16 bits, tampon ≥ 5120 octets, micro intégré préféré — `PhoneMic.kt:12, PhoneMic.kt:29-46`
- **A-210** Lectures de 1280 octets (40 ms) — `MicTrial.kt:13, MicTrial.kt:225-231`
- **A-211** Sans permission : SecurityException ; micro indisponible : null — `PhoneMic.kt:25-28, PhoneMic.kt:48-51`
- **A-212** États : Idle, Talking(niveau 0-100), Thinking, Waiting, Done, Failed — `MicTrial.kt:33-48`
- **A-213** Un essai crée une vraie nouvelle conversation, avec le tour 1 — `MicTrial.kt:16, MicTrial.kt:126-142`
- **A-214** Badge relié : « Le badge est relié. Attends qu'il se rendorme. » ; badge qui se réveille : « Le badge a pris la main. » — `MicTrial.kt:132, MicTrial.kt:304-309`
- **A-215** Micro : « Autorise le micro pour essayer un appel. », « Le micro ne s'ouvre pas. », « Le micro s'est arrêté. » — `MicTrial.kt:220, MicTrial.kt:253`
- **A-216** Parole limitée à 60 s : l'essai se ferme sans rien envoyer ni rien dire — `MicTrial.kt:18, MicTrial.kt:234-235`
- **A-217** Approbation attendue 10 min : « La réponse est dans Open WebUI. » — `MicTrial.kt:24, MicTrial.kt:182-192`
- **A-218** Voix attendue 3 s après la réponse, pendant lesquelles le service reste — `MicTrial.kt:21, MicTrial.kt:201-209`
- **A-219** Envoyer : l'envoi part après la fermeture du micro — `MicTrial.kt:145-152, MicTrial.kt:247-250`
- **A-220** Quitter l'écran ferme un essai qui écoute ; une réponse attendue continue ; une rotation ne ferme rien — `MicTrial.kt:156-158, MainActivity.kt:187-194`
- **A-221** Délais affichés depuis la fin de la phrase ; la réponse est datée de son premier son, sinon de son texte — `MicTrial.kt:271-291`
- **A-222** Mots d'échec : Téléphone introuvable, Pas de réseau, Liaison Bluetooth coupée, Service vocal indisponible, Je n'ai pas compris, Échec, Reconnecte-toi sur le téléphone — `MicTrial.kt:58-66`
- **A-223** Un essai échoué est gardé comme dernière erreur — `App.kt:69, MicTrial.kt:177-180`
- **A-224** Un changement de compte ferme l'essai — `MicTrial.kt:270`

## Écrans : cadre et navigation

- **A-225** Pages : RELAIS (accueil), Badge, Compte, Conversation, Diagnostic, Aide ; listes : MODEL et DEVICE — `Home.kt:25-28, Navigator.kt:5`
- **A-226** État gardé (rotation, redémarrage) sous les clés `page`, `sheet`, `address`, `silent` — `Navigator.kt:9-23, MainActivity.kt:146-151`
- **A-227** Retour : vers l'accueil depuis une page, puis quitte ; OnBackInvokedCallback seulement hors de l'accueil dès SDK 33 — `MainActivity.kt:207-224`
- **A-228** Une notification ouvre l'accueil ou Compte ; l'intention est ignorée après restauration ou depuis les applications récentes — `MainActivity.kt:128-144`
- **A-229** La page est redessinée en entier seulement si son état change, au plus tard chaque seconde ; défilement, focus et curseur sont gardés — `MainActivity.kt:97-102, MainActivity.kt:282-306`
- **A-230** Écran maintenu allumé pendant que l'on parle — `MainActivity.kt:309-310`
- **A-231** Les marges suivent barres système, découpe et clavier — `MainActivity.kt:118-124`
- **A-232** Quitter Diagnostic ferme un essai qui écoute — `MainActivity.kt:357-363`
- **A-233** Seuls les nouveaux messages sont annoncés à TalkBack ; rien pendant que le micro est ouvert — `MainActivity.kt:315-318, Home.kt:163-169, Home.kt:195`
- **A-234** En-tête d'accueil : marque, « RELAIS », pastille avec point (creux si neutre) ; ailleurs : bouton « Retour » et titre — `Pages.kt:96-111, Ui.kt:261-280`

## Accueil

- **A-235** Étapes : SIGN_IN, WAIT_BROWSER, PAIR, READY — `Home.kt:41, Home.kt:63-68`
- **A-236** Lignes READY : Badge, Compte, Conversation puis Diagnostic, Aide en deux cartes ; PAIR : Conversation, Diagnostic, Aide ; sans compte : Badge et Aide si un badge existe — `Home.kt:156-160, Pages.kt:166-182`
- **A-237** Un seul message, par priorité : session expirée, association ou réparation, version du badge, réglage du téléphone (avec badge), serveur plus récent — `Home.kt:92-109`
- **A-238** « Ta session a expiré. Reconnecte-toi pour reparler au badge. » — `Home.kt:96`
- **A-239** « Ton serveur est en version X. RELAIS a été vérifiée avec la 0.14.3. Ce message disparaîtra après un appel réussi. », bouton « Essayer un appel » — `Home.kt:102-107, relay/Host.kt:23`
- **A-240** Un problème de badge s'affiche s'il n'y a pas de message plus urgent, ou à la place du message de version — `Home.kt:201-203`
- **A-241** Étapes SIGN_IN et WAIT_BROWSER sans badge : bienvenue « Relie ton compte Open WebUI » et « Le badge capte ta voix, le téléphone mène la conversation dans ton compte. » — `Pages.kt:177-181, Pages.kt:199-212`
- **A-242** Ligne Badge : « Liaison arrêtée », ou « Relié » / « Dernier réveil … » / « Pas encore réveillé », puis « , batterie à N % » — `Home.kt:214-222`
- **A-243** Ligne Compte : nom et hôte séparés par une virgule — `Home.kt:235-239`
- **A-244** Ligne Conversation : modèle ou « Celui de mon compte », puis réponse écrite / sur le badge / sur <appareil ou le téléphone> — `Home.kt:241-250`
- **A-245** Lignes : « Essayer un appel ou la liaison » ; « Réglages du téléphone » ou « Un réglage est à corriger » — `Pages.kt:192-193, Health.kt:18-19`
- **A-246** Dates : « à HH:mm » le jour même, sinon « le dd/MM à HH:mm », locale française, fuseau du téléphone — `Home.kt:205-212`

## Compte

- **A-247** Champ « Adresse d'Open WebUI », exemple `https://chat.exemple.fr`, prérempli par le serveur connu, touche Aller = connexion — `Pages.kt:249-253, Ui.kt:185-205`
- **A-248** Bouton « Se connecter », « Se reconnecter » si un serveur est connu, « Connexion… » désactivé (opacité 0,4) avec « Annuler » — `Pages.kt:254-261`
- **A-249** Le navigateur s'ouvre seul dès l'URL connue et l'écran actif ; sans navigateur : « Aucun navigateur sur ce téléphone. » — `MainActivity.kt:413-429, Home.kt:172-176`
- **A-250** En attente : « Termine dans le navigateur », « Cette page se met à jour dès que tu as accepté. », « Annuler », « Rouvrir la page » — `Pages.kt:237-248`
- **A-251** Connecté : nom (ou hôte) et « Se déconnecter », placé dessous si l'échelle de police dépasse 1,15 — `Pages.kt:217-236, Home.kt:198`
- **A-252** « Version du serveur » : valeur ou « Inconnue », avec « Plus récente que RELAIS » ou « Vérifiée avec RELAIS » — `Home.kt:85-89, Pages.kt:303-304`

## Badge

- **A-253** Sans badge : « Aucun badge associé », « Allume le badge, puis touche Associer » ou le problème, bouton « Associer » — `Pages.kt:273-278`
- **A-254** Association : « Recherche du badge » / « Allume le badge », puis « Badge trouvé » / « En attente du code », bouton « Annuler » — `Pages.kt:267-272`
- **A-255** « Garder la liaison » (interrupteur) avec « Relié depuis HH:mm », dernier réveil, ou « Le badge ne peut pas joindre le téléphone » — `Pages.kt:291, Home.kt:225-230`
- **A-256** « Batterie » : « N % » ou « Inconnue », avec « Au dernier réveil » si non relié — `Pages.kt:288-292`
- **A-257** « Oublier ce badge », bouton « Oublier », sans confirmation, retour à l'accueil — `Pages.kt:293, MainActivity.kt:492-495`

## Conversation

- **A-258** « Modèle » ouvre « Modèle des nouvelles conversations » : « Celui de mon compte » puis les modèles ; « Chargement… » ; « La liste des modèles n'est pas disponible. » — `Pages.kt:309, Pages.kt:452-460`
- **A-259** « Bip » (Aucun, Badge, Téléphone), « Petits sons quand tu parles, envoies ou annules » — `Pages.kt:310-315`
- **A-260** « Réponse » (Silence, Badge, Téléphone), « Où la réponse est lue à voix haute » — `Pages.kt:316-321`
- **A-261** « Appareil », « Haut-parleur du téléphone ou écouteurs », visible si un son sort du téléphone — `Pages.kt:322-324, Pages.kt:335-348, Route.kt:47`
- **A-262** Liste « Appareil de sortie » : « Haut-parleur intégré », « Connectés en Bluetooth », « Branchés au téléphone », « Non connecté » — `Home.kt:181-192, Pages.kt:462-468`
- **A-263** « Fermer l'appel après » (10 s, 20 s, 40 s, 60 s), « Sans activité de ta part » — `Pages.kt:325-330`
- **A-264** Badge choisi sans voix : « Mets le badge à jour, puis oublie-le et associe-le de nouveau pour entendre la réponse. » — `Home.kt:112-114`

## Diagnostic

- **A-265** « Appel vocal » / « Avec le micro du téléphone », bouton « Essayer » — `Pages.kt:382-387`
- **A-266** Pendant la parole : « Le micro du téléphone est ouvert », 16 barres de 4 à 32 dp, « Annuler », « Envoyer » — `Pages.kt:388-393, Ui.kt:224-244, Ui.kt:359`
- **A-267** Attente : « Réponse en cours… » ou « À valider dans Open WebUI », « Annuler » — `Pages.kt:394-395`
- **A-268** Résultat : « Réussi », « Phrase comprise, en X,X s », « Réponse, en X,X s », « Fermer », « Parler encore » — `Pages.kt:396-407, Home.kt:260`
- **A-269** « Liaison Bluetooth » : « Le badge doit être allumé », « Essai en cours… », « Réussi, en X,X s » ou l'erreur — `Pages.kt:359-367`
- **A-270** « Dernière erreur » : « Aucune », ou texte, « aujourd'hui » et moment — `Pages.kt:368, Home.kt:252-257`

## Aide

- **A-271** « Alertes » : « Sur le badge » et « Sur le téléphone », avec leurs explications — `Pages.kt:418-429`
- **A-272** « Vérifié par RELAIS » : « Autorisation Bluetooth », « Notifications », « Batterie sans restriction », « Vérifié » ou « Corriger » — `Pages.kt:430-435, Home.kt:33-37`
- **A-273** Messages de santé : « Autorise les appareils à proximité. », « Autorise les notifications. », « L'économiseur de batterie peut couper la liaison avec le badge. » — `Health.kt:10-12`
- **A-274** « À faire une fois » : « Démarrage automatique », « Applications récentes », « Ouvrir la fiche de l'application » — `Pages.kt:436-444`

## Apparence

- **A-275** Police Figtree variable, graisses 400 à 700 par l'axe `wght` — `res/font/figtree.xml:4-7, Ui.kt:38, Ui.kt:63-69`
- **A-276** 23 couleurs en clair (dont le fond de l'icône) et 22 en sombre, choisies par `values-night` ; barres claires ou sombres avec le thème — `values/theme.xml:4-37, values-night/theme.xml:4-26`
- **A-277** Boutons de 36 dp visibles dans une cible de 48 dp ; trois genres : principal, secondaire, danger — `Ui.kt:92-109`
- **A-278** Liste montante en bas de l'écran, coins hauts de 24 dp — `MainActivity.kt:329-355, Ui.kt:247-250`
- **A-279** Titres de section affichés en majuscules, déclarés comme titres à TalkBack — `Ui.kt:343-348`
- **A-280** Icône adaptative avec version monochrome, fond #0A0A0A — `mipmap-anydpi/ic_launcher.xml:2-6, values/theme.xml:4`

## API Android : sous-classe, interface ou appel

### Sous-classes Java obligatoires

`java.lang.reflect.Proxy` ne sait réaliser que des interfaces. Chaque ligne ci-dessous exige donc du DEX.

| # | Classe étendue | Où | Méthodes à renvoyer vers le natif |
| --- | --- | --- | --- |
| 1 | `android.app.Application` (`.App`) | App.kt:24 | aucune redéfinie ; évitable si l'état passe dans le .so, mais c'est le bon endroit pour `System.loadLibrary` |
| 2 | `android.app.Activity` (`.MainActivity`) | MainActivity.kt:66 | onCreate, onNewIntent, onSaveInstanceState, onStart, onResume, onPause, onStop, onDestroy, onBackPressed, onRequestPermissionsResult |
| 3 | `android.app.Service` (`.RelayService`) | RelayService.kt:109 | onBind, onCreate, onStartCommand, onDestroy |
| 4 | `BroadcastReceiver` (`.BootReceiver`) | BootReceiver.kt:11 | onReceive |
| 5 | `BroadcastReceiver` (`.AlarmReceiver`) | Watch.kt:212 | onReceive |
| 6 | `BroadcastReceiver` dynamique, une classe pour trois usages | BadgeLink.kt:444, Sound.kt:100, Watch.kt:149 | onReceive |
| 7 | `BluetoothGattCallback` | BadgeLink.kt:707 | onConnectionStateChange, onMtuChanged, onServicesDiscovered, onDescriptorWrite, onCharacteristicWrite, les deux onCharacteristicChanged |
| 8 | `ScanCallback` | BadgeLink.kt:588 | onScanResult, onScanFailed |
| 9 | `AudioDeviceCallback` | Sound.kt:94 | onAudioDevicesAdded, onAudioDevicesRemoved |
| 10 | `ConnectivityManager.NetworkCallback` | Watch.kt:199 | onAvailable |
| 11 | `View.AccessibilityDelegate` | Ui.kt:322 | onInitializeAccessibilityNodeInfo, avec appel à super |

Il faut en plus une classe Java qui implémente `java.lang.reflect.InvocationHandler` avec une méthode native : `Proxy` a besoin d'un objet Java pour le recevoir. Total : 12 petites classes, dont 5 au manifeste. Aucune vue personnalisée, aucun `Handler`, `Thread` ou `Dialog` étendu.

Hors `app/`, le module `relay` étend `okhttp3.WebSocketListener` (classe abstraite) dans relay/webui/Live.kt:199 et relay/call/Bridge.kt:154. Si OkHttp est gardé, compter une classe de plus ; s'il est remplacé par du Blood, aucune.

### Interfaces (réalisables par Proxy)

| Interface | Où |
| --- | --- |
| `java.lang.Runnable` (Handler.post, postDelayed) | MainActivity.kt:95-102, BadgeLink.kt:439-442, GattQueue.kt:11 |
| `View.OnClickListener` | Ui.kt:108, Ui.kt:151, Ui.kt:182, Ui.kt:214, Ui.kt:320 |
| `CompoundButton.OnCheckedChangeListener` | Ui.kt:131 |
| `TextWatcher` | Ui.kt:197 |
| `TextView.OnEditorActionListener` | Ui.kt:202 |
| `View.OnApplyWindowInsetsListener` | MainActivity.kt:118 |
| `DialogInterface.OnCancelListener` | MainActivity.kt:338 |
| `OnBackInvokedCallback` (SDK ≥ 33) | MainActivity.kt:217 |
| `AudioManager.OnAudioFocusChangeListener` | Sound.kt:226 |
| `AudioRouting.OnRoutingChangedListener` | Sound.kt:406 |

Le gestionnaire doit aussi répondre à `equals`, `hashCode` et `toString`, que Proxy lui transmet : Android s'en sert pour retirer un écouteur.

### Simples appels

- Application : `NotificationManager`, `Notification` (Builder, Action.Builder, BigTextStyle), `NotificationChannel`, `PendingIntent`, `AlarmManager`, `Dialog`.
- Bluetooth : `BluetoothManager`, `BluetoothAdapter`, `BluetoothDevice` (dont `removeBond` cachée), `BluetoothGatt`, `BluetoothGattCharacteristic`, `BluetoothGattDescriptor`, `BluetoothClass`, `BluetoothLeScanner`, `ScanResult`, `ScanRecord`, `ScanSettings`. Constantes : `BluetoothProfile`, `BluetoothStatusCodes`.
- Contenu : `Context`, `Intent`, `IntentFilter`, `SharedPreferences` et son Editor, `ActivityNotFoundException`, `Uri`, `Resources`, `Configuration`, `ColorStateList`. Constantes : `PackageManager`, `ServiceInfo`, `Manifest`, `provider.Settings`.
- Système : `Bundle`, `Build`, `Handler`, `HandlerThread`, `Looper`, `PowerManager` et WakeLock, `SystemClock`, `Log`. `IBinder` n'apparaît que comme type de retour.
- Son : `AudioManager`, `AudioTrack`, `AudioRecord`, `AudioAttributes`, `AudioFormat`, `AudioFocusRequest`, `AudioDeviceInfo`, `AudioTimestamp`. Constantes : `MediaRecorder.AudioSource`.
- Réseau : `ConnectivityManager`, `Network`.
- Coffre : `KeyGenParameterSpec`, `KeyProperties`, avec `KeyStore`, `KeyGenerator`, `Cipher` et `GCMParameterSpec` de Java.
- Vues : `View`, `LinearLayout`, `FrameLayout`, `ScrollView`, `TextView`, `EditText`, `Button`, `ImageButton`, `ImageView`, `RadioButton`, `Switch`, `Window`, `WindowInsets`, `WindowManager.LayoutParams`, `OnBackInvokedDispatcher`, `AccessibilityNodeInfo`, `EditorInfo`.
- Dessin et texte : `Typeface`, `GradientDrawable`, `InsetDrawable`, `StateListDrawable`, `Icon`, `SpannableString`, `Spanned`, `Editable`, `ForegroundColorSpan`, `RelativeSizeSpan`, `TextUtils`, `InputType`, `TypedValue`, `Gravity`.
- Importées sans effet : `LayerDrawable` (Ui.kt:23), et `SuppressLint` qui n'est qu'une annotation de compilation.

## Construction de l'interface

Vues classiques créées en code, dans une seule activité (Ui.kt, Pages.kt). Ni Compose, ni fichier de mise en page XML, ni AndroidX dans les imports, ni dessin sur Canvas. Les fonds sont des `GradientDrawable`, les icônes des vecteurs XML. Chaque changement d'état reconstruit toute la page depuis `Shown` ; seules les barres du micro bougent sans cela (Ui.kt:236-243).

## Tests existants

216 tests dans 13 classes, en JUnit 4 sur JVM pure. Ni Robolectric, ni mock, ni androidTest. `SharedPreferences` est imitée en mémoire (SettingsTest.kt:11) et le serveur par MockWebServer.

| Classe | Tests | Classe | Tests |
| --- | --- | --- | --- |
| EngineTest | 39 | StatusTest | 16 |
| HomeTest | 30 | BadgeLineTest | 13 |
| MicTrialTest | 30 | SettingsTest | 9 |
| SessionTest | 28 | BeepTest | 8 |
| RouteTest | 24 | VaultTest | 7 |
| WatchTest | 7 | HealthTest | 3 |
| TokensTest | 2 | | |

Sans aucun test : GattQueue, BadgeLink (hors BadgeSession), Sound, PhoneMic, l'affichage de Notices, le cycle de vie de RelayService, MainActivity, Navigator, Pages, Ui. `keystoreKey` n'est pas testée non plus : VaultTest reçoit sa clé en paramètre.

## Bugs apparents de l'original

Constats de lecture, non reproduits sur appareil.

1. Essai de liaison qui peut rester bloqué. Le délai de 30 s est posé une seule fois sur l'horloge monotone (BadgeLink.kt:632), mais `tick` le vérifie avec l'heure murale (BadgeLink.kt:283, BadgeLink.kt:409). Si l'heure recule entre-temps, `tick` ne fait rien et n'est pas rappelé : « Essai en cours… » reste, sans bouton (Pages.kt:366), jusqu'à un Hello, un arrêt du lien ou la fin du processus.
2. Réponses GATT non vérifiées. `GattQueue.finished` termine l'opération en cours quel que soit le rappel reçu (GattQueue.kt:23, BadgeLink.kt:727-743). Un `onMtuChanged` spontané pendant une autre opération la validerait trop tôt.
3. `linkOn` non rétabli après un échec d'association. L'association le force à true (RelayService.kt:287) ; l'annulation le rétablit (RelayService.kt:296), mais pas `associationFailed` (BadgeLink.kt:644-655).
4. Attente inutile de 60 s. `unpair` renvoie true si l'appairage a déjà disparu (BadgeLink.kt:382) ; `pair` attend alors un BOND_NONE qui ne viendra pas (BadgeLink.kt:619-620).
5. Alarme sans effet après la mort du processus. `alarmed` arrive avant que le suivi soit actif, donc `check` ne fait rien et ne prend aucun verrou (Watch.kt:108-118, Watch.kt:212-218).
6. Fin silencieuse d'un essai après 60 s de parole : retour à l'état initial sans message (MicTrial.kt:234-235). C'est voulu par un test (MicTrialTest.kt:357), mais surprenant.
7. Textes en retard : « Petits sons quand tu parles, envoies ou annules » oublie le bip d'alerte (Pages.kt:312, Sound.kt:82). Import `LayerDrawable` inutilisé (Ui.kt:23).

La version 2.4 les corrige : voir `../SPEC.md`, « Corrections de la version 2.4 ».
