# badge-relais

Relais sur le Mac entre le simulateur du badge vocal et Open WebUI. Le nom du projet est provisoire.

Le module `relay` est une bibliothèque Kotlin sans Android, destinée à être reprise par l'application du téléphone. Le module `mac` est le programme qui l'exécute sur le Mac. Le relais mène de vrais appels pour la page du simulateur du badge.

## Prérequis

[mise](https://mise.jdx.dev), qui installe le JDK 17 décrit dans `mise.toml`. Gradle vient avec le wrapper.

## Installation

Entrez dans le dossier du dépôt. Toutes les commandes de ce fichier se lancent depuis ce dossier.

```sh
cd badge-relais
mise install
mise exec -- ./gradlew check     # compile et teste
mise exec -- ./gradlew :mac:installDist
```

Le programme n'est pas dans le `PATH` : lancez-le par son chemin dans le dépôt.

## Se connecter

```sh
mise exec -- mac/build/install/badge-relais/bin/badge-relais connexion https://adresse-de-votre-serveur
```

Le navigateur s'ouvre et vous approuvez la connexion.

## Lancer le relais

```sh
mise exec -- mac/build/install/badge-relais/bin/badge-relais relais      # « relais » peut être omis
```

Ctrl-C arrête le relais. Il n'écoute que sur `127.0.0.1:8766` et n'accepte que la page du simulateur. La voix sort sur la sortie audio par défaut du Mac. Avec `relais --muet`, la réponse se déroule sans aucun son.

## Lancer le simulateur

Le simulateur vit dans le dépôt son firmware, qui décrit ses prérequis. Dans un autre Terminal, depuis le dossier de ce dépôt :

```sh
./scripts/web.sh
```

Ouvrez `http://127.0.0.1:8765/badge.html` (cette adresse exactement), choisissez « Relais du Mac », puis autorisez le micro quand le navigateur le demande.

Le Terminal du relais affiche une ligne par événement (page reliée, appel, question, réponse, échec), sans aucun texte de conversation. Si la session n'est plus valable, arrêtez le relais, reconnectez-vous, puis relancez-le.

## Autres commandes

Ajoutez le nom de la commande après `mise exec -- mac/build/install/badge-relais/bin/badge-relais`.

| Commande | Effet |
| --- | --- |
| `etat` | Affiche le compte, l'expiration et la version du serveur. |
| `deconnexion` | Révoque la session et l'efface. |
| `modeles` | Affiche les modèles utilisables et celui qui serait choisi. |
| `essai phrase.wav` | Envoie des fichiers WAV (PCM 16 bits mono à 16 kHz) dans un appel et affiche la réponse, sans rien écrire dans le compte. |
| `--help` | Liste les commandes. |

Une seule commande à la fois peut utiliser la session : arrêtez le relais avant d'en lancer une autre.

## Fichiers

Tout est dans `~/Library/Application Support/badge-relais/`, lisible par vous seul.

| Fichier | Contenu |
| --- | --- |
| `session.json` | L'adresse du serveur et la session du compte. |
| `reglages.json` | `modele`, le modèle des nouvelles conversations (`null` : celui du compte, puis celui du serveur), et `inactivite_secondes`, le délai avant la fermeture d'un appel (20). |
| `relay.lock` | Verrou d'une seule commande à la fois. |

Le relais lit `reglages.json` à son démarrage : relancez-le après un changement.

Pour tout effacer, arrêtez le relais, lancez la commande `deconnexion`, puis supprimez ce dossier.

## Licence

GPLv3, voir `LICENSE`.
