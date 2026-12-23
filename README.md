# badge-relais

Relais sur le Mac entre le simulateur du badge vocal et Open WebUI. Le nom du projet est provisoire.

Le module `relay` est une bibliothèque Kotlin sans Android, destinée à être reprise par l'application du téléphone. Le module `mac` est le programme qui l'exécute sur le Mac. À ce stade, seuls les messages du badge sont écrits.

## Prérequis

[mise](https://mise.jdx.dev), qui installe le JDK 17 décrit dans `mise.toml`. Gradle vient avec le wrapper.

## Commandes

```sh
mise install
mise exec -- ./gradlew check     # compile et teste
mise exec -- ./gradlew :mac:run  # affiche l'aide
```

## Licence

GPLv3, voir `LICENSE`.
