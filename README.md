# RELAIS

RELAIS est l'application Android d'un badge vocal. Le badge capte la voix, l'envoie au téléphone en Bluetooth, et RELAIS mène la conversation dans ton compte [Open WebUI](https://github.com/open-webui/open-webui).

## Ce que fait l'application

- Elle se connecte à un compte Open WebUI par le navigateur, avec la méthode de connexion du serveur.
- Elle s'associe au badge par un code à six chiffres et se reconnecte à chacun de ses réveils, même téléphone verrouillé.
- Elle envoie la question au serveur, puis dit la réponse sur le badge, sur le téléphone ou les écouteurs. Le bip et la réponse se règlent séparément. La réponse s'affiche toujours sur le badge, et en « Silence » elle n'est pas lue à voix haute. Il en va de même avec « Badge » tant que le badge n'est pas relié.
- Elle fait annoncer par le badge les questions, les demandes d'autorisation et les réponses terminées d'Open WebUI qui n'ont pas été lues, même au repos, et l'on peut répondre depuis le badge. Le téléphone les notifie en même temps, même sans badge à portée. Toucher la notification ouvre la conversation, et elle disparaît une fois la conversation lue ou la demande traitée.
- Tant qu'un compte est relié et qu'un badge est associé, elle garde une connexion permanente avec le serveur pour recevoir ces signaux.
- Elle retrouve chaque conversation dans l'historique d'Open WebUI.
- Elle permet d'essayer un appel avec le micro du téléphone, sans badge.

Le badge doit avoir son firmware RELAIS en version 1.0.0 ou plus récente. Les alertes demandent la version 1.1.0 ; le reste fonctionne à partir de la 1.0.0. Si sa voix manque après une mise à jour du badge, oublie-le dans RELAIS puis associe-le de nouveau.

## Contenu du dépôt

L'application est écrite en [Blood](https://github.com/anomalyco/blood), version 0.0.28.

| Dossier | Contenu |
| --- | --- |
| `link`, `net`, `account`, `webui`, `call`, `phone` | Le noyau, sans Android : messages du badge, connexion au serveur, appel vocal, alertes. |
| `core` | Les règles de l'application, sans Android : réglages, choix de la sortie du son, textes, veille. |
| `droid` | Tous les appels à Android : Bluetooth, son, notifications, coffre, préférences. |
| `jni` | Le pont entre Blood et Java, copié du dépôt de Blood et complété. |
| `screens` | Les écrans. |
| `app` | Le moteur, le service et les pages, avec le manifeste et les ressources. |
| `host` | Les fonctions qu'Android appelle, et la vue. |
| `robo` | Les tests de l'application au-dessus de Robolectric. |
| `tools` | La construction de l'APK, sa signature et la vérification complète. |
| `fakes` | Les faux serveurs dont `robo` se sert. |
| `design` | La maquette des écrans, `relais-app.bleed`. |
| `docs` | Le dossier du passage à Blood. |

La maquette `design/relais-app.bleed` s'ouvre avec [Bleed](https://github.com/anomalyco/bleed). Le code fait foi, et un changement d'écran se reporte dans ce fichier.

## Vie privée

RELAIS n'a pas de serveur à elle : elle parle seulement au badge et au serveur Open WebUI que tu choisis.

| Donnée | Ce qu'elle devient |
| --- | --- |
| Session du compte | Gardée sur le téléphone, chiffrée par une clé du Keystore d'Android. « Se déconnecter » l'efface. |
| Nom du compte, adresse du serveur, réglages, adresse Bluetooth et batterie du badge, dernière erreur | Gardés sur le téléphone, dans les préférences de l'application. |
| Date du dernier examen des réponses | Gardée sur le téléphone, pour ne pas annoncer deux fois ce qui a déjà été vu. Elle est effacée à la déconnexion. |
| Questions, demandes et réponses annoncées | Elles restent en mémoire le temps d'être traitées, et leur début s'affiche dans les notifications d'Android. RELAIS ne les enregistre pas. |
| Voix | Envoyée au serveur pour être comprise. Elle n'est jamais écrite dans un fichier du téléphone. |
| Conversations | Gardées par le serveur Open WebUI, pas par l'application. |

Rien n'est copié dans la sauvegarde Android ni pendant un transfert vers un autre téléphone. Le journal d'Android ne reçoit ni texte de conversation, ni session, ni adresse.

## Installer

Télécharger `relais-<version>.apk` depuis la [page des releases](../../releases), puis l'ouvrir sur un téléphone sous Android 12 ou plus récent. Ces APK d'essai sont signés avec une clé de développement.

## Compiler

Il faut Blood 0.0.28, un JDK 17, le SDK Android 35 (`ANDROID_HOME`), le NDK 27.2.12479018 (`ANDROID_NDK_HOME`), et les commandes `git`, `zip`, `curl` et `openssl`. `tools.main` lance le `blood` par défaut de la machine, sans lire la version du dépôt : `blood toolchain default 0.0.28` le règle.

```sh
blood test                            # tests
blood run tools.main -- apk           # tests, contrôle statique, puis APK signé
blood run tools.main -- robolectric   # facultatif : essais au-dessus d'Android simulé
```

L'APK est produit dans `build/relais.apk`, pour les téléphones arm64. Il est signé avec `~/.android/debug.keystore`, ou avec la clé que nomme `RELAIS_KEYSTORE`. Quand `RELAIS_SIGN_ON` nomme une machine, l'APK y est envoyé pour être signé avec sa clé, qui ne la quitte pas.

`blood run tools.main -- remote apk` lance la même commande sur une machine distante, avec les fichiers du dossier même s'ils ne sont pas commités, puis rapporte l'APK au même endroit. La commande demande un accès SSH à un hôte nommé `devbox`, où Blood est installé, où le SDK et le NDK sont dans `~/Android/Sdk` et où le JDK est fourni par `mise`.

## Publier

Changer la version dans `tools/build.blood`, `tools/build_tests.blood` et `docs/blood/inventaire/`, fusionner sur `main`, puis pousser un tag annoté dont le message donne les notes :

```sh
git tag -a v<version> -m "<notes>"
git push origin v<version>
```

Le workflow `release` joue les tests rapides, construit l'APK, le signe et publie la release. Un échec arrête la publication. La clé de signature vient du secret `RELAIS_KEYSTORE_BASE64` du dépôt (le trousseau encodé en base64), et une autre clé que celle des versions publiées est refusée.

## Tests

- Pendant le développement : `blood test <paquet>` sur ce qui change, puis `blood test --skip-tag verify`.
- Avant la production : le tag `v*` rejoue une seule fois les tests rapides.
- Sur une pull request, seul le contrôle de sécurité `securite` tourne. Aucun test n'y est rejoué, ni ailleurs.

`--skip-tag verify` laisse de côté les tests qui explorent ou rejouent les modèles `pkg/verify`, que `blood test --tag verify` lance.

## Police

L'interface utilise Figtree, sous [licence OFL](licenses/OFL-Figtree.txt).

## Licence

RELAIS est distribuée sous GPLv3, voir [LICENSE](LICENSE). Elle embarque des paquets de Blood, sous [licence MIT](licenses/MIT-Blood.txt), dont les [emprunts à des tiers](licenses/Blood-tiers.md) sont listés à part.
