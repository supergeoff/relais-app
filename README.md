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

Le badge doit avoir le firmware de son firmware en version 1.0.0 ou plus récente. Les alertes demandent la version 1.1.0 ; le reste fonctionne à partir de la 1.0.0. Si sa voix manque après une mise à jour du badge, oublie-le dans RELAIS puis associe-le de nouveau.

## Contenu du dépôt

| Dossier | Contenu |
| --- | --- |
| `app` | L'application Android. |
| `relay` | La bibliothèque Kotlin qui mène les appels avec Open WebUI, sans Android. L'application et le programme du Mac l'utilisent. |
| `mac` | Le programme qui exécute `relay` sur le Mac pour le simulateur du badge ([mode d'emploi](mac/README.md)). |
| `docs` | La maquette de l'application. |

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

Le projet demande un JDK 17 et le SDK Android 35, indiqué par la variable `ANDROID_HOME`.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

L'APK est produit dans `app/build/outputs/apk/debug/`.

Depuis le Mac, `scripts/apk.sh` lance la même commande sur la devbox, avec les fichiers du dossier même s'ils ne sont pas commités, puis rapporte l'APK au même endroit. Le script demande un accès SSH à l'hôte `devbox`, où le SDK est dans `~/Android/Sdk` et le JDK est fourni par `mise`.

## Police

L'interface utilise Figtree, sous [licence OFL](licenses/OFL-Figtree.txt).

## Licence

RELAIS est distribuée sous GPLv3, voir [LICENSE](LICENSE). Elle embarque OkHttp, Okio, les bibliothèques standard et de coroutines de Kotlin et kotlinx.serialization, sous licence Apache 2.0.
