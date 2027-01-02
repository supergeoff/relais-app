# Blood natif : plan d'exécution

**But :** retirer le code qui imite Kotlin, en quatre lots testés séparément.

**Spec :** `docs/superpowers/specs/2027-01-02-blood-natif-design.md`

**Exécution :** directe, dans une seule session. Chaque lot se termine par `blood check`, `blood lint` et `blood test`.

## Points à surveiller

- Un texte accentué coupé au milieu d'un caractère : `floor_char_boundary`, testé dans `webui/history_tests.blood`.
- Une autorisation illisible : ses arguments bruts sont montrés, testé dans `webui/history_tests.blood`.
- Une date absurde du serveur : elle ne doit pas arrêter l'application, à tester dans `phone/phone_tests.blood`.
- Une demi-paire de substitution dans un message : le reste est lu, testé dans `net/json_tests.blood`.
- Une suite d'écritures de voix refusées : pas d'appels imbriqués sans limite, à tester dans `droid/ble/link_tests.blood`.

## Tâches

- [x] **1. Spec.** `SPEC.md`, `inventaire/relay.md` et `inventaire/app.md` : règles, écarts E-07 à E-11, textes corrigés.
- [x] **2. Textes et détails.** `phone/texts.blood`, `webui/json.blood`, `call/call.blood`, `app/pages.blood`, `core/state.blood`, `net/live.blood`, `droid/allowed.blood`, `phone/phone.blood`.
- [x] **3. JSON et adresse.** `net/json.blood`, `link/messages.blood`, `account/address.blood`, `account/sign_in.blood`.
- [x] **4. Bluetooth, sur une autre branche.** `droid/ble/link.blood`, `droid/ble/session.blood`, `app/effects.blood` et leurs tests.
