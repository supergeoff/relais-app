#!/usr/bin/env bash
# Compile l'APK sur la devbox à partir des fichiers de ce dossier, commités ou non,
# puis le rapporte dans app/build/outputs/apk/debug/.
set -euo pipefail
cd "$(dirname "$0")/.."

apk=app/build/outputs/apk/debug/app-debug.apk

# Le dossier distant est réservé à ce script. Les anciennes sources y sont effacées
# pour suivre les suppressions, et les caches de Gradle sont gardés.
git ls-files -coz --exclude-standard | perl -0 -lne 'print if -e' |
  COPYFILE_DISABLE=1 tar --no-xattrs --null -T - -cf - |
  ssh devbox 'mkdir -p ~/.cache/relais-app-build && cd ~/.cache/relais-app-build &&
    find . -type f -not -path "*/build/*" -not -path "./.gradle/*" -not -path "./.kotlin/*" -delete &&
    tar -xf -'

ssh devbox 'cd ~/.cache/relais-app-build && export ANDROID_HOME="$HOME/Android/Sdk" &&
  ~/.local/bin/mise exec -- ./gradlew testDebugUnitTest lintDebug assembleDebug'

mkdir -p "$(dirname "$apk")"
scp -q "devbox:.cache/relais-app-build/$apk" "$apk"
echo "APK : $PWD/$apk"
