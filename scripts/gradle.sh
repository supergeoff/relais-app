#!/usr/bin/env bash
# Lance les tâches Gradle données sur la devbox, à partir des fichiers de ce dossier,
# commités ou non. Exemple : scripts/gradle.sh :relay:test --tests 'relay.PhoneTest'
set -euo pipefail
if [ $# -eq 0 ]; then
  echo "Usage : scripts/gradle.sh <tâche Gradle>..." >&2
  exit 2
fi
cd "$(dirname "$0")/.."

# Le dossier distant est réservé à ce script. Les anciennes sources y sont effacées
# pour suivre les suppressions, et les caches de Gradle sont gardés.
git ls-files -coz --exclude-standard | perl -0 -lne 'print if -e' |
  COPYFILE_DISABLE=1 tar --no-xattrs --null -T - -cf - |
  ssh devbox 'mkdir -p ~/.cache/relais-montre-build && cd ~/.cache/relais-montre-build &&
    find . -type f -not -path "*/build/*" -not -path "./.gradle/*" -not -path "./.kotlin/*" -delete &&
    tar -xf -'

# Les arguments sont protégés pour le shell distant.
ssh devbox 'cd ~/.cache/relais-montre-build && export ANDROID_HOME="$HOME/Android/Sdk" &&
  ~/.local/bin/mise exec -- ./gradlew'"$(printf ' %q' "$@")"
