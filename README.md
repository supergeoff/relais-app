# badge-relais

Relais sur le Mac entre le simulateur du badge vocal et Open WebUI. Le nom du projet est provisoire.

Le module `relay` est une bibliothèque Kotlin sans Android, destinée à être reprise par l'application du téléphone. Le module `mac` est le programme qui l'exécute sur le Mac. Le relais mène de vrais appels pour la page du simulateur du badge.

## Prérequis

[mise](https://mise.jdx.dev), qui installe le JDK 17 décrit dans `mise.toml`. Gradle vient avec le wrapper.

## Installation

```sh
mise install
mise exec -- ./gradlew check     # compile et teste
mise exec -- ./gradlew :mac:installDist
```

Le programme est alors dans `mac/build/install/badge-relais/bin/badge-relais`. Les commandes ci-dessous l'appellent `badge-relais`, à lancer avec `mise exec --`.

## Se connecter

```sh
badge-relais connexion https://adresse-de-votre-serveur
```

Le navigateur s'ouvre et vous approuvez la connexion.

## Lancer le relais

```sh
badge-relais relais      # ou badge-relais sans argument
```

Une fois « Relais prêt » affiché, ouvrez la page du simulateur à l'adresse `http://127.0.0.1:8765` (le simulateur se sert à part). Le relais n'écoute que sur `127.0.0.1:8766` et n'accepte que cette page. La voix sort sur la sortie audio par défaut du Mac. Ctrl-C arrête le relais.

Le Terminal affiche une ligne par événement (page reliée, appel, question, réponse, échec), sans aucun texte de conversation. Si la session n'est plus valable, arrêtez le relais, reconnectez-vous, puis relancez-le.

## Autres commandes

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

Pour tout effacer, arrêtez le relais, lancez `badge-relais deconnexion`, puis supprimez ce dossier.

## Licence

GPLv3, voir `LICENSE`.
