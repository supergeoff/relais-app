#!/usr/bin/env bash
# Compile l'APK sur la devbox à partir des fichiers de ce dossier, commités ou non,
# puis le rapporte dans app/build/outputs/apk/debug/.
set -euo pipefail
cd "$(dirname "$0")/.."

apk=app/build/outputs/apk/debug/app-debug.apk

scripts/gradle.sh testDebugUnitTest lintDebug assembleDebug

mkdir -p "$(dirname "$apk")"
scp -q "devbox:.cache/relais-montre-build/$apk" "$apk"
echo "APK : $PWD/$apk"
