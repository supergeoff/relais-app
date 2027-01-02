# RELAIS en Blood natif : retirer l'imitation de Kotlin

Statut : approuvé le 2 janvier 2027.

## But

RELAIS doit être une application fonctionnelle écrite de façon native en Blood. Elle n'a plus à reproduire les détails de Kotlin, de Java, d'OkHttp ou des expressions régulières d'Android. Le chantier retire le code qui n'existe que pour cela, soit 700 à 900 lignes de production d'après une estimation par lecture.

## Ce qui ne change pas

- Les messages échangés avec le badge, leur format et leurs limites.
- La session, les réglages et le badge associé, conservés lors de la mise à jour.
- Les écrans, l'appel vocal, les alertes et leurs délais.
- Une demande d'autorisation n'est jamais approuvée sans avoir été montrée à la personne.
- L'architecture : le moteur à un seul fil, les effets, `jni`, `droid` et `host`.

## Approches

| Approche | Avantage | Inconvénient |
| --- | --- | --- |
| **A. Remplacer par lots, du moins risqué au plus risqué (retenue)** | Chaque lot se teste et s'annule seul. | Plusieurs commits à relire. |
| B. Tout remplacer en une fois | Un seul passage. | Un défaut Bluetooth serait difficile à distinguer d'un défaut de texte. |
| C. Regrouper les doublons sans changer le comportement | Aucun effet visible. | L'imitation de Kotlin reste. |

## Lot 1 : la spec

`docs/blood/SPEC.md` change sur trois points :

1. Le comportement utile est celui que décrivent les inventaires. Le code de l'original ne fait plus foi.
2. La règle « Android fait foi » pour les expressions régulières et Unicode est remplacée par « la bibliothèque standard de Blood fait foi ».
3. Une section « Écarts voulus » liste les différences visibles de ce document.

Les 666 numéros restent, car aucun de ceux qui ont été relevés ne décrit uniquement Kotlin. Le texte de R-087, R-106, R-161, R-230 et A-075 est corrigé, comme celui de tout autre numéro qu'un lot modifie. `tools/verify.blood` ne change donc pas. Les tests qui ne prouvent qu'une imitation sont retirés ou réécrits dans le lot qui retire le code.

## Lot 2 : textes et détails

| Code retiré | Remplacement | Effet visible |
| --- | --- | --- |
| Tables de `phone/texts_unicode.blood` | `std.text.decompose`, `mark_kind`, `is_alphanumeric`, `lower_char` | Aucun pour le français. |
| `trim` de Kotlin dans `webui`, `call`, `app` et `phone` | `std.text.trim` | Une espace insécable au bord d'un texte reste. |
| Longueurs UTF-16 (`taken`, `utf16_len`, `take_units`) | Coupe en octets avec `floor_char_boundary`, aux mêmes nombres | Un texte accentué très long est coupé un peu plus tôt. La limite du serveur ne peut pas être dépassée, car un texte a toujours au moins autant d'octets que d'unités UTF-16. |
| Détails d'expressions régulières dans `plain` | Même nettoyage du Markdown, avec les fonctions de `std` | Seuls des cas rares changent, comme `__` collé à un caractère inhabituel. |
| `core.sign_in_error` et `said` de `app/relay.blood`, en double | Une seule fonction, dans `core` | « Erreur inattendue (IOException) » devient « La connexion a échoué. Recommence. » |
| `User-Agent: okhttp/5.3.2` | `User-Agent: RELAIS` | Un filtre placé devant le serveur pourrait le refuser : à essayer sur le vrai serveur. |
| Bornes de dates de Kotlin | Une seule borne à la lecture | Une date absurde ne fait plus rejeter toute la liste. Elle ne doit jamais arrêter l'application. |
| `segment` de `webui/webui.blood` | `std.url.encode_component` | Aucun pour les identifiants habituels. |
| `core.new_messages`, `droid.permissions_for`, horloge de bureau de `net/live.blood`, `LAUNCHER_BACKGROUND` | Suppression, après contrôle des tests qui les appellent | Aucun. |

Les commentaires qui n'expliquent le code que par l'original sont réécrits dans les fichiers touchés.

## Lot 3 : JSON et adresse

**JSON.** `net/json.blood` et `standard` de `link/messages.blood` disparaissent au profit de `std.json`.

- Une demande d'autorisation illisible montre son texte brut. Un test doit le prouver avant la suppression de `read_json_shown`.
- Un titre illisible est remplacé par le début de la question, comme aujourd'hui.
- Des arguments mal formés pendant un appel vocal coupent déjà l'appel. Cela arrivera aussi pour les écritures que seul kotlinx acceptait, comme un saut de ligne brut dans un texte.
- Avant de toucher à `link`, la façon dont le firmware écrit son JSON est lue dans `relais-esp`. S'il produit autre chose que du JSON standard, cette partie du lot est abandonnée.

Constats faits pendant la réalisation :

- Le firmware écrit son JSON avec `std.json.encode` (`badge/wire.blood`), donc la lecture stricte lui convient.
- Une question `ask_user` dont les arguments ne sont pas du JSON standard, par exemple avec `True` ou `None` à la façon de Python, n'est plus lue. Le badge ne l'annonce donc plus, alors qu'il l'annonçait auparavant.
- Une adresse de serveur tapée avec une espace insécable est refusée.

**Adresse.** `account/address.blood` utilise `std.url.parse`, puis refuse tout ce qui n'est pas HTTPS ou HTTP vers `127.0.0.1`, ainsi qu'un utilisateur, un `?` ou un `#`. La barre finale est retirée. L'adresse n'est lue qu'à la connexion, donc une session déjà enregistrée n'est pas touchée. `https://exemple.fr:+80` et les adresses IPv4 écrites en IPv6 ne reçoivent plus de traitement particulier. `percent_decode`, qu'utilise aussi `account/sign_in.blood`, est remplacé par les fonctions de `std.url`.

## Lot 4 : Bluetooth

Aujourd'hui, chaque écriture vers le badge est déposée dans la file du moteur, puis reprise au tour suivant, comme le faisait `handler.post`.

```text
Avant : session ──► Out.Post ──► file du moteur ──► Event.Posted ──► opération GATT
Après : session ──► opération GATT
```

`Post`, `Waiting`, `posts`, `Out.Post` et `Event.Posted` disparaissent. Les contraintes sont les suivantes :

- Il n'y a toujours qu'une opération GATT à la fois, dans le même ordre.
- La réparation d'un badge qui a oublié le téléphone s'exécute après les autres effets du même événement.
- Une suite d'écritures de voix refusées ne doit pas produire d'appels imbriqués sans limite.

**Effet accepté.** Si la liaison se coupe au moment exact d'une écriture, Android peut refuser l'écriture avant d'annoncer la coupure. La reconnexion attend alors 5 secondes au lieu d'être immédiate. Les tests de A-171 et A-176 qui décrivent l'attente dans la file sont réécrits.

## Vérification

- Après chaque lot : `blood check`, `blood lint` et `blood test`. Un passage de `blood test` avant le lot 1 sert de référence.
- À la fin : construction de l'APK, tests Robolectric et `blood run tools.main -- verify`.
- À la main, avant la fusion : connexion au vrai serveur, question vocale, alerte et autorisation, puis coupure et retour du vrai badge.

Chaque lot a son commit. Les lots 1 à 3 font une pull request et le lot 4 en fait une autre, pour que l'essai du badge ne bloque pas le reste.

## Hors du chantier

- Le cycle de vie des pages, les écrans et la maquette `design/`.
- La connexion WebSocket de `call/socket.blood`.
- Le portage de `dictee-app`.
- Le firmware du badge.
