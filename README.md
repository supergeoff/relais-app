# RELAIS

RELAIS est l'application Android d'essai d'un badge vocal. Elle garde la liaison Bluetooth Low Energy avec le badge, même quand le téléphone est verrouillé, et mesure la fiabilité de ses réveils.

## Ce que fait l'application

- Elle s'associe au badge et se reconnecte à chacun de ses réveils.
- Elle lance et arrête des campagnes de réveils programmés.
- Elle compte les blocs de voix reçus et manquants, et permet de réécouter la dernière prise.
- Elle partage le relevé des mesures en CSV, quand l'utilisateur le demande.

## Contenu du dépôt

| Dossier | Contenu |
| --- | --- |
| `app` | L'application Android. |
| `relay` | La bibliothèque Kotlin qui mène les appels avec Open WebUI, sans Android. L'application doit la reprendre. |
| `mac` | Le programme qui exécute `relay` sur le Mac pour le simulateur du badge ([mode d'emploi](mac/README.md)). |
| `docs` | La maquette de l'application. |

## Vie privée

L'application n'a pas de serveur. L'adresse Bluetooth du badge et les mesures restent sur le téléphone. La voix n'est pas enregistrée dans un fichier. Pendant une séance, l'application appelle l'adresse publique de test de connexion de Google pour mesurer l'accès au réseau, sans y envoyer de mesure ni de voix.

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
