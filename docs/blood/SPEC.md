# RELAIS en Blood : spécification

Point de départ : la version 2.3.

## But

`main` contient l'application Android RELAIS écrite en Blood. Ses fonctions sont celles de la version 2.3, aux écarts et aux corrections près listés ici. Il est écrit de façon native en Blood : il n'imite ni Kotlin, ni Java, ni OkHttp.

## Périmètre

| Élément | Décision |
| --- | --- |
| `app` | Converti en entier. |
| `relay` | Converti en entier. |
| `scripts`, Gradle | Remplacés par un outil Blood. |
| `mac` | **Supprimé** avec ses tests. Il ne servait qu'à des essais. Le simulateur du badge n'a donc plus de relais dans ce dépôt. |

Aucune fonctionnalité n'est ajoutée. La conversion a reproduit les bugs de l'original ; la version 2.4 les corrige (voir « Corrections de la version 2.4 »).

## Comportements à reproduire

Les inventaires font partie de cette spécification. Chaque ligne numérotée est un comportement obligatoire.

| Fichier | Numéros | Nombre |
| --- | --- | --- |
| [`inventaire/relay.md`](inventaire/relay.md) | R-001 à R-380 | 380 |
| [`inventaire/app.md`](inventaire/app.md) | A-001 à A-280 | 280 |
| [`inventaire/outils.md`](inventaire/outils.md) | O-001 à O-006 | 6 |

- L'inventaire fait foi. Les renvois au code de l'original disent seulement d'où vient un comportement.
- Pour le texte, Unicode, JSON, les adresses et les nombres, la bibliothèque standard de Blood fait foi.
- Les bugs B-01 à B-17 de `relay.md` et 1 à 7 de `app.md` ne sont plus reproduits depuis la version 2.4. Quand un inventaire décrit l'un d'eux, le tableau des corrections fait foi.
- Un comportement interne qui n'existe que par Kotlin ou OkHttp (sections « API » des inventaires) se juge à son effet visible.

### Données conservées

La mise à jour depuis la version 2.3 garde la session, les réglages et le badge associé. L'identifiant de l'application, le fichier de préférences `relais`, ses clés et ses types, la clé du Keystore et le format du coffre restent identiques. L'APK livré est signé avec la clé des versions publiées, dont l'empreinte SHA-256 commence par `9ed843c5`.

## Écarts acceptés

| N° | Écart |
| --- | --- |
| E-01 | HTTPS et WSS utilisent TLS 1.3 seulement. Le serveur doit l'accepter. |
| E-02 | L'APK ne contient que l'architecture arm64. |
| E-03 | Les WebSocket ne proposent pas la compression `permessage-deflate`. |
| E-04 | Une erreur interne de connexion dit « La connexion a échoué. Recommence. », sans nom de classe. |
| E-05 | Les écrans sont dessinés par le paquet `ui` de Blood avec Vulkan. Les textes, l'ordre, les couleurs, les dimensions, la police et les actions sont identiques. Le lissage du texte, l'ombre, la forme de l'interrupteur, l'effet de défilement et les animations peuvent différer. |
| E-06 | Les en-têtes HTTP automatiques d'OkHttp peuvent différer, et `User-Agent` est `RELAIS`. |

### Écarts voulus par le passage au Blood natif

| N° | Écart |
| --- | --- |
| E-07 | Un texte qui n'est pas du JSON standard n'est pas lu. Une autorisation montre alors ses arguments bruts, une question n'est pas annoncée au badge, et un titre est remplacé par le début de la question. |
| E-08 | Les limites de 100, 32 000, 64 000 et 100 000 se comptent en octets. |
| E-09 | Seuls les blancs ASCII sont retirés au bord d'un texte. |
| E-10 | Une date impossible donnée par le serveur est ramenée dans les limites du téléphone, au lieu de faire garder l'ancienne liste. |
| E-11 | L'adresse du serveur est normalisée par la règle WHATWG de `std.url`. |

## Corrections de la version 2.4

| Bug | Comportement corrigé |
| --- | --- |
| B-01 | La fin de la voix d'un tour abandonné est annoncée au badge. |
| B-02 | Un appel qui survit à une liaison perdue se ferme de nouveau après l'inactivité. |
| B-03 | L'appel garde avant d'être prêt autant de voix que le téléphone, soit 7,5 minutes. La transcription doit toujours aboutir en 15 s après l'envoi. |
| B-05 | Une trame en retard n'ajoute plus de silence à la suivante. |
| B-06 | Un titre ou une étiquette avec une apostrophe est lu tel quel. |
| B-07 | L'appel et le suivi d'une réponse mesurent leurs délais sans l'heure murale. |
| B-08 | Le rattrapage lit les pages de chats jusqu'à la dernière date vue, 20 pages au plus. |
| B-11 | L'identifiant d'une connexion doit avoir la forme entière d'un UUID. |
| B-13 | Une réponse dont l'arrêt n'est pas confirmé est donnée si elle se termine. Le serveur ne dit pas si elle a été coupée après coup : elle peut alors être partielle. |
| B-14 | Une alerte née pendant un essai attend le badge. |
| B-16 | Une question sans aucun choix accepte une phrase. Au-delà de 12 choix, les suivants restent à dire à la voix : c'est la limite du badge. |
| B-17 | Une coupe ne sépare plus une paire de substitution. |
| app 1 | L'essai de liaison se termine au bout de 30 s même si l'heure change. |
| app 2 | Une réponse GATT d'une autre nature ne termine pas l'opération en cours. |
| app 3 | Une association qui échoue rend à la liaison son réglage d'avant. |
| app 4 | Un appairage déjà disparu n'est plus attendu. |
| app 6 | Un essai arrêté après une minute de parole dit pourquoi. |
| app 7 | Le texte du réglage « Bip » cite les alertes. |

B-04 n'était qu'un commentaire. B-09, B-10, B-12, B-15 et app 5 n'existent pas dans le code Blood : l'arrêt a son propre délai, les codes d'un texte ne se confondent pas avec ses caractères, l'état n'a qu'un fil, une action du téléphone n'attend plus, et le récepteur de l'alarme tient le téléphone éveillé 15 s.

## Corrections après la version 2.5.1

Ces défauts ont été trouvés avec `pkg/verify`. `docs/blood/corrections.md` les décrit, avec leurs tests et leurs limites.

| Défaut | Comportement corrigé |
| --- | --- |
| 1 et 2 | Une demande du serveur reçoit une seule réponse, même si son contenu change pendant l'envoi, et elle n'est pas annoncée de nouveau une fois réglée. |
| 3 | Une demande d'une conversation supprimée ne revient pas. |
| 5 et 6 | La déconnexion envoie `POST /api/v1/auths/signout` avec le jeton de renouvellement, sans renouveler. Seul le statut 200 est une réussite. |
| 10 | Un geste du badge fait pendant l'envoi d'une réponse reçoit l'issue réelle sous son numéro. Un autre choix ou une autre phrase n'est jamais annoncé comme pris. |
| 11 | La déconnexion est envoyée une seconde fois, une seule, après une connexion perdue, et jamais après une réponse ou un délai dépassé. |
| 7 | La phrase en cours de dictée reste ouverte pendant un changement de conversation, 30 s au plus, puis le micro est libéré. |
| 8 | Un ancien `send` répété est ignoré. |
| 9 | Un message d'appairage en retard ne fait plus échouer une nouvelle association, sauf le reste noté dans `corrections.md`. |

**Numéro de réponse.** `choose`, `decide` et `dictate` peuvent porter un champ `answer`, un entier que le badge augmente à chaque geste. `alert_result` reprend ce champ, et le badge ignore un résultat d'un numéro plus ancien. Sans ce champ, le téléphone se comporte comme avant.

## Fichiers non Blood autorisés à la fin

- `app/AndroidManifest.xml` et `app/res/` : manifeste, icônes, thèmes, police, sons.
- `LICENSE`, `licenses/`, `README.md`, `docs/`.
- La maquette des écrans, `design/relais-app.bleed`.
- Les données de test : vecteurs partagés avec le firmware.
- `.gitignore`, `mise.toml` et les fichiers de verrouillage produits par Blood.

Tout autre fichier non Blood fait échouer la vérification. Le dépôt ne contient aucune source Kotlin, Java, C ou shell.

## Dépendances

| Dépendance | Origine | Remplace |
| --- | --- | --- |
| Blood `v0.0.28`, commit `c3b7430d145ebedb7248e0b92a86780d14c8c211` | Version dans `workspace.blood`, commit dans `package.lock` | Kotlin, Gradle |
| `std` | Blood | coroutines, kotlinx-serialization |
| `http`, `tls` | Paquets officiels | OkHttp, mockwebserver |
| `regex` | Paquet officiel, seulement si `std` ne suffit pas | `kotlin.text.Regex` |
| `ui`, `ui.android` | Paquets officiels | `android.widget` |
| `stack_ui` | Design system [Stack UI](https://github.com/supergeoff/stack-ui), version dans `screens/package.blood` | Couleurs et composants recopiés dans `screens` |
| `verify` | Paquet officiel, pour les tests seulement : il n'entre pas dans l'APK | |
| `jni` | Copie du paquet officiel dans le dépôt (licence MIT) | Appels Kotlin à Android |

Aucun autre paquet n'est retenu. Si un besoin apparaît, le seuil reste de 50 étoiles, avec les autres conditions du projet.

### Exceptions natives acceptées

1. **JNI** : Blood refuse `std.Unsafe` à un paquet externe, donc `jni` est copié et complété dans le dépôt.
2. **Hôte de `ui.android`** : l'outil de construction prend l'hôte officiel (C et Java) dans le dépôt de Blood au commit épinglé, vérifie ce commit, puis le compile. Ces sources restent dans un dossier ignoré par Git.
3. **Classes Android** : une douzaine de petites classes (activité, service, récepteurs, rappels) sont générées par Blood au format `.class`.

Le SDK Android 35, le NDK 27.2.12479018, un JDK 17 et Robolectric sont des outils de construction ou de test. Robolectric n'entre pas dans l'APK.

## Architecture

```text
Activité, service, récepteurs, Bluetooth, audio (classes générées)
        │ événements JNI                         ▲ appels JNI
        ▼                                        │
   boîte d'entrée ──► moteur (un fil) ──► effets ─┤
                        │      ▲                  │
                        ▼      │ résultats        ▼
                  tâches réseau et fichiers   état publié ──► écrans `ui`
```

- **Noyau sans Android.** Le téléphone, les alertes et l'appel sont des machines à états : un événement et une heure entrent, un nouvel état et des effets sortent. Les échanges réseau sont des fonctions séquentielles exécutées dans des tâches.
- **Moteur.** Un seul fil Java exécute la boucle du moteur. Il traite les événements dans leur ordre d'arrivée, ce qui remplace `limitedParallelism(1)`.
- **Android.** Un paquet regroupe tous les appels JNI. Aucun autre ne connaît une signature Java.
- **Écrans.** Ils lisent un instantané de l'état et envoient des messages au moteur. Ils n'appellent ni le réseau ni le Bluetooth.

## Preuves

| Niveau | Ce qu'il prouve | Référence |
| --- | --- | --- |
| Essais sur un vrai téléphone | Écrans (textes, ordre, actions), préférences, notifications et reprise des données | APK 2.3 publié |
| Tests Robolectric | Service, permissions, Bluetooth simulé, audio simulé | Tests et code de l'original |
| Tests Blood | Règles et cas limites de chaque module | Tests de l'original |

Les tests utilisent un faux serveur, un faux badge et des données inventées. Ils ne contactent jamais un vrai serveur. Le banc qui comparait le noyau au `relay` de l'original a été retiré.

Restent à essayer à la main : le vrai badge en Bluetooth, le son réel et la tenue de la liaison téléphone verrouillé.

## Performance

Les délais et cadences de l'original sont respectés. Aucun autre objectif chiffré n'est fixé.

## Vérification complète

`blood run tools.main -- verify` contrôle ces conditions sur un clone neuf :

1. `blood check`, `blood lint`, `blood test` et la construction de l'APK réussissent. Le workflow `release` contrôle la signature de l'APK publié.
2. Chaque comportement obligatoire est rattaché à un test qui passe, ou à une ligne de `preuves.md`. Les seuls écarts sont ceux de cette page. Le parcours du badge fonctionne dans Robolectric.
3. Aucun fichier non Blood n'existe hors de la liste, et aucune dépendance hors du tableau.
4. Il ne reste ni `TODO` ni fonction factice.
