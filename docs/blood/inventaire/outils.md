# Inventaire des outils de construction

Ces comportements viennent de `scripts/`, `mise.toml` et des fichiers Gradle, en version 2.3. L'outil Blood `relais-outils` les reprend.

- **O-001** Construire l'APK rejoue d'abord les tests et le contrôle statique, puis assemble l'APK et affiche `APK : <chemin absolu>` (`scripts/apk.sh`).
- **O-002** Une étape en échec arrête la suite avec un code différent de 0 (`scripts/apk.sh`, `scripts/gradle.sh`).
- **O-003** La construction distante envoie sur l'hôte SSH `devbox` les fichiers suivis et les fichiers non suivis non ignorés, commités ou non, puis rapporte l'APK (`scripts/gradle.sh`).
- **O-004** Le dossier distant est `~/.cache/relais-app-build`. Ses fichiers sources sont remplacés à chaque envoi, ses caches de construction sont gardés (`scripts/gradle.sh`).
- **O-005** Une commande sans argument obligatoire affiche son usage sur stderr et rend le code 2 (`scripts/gradle.sh`).
- **O-006** L'APK porte l'identifiant `top.supergeoff.relais`, la version 2.5.3, le code 13, le SDK minimum 31 et le SDK cible 35. Il est débogable (`app/build.gradle.kts`).
