# badge-relais

Relais sur le Mac entre le simulateur du badge vocal et Open WebUI. Le nom du projet est provisoire.

Le module `relay` est une bibliothèque Kotlin sans Android, destinée à être reprise par l'application du téléphone. Le module `mac` est le programme qui l'exécute sur le Mac. À ce stade, les messages du badge et la session du compte sont écrits.

## Prérequis

[mise](https://mise.jdx.dev), qui installe le JDK 17 décrit dans `mise.toml`. Gradle vient avec le wrapper.

## Commandes

```sh
mise install
mise exec -- ./gradlew check     # compile et teste
mise exec -- ./gradlew :mac:installDist
mise exec -- mac/build/install/badge-relais/bin/badge-relais connexion https://adresse-de-votre-serveur
mise exec -- mac/build/install/badge-relais/bin/badge-relais etat
mise exec -- mac/build/install/badge-relais/bin/badge-relais deconnexion
```

La session est gardée dans `~/Library/Application Support/badge-relais/`, lisible par vous seul. Une seule commande à la fois peut l'utiliser.

## Licence

GPLv3, voir `LICENSE`.
