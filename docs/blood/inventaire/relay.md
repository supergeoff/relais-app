# Inventaire des comportements observables du module `relay/`

Code lu : version 2.3. Chemins relatifs à `relay/src/main/kotlin/relay/` ; T: = `relay/src/test/kotlin/relay/`, F: = `relay/src/testFixtures/kotlin/relay/`.
Les lignes R-nnn sont établies par lecture du code ; aucun test ni build n'a été lancé. Ce qui repose sur ma connaissance des bibliothèques, et non sur le dépôt, est marqué [lib].

## 1. Protocole du badge : BLE, fragments, voix (link/Wire.kt)

R-001. Version du format : 1 ; message JSON réassemblé de 32 768 octets au plus — link/Wire.kt:11-12
R-002. Nom annoncé par le badge : `RELAIS` — link/Wire.kt:15
R-003. UUID service `6f1d0001-5b0e-4c55-9d0a-3f2b7c1e8a40` — link/Wire.kt:16
R-004. UUID voix du micro (notify, badge → téléphone) `6f1d0002-…` ; messages vers le téléphone (notify) `6f1d0003-…` (même suffixe) — link/Wire.kt:19-22
R-005. UUID messages vers le badge (write avec réponse) `6f1d0004-…` ; voix de la réponse (write sans réponse) `6f1d0005-…` — link/Wire.kt:25-28 ; T:link/SpeakerFrameTest.kt:32
R-006. Fragment = 1 octet d'en-tête + données ; bit 0x80 premier, 0x40 dernier, 0x3F numéro modulo 64 — link/Wire.kt:31-33,44-47
R-007. Place utile par fragment = max(1, mtu − 4) octets (en-tête + 3 octets ATT) ; coupe sur les octets UTF-8, possible au milieu d'un caractère — link/Wire.kt:36,41-47 ; T:link/WireTest.kt:40,50
R-008. Un message vide donne zéro fragment — link/Wire.kt:42
R-009. Message d'un seul fragment : en-tête 0xC0 — link/Wire.kt:45-46 ; ressource link-vectors.txt `short.fragment1`
R-010. Réassemblage : fragment de moins de 2 octets → abandon du message en cours, rien rendu — link/Wire.kt:60
R-011. Réassemblage : bit « premier » → remise à zéro et reprise au numéro porté (même s'il n'est pas 0) — link/Wire.kt:63-66
R-012. Réassemblage : numéro inattendu ou total > 32 768 octets → abandon du seul message en cours ; le suivant passe — link/Wire.kt:67 ; T:link/WireTest.kt:55,65,81
R-013. Réassemblage : UTF-8 invalide au dernier fragment → null, état remis à zéro — link/Wire.kt:71-77
R-014. Trame voix : exactement 169 octets, petit-boutiste : turn i32, seq u16, predictor i16, index u8, 160 octets ADPCM (20 ms à 16 kHz) — link/Wire.kt:91-105,113-121
R-015. Trame voix refusée si taille ≠ 169 ou index > 88 — link/Wire.kt:114,120 ; T:link/WireTest.kt:91
R-016. Le tour est lu en Int signé puis converti en UInt par le téléphone — link/Wire.kt:116 ; Phone.kt:466
R-017. Trame haut-parleur : même disposition, avec l'état du codec AVANT le bloc ; le codec continue d'un bloc à l'autre — link/Wire.kt:102-105 ; T:link/SpeakerFrameTest.kt:11
R-018. Arrêt du haut-parleur : en-tête seul de 9 octets, predictor 0, index 0 — link/Wire.kt:108 ; T:link/SpeakerFrameTest.kt:27
R-019. Décodage d'une prise : pertes = (seq − attendu) mod 65536 ; si même tour et écart < 0x8000, silence inséré avant le bloc, 50 trames (1 s) au plus — link/Wire.kt:127,138-149 ; T:link/VoiceDecoderTest.kt:27,34
R-020. Changement de tour ou première trame : aucun silence, quel que soit seq — link/Wire.kt:141 ; T:link/VoiceDecoderTest.kt:41
R-021. seq boucle à 65 536 ; une trame en retard (écart ≥ 0x8000) est décodée sans silence — link/Wire.kt:139-143 ; T:link/VoiceDecoderTest.kt:49,58
R-022. Sortie du décodeur : PCM 16 bits mono 16 kHz petit-boutiste, 640 octets par trame plus le silence — link/Wire.kt:144-148

## 2. ADPCM (link/Adpcm.kt)

R-023. IMA ADPCM, blocs de 320 échantillons → 160 octets, quartet bas en premier — link/Adpcm.kt:5-10,62-63
R-024. Une autre taille de bloc lève IllegalArgumentException — link/Adpcm.kt:6,14
R-025. Table de 89 pas (7 … 32767) et déplacements d'index −1,−1,−1,−1,2,4,6,8 — link/Adpcm.kt:65-72
R-026. Encodeur : signe 8, puis comparaisons `diff >= step` pour 4, 2, 1 avec pas divisé par 2 à chaque tour ; il rejoue ensuite le décodeur — link/Adpcm.kt:29-47
R-027. Décodeur : diff = step>>3 + (4→step) + (2→step>>1) + (1→step>>2), signe, prédicteur borné à [−32768, 32767], index borné à [0, 88] — link/Adpcm.kt:49-59
R-028. Un index initial hors bornes est ramené dans [0, 88] avant usage — link/Adpcm.kt:24-27 ; T:link/AdpcmTest.kt:37
R-029. Vecteurs partagés octet à octet avec le firmware Rust (sinus 440 Hz, amplitude 12000, 3 blocs) — ressource adpcm-vectors.txt ; T:link/AdpcmTest.kt:19

## 3. Messages JSON badge ↔ téléphone (link/Messages.kt)

R-030. Décodage : null si plus de 65 536 octets UTF-8 — link/Messages.kt:168,173 ; T:link/MessagesTest.kt:85
R-031. Décodage : null au-delà de 16 niveaux de `[`/`{` (comptés hors chaînes, avant l'analyse) — link/Messages.kt:169,226-241
R-032. Décodage : null si JSON invalide, racine non-objet, `type` absent, non-chaîne ou inconnu ; champs inconnus ignorés — link/Messages.kt:176-181,222 ; T:link/MessagesTest.kt:34,74
R-033. `hello` : `version` entier ≥ 0 et `session` chaîne — link/Messages.kt:182-186
R-034. `start`, `send`, `discard`, `mute` : `turn` entier non signé 32 bits (0…4294967295), jamais une chaîne — link/Messages.kt:187-190,402 ; T:link/MessagesTest.kt:29
R-035. `replay`, `new_conversation`, `ask_messages`, `forget_phone` : sans champ — link/Messages.kt:191-195
R-036. `select`, `alert_received`, `open_alert` : `id` chaîne obligatoire (vide accepté) — link/Messages.kt:192,202-203
R-037. `battery` : `percent` entier de 0 à 100 — link/Messages.kt:196
R-038. `output` : booléens `ear` et `speaker` obligatoires — link/Messages.kt:197-201
R-039. `choose` : `id`, `question` ≥ 0, `choice` ≥ 0 — link/Messages.kt:204-209
R-040. `decide` : `id`, `allow` booléen — link/Messages.kt:210-214
R-041. `dictate` : `turn`, `id`, `question` ≥ 0 — link/Messages.kt:215-220
R-042. `awake` : `on` booléen — link/Messages.kt:221
R-043. Booléens acceptés : exactement `true`/`false` non cités — link/Messages.kt:406
R-044. Encodage : JSON compact, clés dans l'ordre d'écriture, accents et `/` non échappés — link/Messages.kt:243-354 ; ressource alert-messages.txt (égalité de texte)
R-045. `hello{version}`, `link{on}`, `phone{name,can_replay}`, `current{id|null,title}` — link/Messages.kt:245-262
R-046. `conversations{items:[{id,title,when}]}`, `messages{items:[{mine,text}]}` — link/Messages.kt:263-285
R-047. `understood{turn,text}`, `answer{turn,text,cut}`, `speaking{turn,on}`, `approval{turn}` — link/Messages.kt:286-305
R-048. `failed{turn,failure}`, `call_closed{turn}`, `pairing_code{code|null}`, `settings{beep}` — link/Messages.kt:306-322
R-049. `alert{id,title,sound,ask}`, `alert_gone{id}`, `waiting{items:[{id,kind,title,text}],count}`, `alert_result{id,outcome}` — link/Messages.kt:323-352
R-050. `ask` question : `{kind:"question",index,count,text,choices:[{label,detail}],other}` — link/Messages.kt:358-372
R-051. `ask` permission : `{kind:"permission",tool,text,cut}` ; message : `{kind:"message",chat,text}` — link/Messages.kt:373-383
R-052. `turn` et `code` émis comme nombres positifs sur 32 bits non signés — link/Messages.kt:317,392 ; T:link/MessagesTest.kt:95
R-053. Valeurs de `failure` : phone_missing, no_network, link_lost, voice_unavailable, not_understood, model_failed, session_expired — link/Messages.kt:158-166
R-054. Ce module n'émet jamais `phone_missing`, `link_lost`, `hello` ni `settings` : ils appartiennent au badge ou à l'hôte — link/Messages.kt:62,91,159-161 ; Phone.kt:448
R-055. Valeurs de `outcome` : sent, allowed, refused, already_handled, choose, not_understood, no_network, session_expired, failed — link/Messages.kt:142-152
Numéro de réponse, ajouté après l'original et hors inventaire : `choose`, `decide`, `dictate` et `alert_result` peuvent porter `answer`, un entier non signé de 32 bits.
R-056. Les `toString` des alertes ne contiennent ni titre, ni texte, ni outil — link/Messages.kt:95,115-133 ; T:link/MessagesTest.kt:194

## 4. HTTP commun (account/Http.kt)

R-057. Aucune redirection suivie (HTTP ou HTTPS) ; un 3xx devient une erreur portant ce code — account/Http.kt:28-29 ; T:webui/WebUiTest.kt:204 ; T:account/SessionTest.kt:132
R-058. Aucun cookie envoyé ni gardé ; ni Origin, ni Referer, ni Sec-Fetch-* — account/Http.kt:32 ; T:account/SignInTest.kt:48
R-059. Pas de reprise automatique d'OkHttp sur connexion perdue — account/Http.kt:31
R-060. Délais : lecture 30 s, appel entier 30 s ; connexion et écriture gardent ceux du client fourni (10 s par défaut [lib]) — account/Http.kt:34-35 ; T:account/HttpTest.kt:40
R-061. POST : corps JSON compact, `Content-Type: application/json` (OkHttp ajoute `; charset=utf-8` [lib]) — account/Http.kt:38-39
R-062. Un GET sans réponse est renvoyé une fois ; POST et DELETE jamais à ce niveau — account/Http.kt:45-49 ; T:account/HttpTest.kt:30,46
R-063. Toute IOException devient ServerUnreachable ; `unsent = true` seulement si ConnectException ou UnknownHostException — account/Http.kt:51-55
R-064. Les exceptions ne portent ni cause, ni adresse, ni corps, ni jeton ; message `HTTP <code>` ou `server unreachable` — account/Http.kt:18-24
R-065. Code ≠ 200 (201 et 204 compris) → ServerError(code) ; corps 200 illisible ou non-objet → ServerError(200) — account/Http.kt:57-64
R-066. Lecture d'une chaîne : null si absente ou non citée ; un entier est accepté même cité (longOrNull sans contrôle isString) — account/Http.kt:66-69
R-067. Identifiants lus : session_id, token, expires_at, refresh_token obligatoires (sinon ServerError(200)), refresh_expires_at facultatif — account/Http.kt:72-83

## 5. Session du compte (account/Session.kt)

R-068. Session stockée en JSON : server, session_id, access_token, expires_at, refresh_token, puis pending_request_id et refresh_expires_at s'ils existent (dates en secondes) — account/Session.kt:20-41
R-069. Relecture : null si un champ obligatoire manque ou si le texte est illisible ; anciens fichiers sans refresh_expires_at acceptés — account/Session.kt:45-56 ; T:account/SessionTest.kt:175
R-070. `toString` ne montre que expiresAt et pending — account/Session.kt:31
R-071. `token(minValid)` : rend le jeton si expiresAt − maintenant ≥ minValid (secondes entières), sinon renouvelle — account/Session.kt:97-105
R-072. Appels simultanés sérialisés par verrou : un seul renouvellement — account/Session.kt:94,97 ; T:account/SessionTest.kt:104
R-073. Sans session stockée → SessionExpired — account/Session.kt:98,131
R-074. POST `/api/v1/auths/sessions/refresh`, corps `{refresh_token, request_id}`, sans en-tête Authorization — account/Session.kt:110-116
R-075. `request_id` (UUID) enregistré AVANT l'envoi, réutilisé tel quel après un échec ou un redémarrage — account/Session.kt:108-109 ; T:account/SessionTest.kt:67,91
R-076. Renouvellement sans réponse : renvoyé une fois, même request_id — account/Session.kt:118-122
R-077. Renouvellement 401 → stockage effacé et SessionExpired ; autre code → ServerError, session et pending gardés — account/Session.kt:123-127 ; T:account/SessionTest.kt:116,140
R-078. Succès : nouvelle session enregistrée, pending_request_id effacé — account/Session.kt:127
R-079. Une annulation n'interrompt pas le renouvellement : la réponse est lue et enregistrée — account/Session.kt:103 ; T:account/SessionTest.kt:148
R-080. Marges de validité demandées : 30 s (requêtes HTTP), 2 min (temps réel des alertes), 5 min (appel vocal) — account/Session.kt:163 ; webui/WebUi.kt:106 ; webui/Live.kt:184 ; Host.kt:80
R-081. GET `/api/v1/auths/` (Bearer) → `name` ; 401 → SessionExpired sans effacer le stockage ; nom absent → ServerError(200) — account/Session.kt:133-137
R-082. GET `/api/version`, sans Authorization → `version` — account/Session.kt:139-144
R-083. Déconnexion : POST `/api/v1/auths/signout` avec le jeton de renouvellement en Bearer, sans renouveler ; vrai seulement si 200 — account/session.blood (la 2.5 envoyait DELETE : account/Session.kt:147-153)
R-084. Déconnexion : faux sur autre code ou sans réseau ; le stockage est effacé dans tous les cas — account/Session.kt:154-160 ; T:account/SessionTest.kt:226
R-085. `revoke` : révoque une session hors stockage, sans la renouveler — account/session.blood (2.5 : account/Session.kt:71-83)

## 6. Connexion au compte, PKCE (account/SignIn.kt)

R-086. Adresse acceptée : HTTPS, ou HTTP vers `127.0.0.1` seulement (`localhost` refusé) ; ni identifiants, ni `?`, ni `#` ; sinon BAD_ADDRESS — account/SignIn.kt:87-95 ; T:account/SignInTest.kt:186
R-087. Adresse normalisée par `std.url`, barres obliques finales retirées, préfixe de chemin gardé — account/SignIn.kt:94
R-088. Écoute locale : 127.0.0.1, port éphémère, file de 8 ; redirect `http://127.0.0.1:{port}/callback` — account/SignIn.kt:58-60
R-089. verifier et state : 32 octets aléatoires sûrs, base64url sans bourrage (43 caractères) ; challenge = base64url(SHA-256(verifier)) — account/SignIn.kt:61,83-85
R-090. POST `/api/v1/auths/sessions/requests` `{name, redirect_uri, state, code_challenge}` ; lit `session_id`, qui doit être un UUID, sinon ServerError(200) — account/SignIn.kt:62-75 ; T:account/SignInTest.kt:195
R-091. Page d'approbation à ouvrir : `{server}/auth/sessions/{session_id}` — account/SignIn.kt:110
R-092. Tout échec de `begin` ferme l'écoute — account/SignIn.kt:77-80
R-093. Attente de 600 s au plus (horloge fournie), vérifiée toutes les 200 ms ; à 600 s exactement → TIMED_OUT — account/SignIn.kt:30,111,120-124 ; T:account/SignInTest.kt:134,170
R-094. Un client à la fois ; 2 s au total pour envoyer sa requête, sinon la connexion est fermée et l'attente continue — account/SignIn.kt:32-43,139-144 ; T:account/SignInTest.kt:142
R-095. Requête lue : ligne de 8192 caractères au plus, 100 lignes d'en-tête au plus — account/SignIn.kt:31,168-182
R-096. Acceptée : `GET /callback?…` en 3 parties, `state` égal en temps constant ; sinon 400 « Requête refusée. » et l'attente continue — account/SignIn.kt:145-148,183-186
R-097. Pas de `code` → page d'échec et REFUSED — account/SignIn.kt:151 ; T:account/SignInTest.kt:114
R-098. POST `/api/v1/auths/sessions/exchange` `{session_id, code, code_verifier, redirect_uri}` ; 401 ou 403 → REFUSED ; autre code ≠ 200 → ServerError — account/SignIn.kt:189-203
R-099. `save` s'exécute avant la page de succès ; s'il échoue, la session neuve est révoquée et NOT_SAVED est levée — account/SignIn.kt:152-158
R-100. Page de succès : « Connexion réussie. Cet onglet peut être fermé. La suite se passe {back}. » — account/SignIn.kt:159
R-101. Page d'échec, servie en HTTP 200 : « La connexion a échoué. La suite se passe {back}. » — account/SignIn.kt:149,162
R-102. Réponse : HTML UTF-8, titre « Relais du badge », Content-Length, `Cache-Control: no-store`, `Connection: close` ; un navigateur parti n'annule pas la connexion — account/SignIn.kt:206-218
R-103. L'écoute est fermée à la fin de `await`, réussie ou non — account/SignIn.kt:118,136

## 7. API Open WebUI (webui/WebUi.kt)

R-104. Chaque requête porte `Authorization: Bearer` ; réponse ≠ 200 → ServerError(code) ; JSON illisible → ServerError(200) — webui/WebUi.kt:105-117
R-105. Un 401 de l'API n'entraîne ni renouvellement ni SessionExpired : c'est aussi la réponse d'un chat inexistant — webui/WebUi.kt:87-89,111
R-106. Identifiants de chemin encodés en pourcentages (espace → `%20`) — webui/WebUi.kt:177
R-107. GET `/api/config` ; GET `/api/v1/users/user/settings` (clé `ui`) ; GET `/api/models` (clé `data`, par `id`) ; GET `/api/v1/auths/` — webui/WebUi.kt:179-185,488
R-108. Échec « passager » : pas de réponse, ou code ≥ 500 — webui/WebUi.kt:175
R-109. Écriture idempotente (`delivered`) : après échec passager, relecture ; si absente, même corps renvoyé une fois ; relecture impossible → rien de renvoyé — webui/WebUi.kt:123-146 ; T:webui/WebUiTest.kt:479
R-110. Écriture unique (`once`) : renvoyée une fois seulement si elle n'est jamais partie — webui/WebUi.kt:152-163 ; T:webui/WebUiTest.kt:442
R-111. `once` sans réponse ou ≥ 500 : relectures après 1 s, 2 s, 2 s (5 s au total), puis l'erreur d'origine ; jamais renvoyée — webui/WebUi.kt:81,164-172 ; T:webui/WebUiTest.kt:452
R-112. Modèle par défaut : premier de `ui.models`, sinon de `config.default_models` (séparés par des virgules), sinon premier utilisable de la liste — webui/WebUi.kt:194-216
R-113. Un défaut est écarté s'il est `agent:…` (« agent »), « absent de la liste » ou « caché » (info.meta.hidden) ; la raison est rendue — webui/WebUi.kt:198-207
R-114. GET `/api/v1/chats/?page=1&limit={n}&include_pinned=true&include_folders=true` (n = 10) → id, title, updated_at, last_read_at (0 si absent) — webui/WebUi.kt:219-223
R-115. GET `/api/v1/chats/{id}` — webui/WebUi.kt:226
R-116. GET `/api/v1/activity/waiting?limit=50` → `items[].id` — webui/WebUi.kt:229-230
R-117. POST `/api/v1/chats/{chat}/messages/{msg}/resolve` `{call_id, action}` avec action approve, reject ou answer — webui/WebUi.kt:236-249
R-118. Réponses aux questions : `answers{id: {type:"option",option_index,label,description} | {type:"other",text}}` — webui/WebUi.kt:242-270
R-119. `resolve` : 200 → vrai, 409 → faux (déjà traité), autre code → erreur ; envoyé une seule fois — webui/WebUi.kt:248-254 ; T:webui/WebUiTest.kt:680,688
R-120. Message écrit : id, parentId, childrenIds, role, content, done:true, timestamp (secondes), meta.voice ; pour l'assistant, model et modelName (modèle vocal) et modelIdx:0 — webui/WebUi.kt:272-295
R-121. Création : POST `/api/v1/chats/new`, `chat{title:"New Chat", models, machine_id, working_directory:"", system?, params:{}, history, messages, files:[], tags:[], timestamp ms}`, folder_id, variables et task_id nuls — webui/WebUi.kt:298-329 ; T:webui/WebUiTest.kt:259
R-122. Création sans réponse : recherche de l'id du message dans les 10 chats récents — webui/WebUi.kt:325 ; T:webui/WebUiTest.kt:494
R-123. Machine d'un nouveau chat : meta.machineId ou terminalId du modèle, si enable_tool_servers, si le modèle n'a pas terminal:false et si elle figure dans GET `/api/v1/machines/` — webui/WebUi.kt:331-341
R-124. Listes facultatives (machines, tools, skills) : un ServerError donne une liste vide, une perte réseau remonte — webui/WebUi.kt:367-371
R-125. Cible d'un appel : modèle et machine du chat, sinon défaut ; `agent:` seulement avec une machine ; null si plusieurs modèles — webui/WebUi.kt:353-364
R-126. Ajout d'un message : relit le chat, puis POST `/api/v1/chats/{id}` `{chat:{history:{currentId, messages}}}` — webui/WebUi.kt:377-385
R-127. Une réponse vocale se place après les réponses déjà là et avant la question suivante, dont parentId est réécrit ; currentId ne change que si l'on ajoute au bout — webui/WebUi.kt:387-416 ; T:webui/WebUiTest.kt:246
R-128. Voix : POST `/api/v1/chats/{chat}/messages/{msg}` `{voice}`, fusion avec l'existant, `speech` fusionné par item_id ; rien si le message n'existe plus — webui/WebUi.kt:419-445 ; T:webui/WebUiTest.kt:280,516
R-129. Demande au modèle : Unsupported si plusieurs modèles, Busy si une réponse attendue est sur la branche ; question ou modèle introuvable → ServerError(404) — webui/WebUi.kt:448-459
R-130. POST `/api/chat/completions` ; `queued:true` → Busy ; `error` non nul → ServerError(200) ; sinon Asked — webui/WebUi.kt:468-473
R-131. Corps : stream (modèle, puis chat, puis compte, sinon vrai), model, messages seulement s'il y a un prompt système (chat.params.system sinon ui.system) — webui/WebUi.kt:522-544
R-132. Corps : params = compte puis chat, `model_controls` toujours présent, `stop` en liste — webui/WebUi.kt:545-548
R-133. `stop` : liste, ou texte coupé aux virgules ; échappements tels que `\n` interprétés — webui/WebUi.kt:587-599
R-134. Corps : filter_ids si enable_functions, tool_ids toujours, skill_ids si non vide, machine_id ou null — webui/WebUi.kt:504-518,550-553
R-135. tool_ids : meta.toolIds présents dans GET `/api/v1/tools/`, sinon ui.tools ; `server:` exige enable_tool_servers, les autres enable_tools — webui/WebUi.kt:504-509
R-136. skill_ids : meta.skillIds actifs dans GET `/api/v1/skills/` — webui/WebUi.kt:510-516
R-137. features : voice toujours vrai ; image et vidéo faux, vrai ou `{model}` ; web_search jamais si une confirmation est exigée ; code_interpreter seulement avec jupyter et sans machine — webui/WebUi.kt:494-502,519-529,554-561
R-138. Droits : enable_{x} et (rôle admin ou permissions.features.{x}) ; capacité du modèle vraie par défaut — webui/WebUi.kt:494-498
R-139. `memory:true` si ui.memory, sinon si enable_memories ; clé absente autrement — webui/WebUi.kt:560
R-140. variables : {{USER_NAME}}, {{USER_EMAIL}}, {{USER_LOCATION}}="Unknown", {{CURRENT_DATETIME}} « yyyy-MM-dd HH:mm:ss », DATE, TIME, WEEKDAY anglais, TIMEZONE, USER_LANGUAGE — webui/WebUi.kt:618-633
R-141. Corps : session_id (un seul par instance, non vide : réponse en arrière-plan), chat_id, id, message_ids, parent_id, user_message + models — webui/WebUi.kt:99-100,563-574
R-142. background_tasks : title_generation et tags_generation seulement pour la première question ; follow_up_generation toujours ; vrai par défaut — webui/WebUi.kt:575-581
R-143. files : ceux du chat visibles dans le fil (deux ids absents se valent) + documents de la question ; images exclues sauf SVG ; sans doublon — webui/WebUi.kt:602-616 ; T:webui/WebUiTest.kt:642
R-144. Suivi d'une réponse : relecture du chat toutes les 700 ms pendant 30 s, puis toutes les 2 s ; n'émet que les changements — webui/WebUi.kt:77-79,639-668 ; T:webui/WebUiTest.kt:297
R-145. Suivi : Working sans run deux lectures de suite → Failed (ou Cancelled si arrêtée par nous) — webui/WebUi.kt:650-657 ; T:webui/WebUiTest.kt:345
R-146. Suivi : pannes passagères tolérées moins de 30 s de suite ; un code 4xx échoue aussitôt — webui/WebUi.kt:662-666 ; T:webui/WebUiTest.kt:311,577
R-147. Suivi : une approbation est émise et le suivi continue ; pas de durée maximale — webui/WebUi.kt:661 ; T:webui/WebUiTest.kt:329
R-148. Arrêt : POST `/api/v1/chats/{id}/runs/cancel` corps `{}`, puis relecture toutes les 500 ms ; vrai si plus aucun run et cibles `done` ; faux après 15 s — webui/WebUi.kt:672-700 ; T:webui/WebUiTest.kt:364,561
R-149. Un arrêt refusé ne marque pas la réponse comme arrêtée — webui/WebUi.kt:689-691
R-150. Titre : POST `/api/v1/system_model/title/completions` si ui.title.auto (vrai par défaut) ; sinon ou en échec, 100 premiers caractères de la question — webui/WebUi.kt:706-733
R-151. Titre écrit seulement si le chat s'appelle encore « New Chat » — webui/WebUi.kt:731 ; T:webui/WebUiTest.kt:389
R-152. Étiquettes : POST `/api/v1/system_model/tags/completions`, puis POST `/api/v1/chats/{id}/tags` `{name}` pour chacune, si ui.autoTags (vrai par défaut) — webui/WebUi.kt:734-738
R-153. JSON du modèle système : de la première `{` à la dernière `}`, après remplacement de ' ‘ ’ et ` par " ; illisible → vide — webui/WebUi.kt:746-755
R-154. Aucune erreur de titrage n'est levée — webui/WebUi.kt:739-742

## 8. Lecture des chats (webui/History.kt, webui/Requests.kt)

R-155. Branche : de currentId vers la racine par parentId, arrêt sur un cycle ou un trou — webui/History.kt:40-51
R-156. États : absent → Working ; `error` vrai au sens JavaScript → Failed — webui/History.kt:29-33,57-59
R-157. Appel sans résultat en pending, queued ou requires_approval, ou nommé ask_user → Approval — webui/History.kt:53,62-68
R-158. `done` + appel `incomplete` → Cancelled ; appel en cours ou non `done` → Working ; sinon Completed — webui/History.kt:71-74
R-159. Appels rejected, cancelled, failed : ignorés — webui/History.kt:54,65
R-160. Texte visible : messages de `output` joints par saut de ligne, sinon `content` sans blocs `<details>` (casse ignorée), rogné — webui/History.kt:78-88
R-161. Contexte vocal : 100 derniers messages, 32 000 octets par message, 64 000 au total, les plus récents d'abord servis — webui/History.kt:90-104 ; T:webui/HistoryTest.kt:144
R-162. Libellés envoyés à la voix, en anglais : `[Chat model; message_id=…; state=…]` ou `[Historical voice transcript, not current task status; …]` ; contenu seulement si completed — webui/History.kt:106-122
R-163. Cancelled est présenté comme `completed` à la voix — webui/History.kt:117-118
R-164. Plusieurs modèles : plus d'une entrée non vide dans chat.models, même répétée — webui/History.kt:125-126 ; T:webui/HistoryTest.kt:77
R-165. Réponses attendues : sans run, seulement les approbations ; avec runs, celles dont meta.run_id est en cours, sinon celles à done:false explicite sans run_id — webui/History.kt:132-144
R-166. Demande en attente : branche courante de la plus récente à la plus ancienne, puis les autres messages en ordre inverse — webui/Requests.kt:48-61
R-167. Ignorés : message fini, non assistant, ou d'un autre auteur que le propriétaire — webui/Requests.kt:54-57
R-168. Appel retenu : status pending ou requires_approval, non `approved`, sans résultat ; id = call_id, sinon id — webui/Requests.kt:42,63-75
R-169. Arguments montrés dans l'ordre, valeurs imbriquées en JSON compact ; illisibles → une ligne « arguments » brute ; nom absent → « ? » — webui/Requests.kt:77-92
R-170. `ask_user` illisible ou sans question → ignoré, la recherche continue — webui/Requests.kt:87,95-111
R-171. `allow_other` : celui de la question prime sur celui de la demande, vrai par défaut — webui/Requests.kt:96,107

## 9. Temps réel des alertes : Socket.IO sur WebSocket (webui/Live.kt)

R-172. Connexion : `{server}/ws/socket.io/?EIO=4&transport=websocket`, WebSocket direct, sans polling ni montée de protocole ; pas d'Authorization — webui/Live.kt:131 ; T:webui/LiveTest.kt:194
R-173. À réception de `0{json}` (Engine.IO open) : envoi de `40{"token":"…"}` — webui/Live.kt:153-156
R-174. Silence toléré = pingInterval + pingTimeout du serveur ; 45 s avant l'ouverture ; `0` illisible → coupure — webui/Live.kt:53,146,154,228-231
R-175. Ping `2` → réponse `3` — webui/Live.kt:149-150
R-176. Au premier `40…` du serveur : `42{n}["user-join",{"auth":{"token":"…"}}]`, n à partir de 0 — webui/Live.kt:157-160,187-197
R-177. Accusé `43{n}[{…}]` : objet → joint ; tableau vide ou premier élément non-objet → coupure ; illisible → ignoré — webui/Live.kt:162-173,236
R-178. `Joined` émis une seule fois par connexion — webui/Live.kt:164-167
R-179. Nouveau user-join au premier ping reçu 60 s ou plus après le précédent ; le jeton est renouvelé s'il lui reste moins de 2 min — webui/Live.kt:55,151,184
R-180. `heartbeat` n'est jamais envoyé — webui/Live.kt:69-70 ; T:webui/LiveTest.kt:207
R-181. `41…` ou `44…` → coupure — webui/Live.kt:161 ; T:webui/LiveTest.kt:444
R-182. `42[n]["events",{…}]` seul est lu ; `internal:true` ou `shared:true` ignorés — webui/Live.kt:226,242-247
R-183. chat:active : pending_approval → BLOCKED, sinon active:false → FINISHED — webui/Live.kt:254-258
R-184. chat:completion : done:true → FINISHED, sinon présence de `output` → OUTPUT — webui/Live.kt:259-263
R-185. chat:list : last_read_at présent → READ, sinon FINISHED ; chat_id pris dans data.data ; chat:message:error → FAILED — webui/Live.kt:250-252,265-266
R-186. Trame illisible ou type inconnu : ignorés sans coupure — webui/Live.kt:174,267 ; T:webui/LiveTest.kt:368
R-187. Reprises : 1, 2, 5, 15, 30, 60 s, puis 60 s ; remise à zéro seulement après le deuxième join accepté — webui/Live.kt:50,104,109,170 ; T:webui/LiveTest.kt:381,409
R-188. `Lost` émis avant chaque attente ; SessionExpired termine le flux sans `Lost` — webui/Live.kt:105-115 ; T:webui/LiveTest.kt:482
R-189. `heard` est prévenu sur le fil du socket avant l'événement, peut répéter une perte, et se tait après abandon du socket — webui/Live.kt:96-98,199-219
R-190. `check()` : ferme une liaison muette au-delà du seuil, ou avance une reprise due (horloge `ticks`, qui court pendant la veille) — webui/Live.kt:84-91 ; T:webui/LiveTest.kt:246,269
R-191. Un collecteur lent ne retarde pas les pongs ; son erreur remonte à l'appelant — webui/Live.kt:120-122 ; T:webui/LiveTest.kt:503,519
R-192. Annuler la collecte coupe le socket — webui/Live.kt:177-181

## 10. Appel vocal : liaison (call/Bridge.kt)

R-193. WebSocket `{server}/api/v1/audio/realtime`, trames texte JSON ; pas de WebRTC ni de Socket.IO — call/Bridge.kt:135
R-194. Premier message : `{type:"auth", token, model_id, chat_id?, machine_id?}` ; jamais de jeton dans l'URL ni les en-têtes — call/Bridge.kt:155-164 ; T:call/BridgeTest.kt:36
R-195. Prêt à `bridge.ready{model, voice, sample_rate}` ; sample_rate ≠ 24000 → perte PROTOCOL — call/Bridge.kt:173-177
R-196. Avant `ready`, les autres types sont ignorés, sauf bridge.error — call/Bridge.kt:173-179
R-197. Commandes, champs exacts : `input_audio_buffer.append{audio}` (base64 standard, PCM16 mono 24 kHz), `bridge.ping`, `response.cancel{response_id}` — call/Bridge.kt:46-65
R-198. `conversation.item.truncate{item_id, content_index, audio_end_ms}`, `bridge.context{messages:[{role,content}]}` — call/Bridge.kt:66-78
R-199. `bridge.respond{item_id}` ou `{call_id}`, `bridge.result{call_id,status,answer}`, `bridge.status{status}` — call/Bridge.kt:79-86
R-200. `bridge.animation.result{call_id,status}`, `bridge.animation.respond{response_id}` — call/Bridge.kt:87-91
R-201. Refus à l'ouverture, par texte : « Authentication… » → SessionExpired ; « disabled » DISABLED ; « permission » NOT_ALLOWED ; « model access »/« chat model » MODEL ; « Configure »/« provider » SETUP ; sinon OTHER — call/Bridge.kt:204-212
R-202. « Voice provider connection closed » → PROVIDER_LOST, testé avant les autres — call/Bridge.kt:206
R-203. Refus en cours d'appel : « Voice provider rejected a request » REQUEST_REFUSED ; débuts « Call authorization », « Call permission », « Call session expired » → EXPIRED — call/Bridge.kt:216-222
R-204. bridge.error est fatal sauf `fatal:false` explicite — call/Bridge.kt:225-226
R-205. Fermeture par le serveur : réponse 1000, échec avec le code, perte NETWORK — call/Bridge.kt:182-185
R-206. Refus HTTP avant 101 → perte REFUSED avec le code ; ProtocolException → PROTOCOL ; autre IOException → NETWORK — call/Bridge.kt:187-195
R-207. Message non JSON après ouverture → perte PROTOCOL — call/Bridge.kt:167-168 ; T:call/BridgeTest.kt:82
R-208. Fermeture par nous : code 1000, sinon coupure — call/Bridge.kt:149-152

## 11. Appel vocal : prises et réponses (call/Call.kt)

R-209. L'appel s'ouvre à la première prise et reste ouvert pour les suivantes — call/Call.kt:204-216
R-210. Ouverture : 3 essais, à 0, 2 et 6 s, 25 s au total reprises comprises — call/Call.kt:83-85,397-421 ; T:call/CallTest.kt:392,691,703
R-211. Pas de nouvel essai pour SessionExpired, SeveralModels, DISABLED, NOT_ALLOWED, MODEL, SETUP — call/Call.kt:87,415-416
R-212. L'autorisation (jeton, modèle, machine) est relue à chaque essai — call/Call.kt:406
R-213. Au prêt : contexte envoyé d'abord, puis voix retenue — call/Call.kt:448-451 ; T:call/CallTest.kt:646
R-214. Micro 16 kHz converti en 24 kHz, envoyé par blocs de 1920 octets (40 ms) ; le reste part à la fin de la prise — call/Call.kt:88,218-230,242
R-215. Bloc de taille impaire ignoré — call/Call.kt:219 ; T:call/CallTest.kt:601
R-216. Voix retenue avant l'ouverture : 30 s (1 440 000 octets) au plus ; au-delà la prise est partielle → Unavailable — call/Call.kt:89,464-468,556 ; T:call/CallTest.kt:110
R-217. Une prise attend que la précédente ait son résultat avant d'envoyer sa voix — call/Call.kt:455-480 ; T:call/CallTest.kt:420
R-218. À la fin : 2 s de silence d'un coup (10 blocs de 200 ms, 9600 octets), puis 1 bloc par 200 ms tant qu'un segment reste ouvert, 3 s au plus — call/Call.kt:73-77,540-549 ; T:call/CallTest.kt:146,162
R-219. Résultat au plus tôt 800 ms après la fin et 700 ms après le dernier début de segment — call/Call.kt:74,78,521
R-220. Aucun segment après 1,5 s → NotUnderstood — call/Call.kt:79,519
R-221. Transcription inachevée après 15 s → appel fermé, perte TIMEOUT — call/Call.kt:80,520,526
R-222. Texte = segments non vides joints par une espace dans l'ordre du micro ; lastItemId = dernier non vide — call/Call.kt:551-558 ; T:call/CallTest.kt:122
R-223. Tous vides → NotUnderstood ; un échec parmi des segments parlés → Unavailable — call/Call.kt:555-556 ; T:call/CallTest.kt:224
R-224. Segment hors prise (« tardif ») : reçoit du silence, bloque la voix suivante, ferme l'appel s'il reste ouvert 3 s — call/Call.kt:458,527-531,624-625
R-225. Horloge interne : un pas toutes les 100 ms — call/Call.kt:72,442-447
R-226. bridge.ping toutes les 10 s ; sans pong depuis plus de 45 s → perte NETWORK — call/Call.kt:81-82,506-510
R-227. Une seule réponse à la fois ; la suivante attend la fin du son, des prises et des transcriptions en cours — call/Call.kt:567-579 ; T:call/CallTest.kt:280,481,513
R-228. Répondre : faux si l'item n'a pas été entendu par cet appel ; deux demandes pour un item n'en envoient qu'une ; la plus récente remplace les anciennes — call/Call.kt:261-279
R-229. Contexte renvoyé juste avant une réponse s'il a changé ; mêmes bornes 100 / 32 000 / 64 000 — call/Call.kt:582-592
R-230. Résultat délégué : réponse coupée à 100 000 octets, envoyé une fois par call_id ; il retire les annonces en attente — call/Call.kt:289-297
R-231. Couper (`mute`) ne prévient pas le serveur ; un second mute de la même réponse garde la première position — call/Call.kt:306-311
R-232. Interrompre : response.cancel de la réponse en cours, ou dès sa création ; son ensuite ignoré — call/Call.kt:317-347,668-671,679
R-233. Interrompre moins de 1 s après un mute : truncate par item avec audio_end_ms = échantillons × 1000 / 24000, borné au son reçu — call/Call.kt:91,326-338
R-234. Une annonce d'état n'est jamais tronquée ; un statut déjà en file n'est pas répété — call/Call.kt:331,350-354
R-235. Interrompre retire de la file statuts, suites de geste et résultats à dire, mais pas la réponse à une prise — call/Call.kt:320-322
R-236. Geste `play_animation` : toujours « unavailable » ; geste seul → bridge.animation.respond — call/Call.kt:715-718,732-736
R-237. Appel de fonction : seul `request` des arguments est lu — call/Call.kt:737-740
R-238. Abandon (`discard`) : ferme l'appel, sauf si une prise antérieure attend son résultat (alors seule la prise est oubliée) — call/Call.kt:361-378 ; T:call/CallTest.kt:746,781
R-239. Événement incomplet (champ obligatoire absent) → perte PROTOCOL ; type inconnu ignoré — call/Call.kt:594-603,612-723
R-240. À la perte : toutes les prises → Unavailable, transcriptions partielles émises avant `Closed` — call/Call.kt:482-500 ; T:call/InterruptTest.kt:196

## 12. Rééchantillonnage (call/Pcm.kt)

R-241. 16 → 24 kHz : interpolation linéaire en entiers, division tronquée vers zéro, état gardé entre blocs — call/Pcm.kt:12-36 ; T:call/PcmTest.kt:36
R-242. 24 → 16 kHz : sinc fenêtré Blackman, 144 coefficients à 48 kHz, coupure 7100 Hz, gain 2, arrondi puis bornage 16 bits — call/Pcm.kt:39-84
R-243. 24 → 16 kHz : 3 échantillons donnent 2, résultat indépendant du découpage — call/Pcm.kt:63-74 ; T:call/DownsamplerTest.kt:27,48
R-244. `end()` vide le filtre avec 72 échantillons nuls puis repart à neuf — call/Pcm.kt:87-93
R-245. Longueur impaire → IllegalArgumentException — call/Pcm.kt:18,64

## 13. Conversation et délégation (call/Delegation.kt)

R-246. La question est écrite dans le chat AVANT de demander la réponse vocale — call/Delegation.kt:388-426 ; T:call/DelegationTest.kt:288
R-247. Si l'appel qui a entendu la prise n'est plus là : rien d'écrit, VoiceUnavailable — call/Delegation.kt:390 ; T:call/DelegationTest.kt:677
R-248. Chat à plusieurs modèles : rien d'écrit, ModelFailed — call/Delegation.kt:409 ; T:call/DelegationTest.kt:693
R-249. Première question : création du chat, événement Current « New Chat », titrage en arrière-plan — call/Delegation.kt:397-407 ; T:call/DelegationTest.kt:228
R-250. meta.voice de la question : call_id, input_item_id, model — call/Delegation.kt:391-395
R-251. meta.voice d'une réponse : en plus function_call_id et speech[{item_id, transcript, response_id, model, interrupted}] — call/Delegation.kt:587-603
R-252. Réponse vocale directe : écrite après la question, puis événement Answer — call/Delegation.kt:570-585
R-253. Écriture impossible → SessionExpired, NoNetwork ou ModelFailed selon l'erreur — call/Delegation.kt:89-93,580
R-254. Réponse vide : Replaced si interrompue, sinon VoiceUnavailable — call/Delegation.kt:572-575
R-255. Délégation : le texte de la prise est soumis, pas celui de la voix — call/Delegation.kt:685-698 ; T:call/DelegationTest.kt:238
R-256. Appel de fonction sans prise connue → failed « This request matches no spoken input. » ; seconde délégation → cancelled « This input has already been delegated. » — call/Delegation.kt:666-673
R-257. La demande attend la fin des écritures précédentes — call/Delegation.kt:693-696 ; T:call/DelegationTest.kt:832
R-258. Chat occupé → deferred « Another answer is in progress in this chat. Nothing was submitted. » et ModelFailed — call/Delegation.kt:699-704
R-259. Plusieurs modèles → failed « This chat answers with several models. Nothing was submitted. » — call/Delegation.kt:705-710
R-260. Nouvelle délégation : l'ancienne est arrêtée d'abord, marquée `superseded:true`, résultat « Superseded by a new request. », tour Replaced — call/Delegation.kt:725-747
R-261. Ancienne déjà finie au moment de l'arrêt : sa réponse est donnée — call/Delegation.kt:738-741 ; T:call/DelegationTest.kt:716
R-262. Arrêt non confirmé : nouvelle demande en échec « The previous request could not be stopped. Nothing was submitted. », l'ancienne est de nouveau suivie — call/Delegation.kt:689-692,748-754
R-263. Échec ou arrêt du modèle : « The backend request did not complete successfully. » et ModelFailed — call/Delegation.kt:786,804-805
R-264. Le contexte est relu avant de faire dire le résultat — call/Delegation.kt:791 ; T:call/DelegationTest.kt:704
R-265. Résultat dit seulement si la prise n'est pas coupée et si l'appel est le même — call/Delegation.kt:779-781
R-266. Approbation : événement Approval, onApproval(chat) et annonce « approval » une fois ; Working au retour — call/Delegation.kt:793-800 ; T:call/DelegationTest.kt:769
R-267. Appel perdu : le travail délégué continue sans voix ; ce qui a été dit est écrit, puis l'échec est donné — call/Delegation.kt:818-848 ; T:call/DelegationTest.kt:523
R-268. Une prise sans réponse en cours est Replaced par la suivante — call/Delegation.kt:255-258 ; T:call/DelegationTest.kt:580
R-269. Une réponse coupée est réécrite `interrupted:true`, même déjà écrite — call/Delegation.kt:637-647 ; T:call/DelegationTest.kt:409,860
R-270. Coupure de l'appel → échec : SeveralModels ModelFailed ; SessionExpired ; perte réseau NoNetwork ; tout le reste VoiceUnavailable — call/Delegation.kt:99-105 ; T:call/DelegationTest.kt:790
R-271. 20 tours gardés ; seuls les plus anciens déjà finis sont retirés — call/Delegation.kt:84,262
R-272. Fermeture : voix annulée, écritures attendues 5 s au plus, tours restants Replaced ; appels suivants sans effet ou VoiceUnavailable — call/Delegation.kt:87,239,250,282-304 ; T:call/DelegationTest.kt:603,629
R-273. Changer de conversation : voix annulée, appel fermé, travaux délégués poursuivis — call/Delegation.kt:238-247

## 14. Haut-parleur (call/LineSpeaker.kt)

R-274. Sortie PCM 16 bits mono 24 kHz, tampon de 100 ms (4800 octets) — call/LineSpeaker.kt:5-7
R-275. `play` met en file (octet impair final retiré) et ne bloque jamais — call/LineSpeaker.kt:98-101
R-276. `playedSamples` suit la position de la ligne et ne recule jamais — call/LineSpeaker.kt:111-115 ; T:call/LineSpeakerTest.kt:183
R-277. `stop` vide la file, abandonne la ligne et n'émet pas `idle` — call/LineSpeaker.kt:103-109
R-278. `idle` émis une fois quand le dernier échantillon est joué — call/LineSpeaker.kt:165,201-212
R-279. Ligne immobile 2 s ou en erreur : perdue, son contenu compte comme entendu, la suite s'écoule sans sortie — call/LineSpeaker.kt:8,141-142,169-187 ; T:call/LineSpeakerTest.kt:90,132
R-280. Ligne gardée 1 s après la fin, puis fermée ; rouverte à la voix suivante — call/LineSpeaker.kt:9,214 ; T:call/LineSpeakerTest.kt:193
R-281. Sans sortie : le son est consommé à son rythme réel — call/LineSpeaker.kt:26-52 ; T:call/LineSpeakerTest.kt:207
R-282. Présence d'une sortie : résultat gardé 2 s — call/LineSpeaker.kt:10,69-78
R-283. Ouverture et fermeture hors verrou, sur un fil démon « speaker » ; attente de 5 ms entre deux pas s'il y a du travail — call/LineSpeaker.kt:128-153,218-232
R-284. `close` attend le fil 1 s au plus — call/LineSpeaker.kt:234-241

## 15. Téléphone vu du badge (Phone.kt)

R-285. À la connexion, dans l'ordre : link(true), phone, current, conversations, messages, speaking corrigé au besoin, pairing_code, puis listes relues — Phone.kt:383-407 ; T:PhoneTest.kt:290
R-286. Rien n'est envoyé sans liaison ; les messages perdus ne sont pas rejoués — Phone.kt:474-476
R-287. Même session en moins de 10 s : reprise ; autre session, ou même session après 10 s : badge redémarré, tours remis à zéro — Phone.kt:49,387-388,903-909 ; T:PhoneTest.kt:530,572,588
R-288. Liaison perdue 10 s : micro abandonné, appel fermé — Phone.kt:914-920
R-289. Tout ce qui vient d'une ancienne liaison est ignoré — Phone.kt:411,430,468 ; T:PhoneTest.kt:943
R-290. `start` répété avec le dernier numéro : ignoré — Phone.kt:523
R-291. `start` : arrête une réécoute, coupe tous les tours précédents, oublie la mémoire de réécoute, interrompt la voix, ouvre la prise — Phone.kt:522-553
R-292. `send` sans `start` : failed not_understood une fois ; `send` répété ignoré — Phone.kt:555-564 ; T:PhoneTest.kt:333,1207
R-293. Voix du micro acceptée seulement pour la prise ouverte — Phone.kt:464-472 ; T:PhoneTest.kt:963
R-294. `understood` envoyé avant l'écriture dans le chat, texte coupé à 1200 caractères — Phone.kt:645-651 ; T:PhoneTest.kt:308
R-295. `answer` : Markdown retiré, coupé à 1200 caractères, `cut` si coupé — Phone.kt:707-712 ; T:PhoneTest.kt:324
R-296. Prise Unavailable : la cause est attendue 200 ms avant de répondre ; voice_unavailable par défaut — Phone.kt:61,582,600-601
R-297. `speaking` on/off suit la voix réellement jouée, jamais en mode discret ni pour un tour coupé — Phone.kt:494-499,688-699
R-298. `approval` envoyé seulement si le badge est dans cette conversation — Phone.kt:700-706
R-299. Un tour quitté ou abandonné ne dit plus rien au badge — Phone.kt:646,676,733-737 ; T:PhoneTest.kt:546,1086
R-300. Compte rendu terminé sans issue : model_failed, seulement pour le dernier envoyé — Phone.kt:663-673 ; T:PhoneTest.kt:910
R-301. `discard` : tour muet pour toujours ; s'il est le dernier, appel fermé et call_closed, sauf prise antérieure en attente — Phone.kt:739-753 ; T:PhoneTest.kt:426,1074
R-302. call_closed n'est envoyé que si l'appel était connu ouvert, avec le numéro du dernier start — Phone.kt:749-753
R-303. `mute` : son arrêté, réponse toujours affichée — Phone.kt:755-762 ; T:PhoneTest.kt:738
R-304. Mode discret = ni oreille ni haut-parleur : la voix compte comme entendue sans être jouée — Phone.kt:104-138,446
R-305. Une voix commencée en discret reste muette même si des écouteurs arrivent — Phone.kt:107-109 ; T:PhoneTest.kt:1215
R-306. `can_replay` : mode discret, sortie présente, réponse donnée et mémoire non vide ; `phone` renvoyé à chaque changement — Phone.kt:485-492 ; T:PhoneTest.kt:630,647
R-307. Réécoute : dernière réponse seulement, ni préambule ni annonce ; 14 400 000 octets (5 min) au plus — Phone.kt:63,145-193,764-770 ; T:PhoneTest.kt:1000
R-308. `output()` coupe le son immédiatement sur le fil appelant, le badge est prévenu ensuite — Phone.kt:786-802 ; T:PhoneTest.kt:689
R-309. `select` et `new_conversation` : current et messages vides envoyés tout de suite, listes relues — Phone.kt:826-835
R-310. Changement effectif quand les questions déjà envoyées sont répondues ou déléguées, 30 s au plus ; ensuite elles sont abandonnées — Phone.kt:54,841-853 ; T:PhoneTest.kt:1148
R-311. Une prise commencée pendant ce changement est gardée puis va à la nouvelle conversation — Phone.kt:543,856-865 ; T:PhoneTest.kt:1107
R-312. Attente d'une réponse de la conversation : 5 s au plus, sinon voice_unavailable — Phone.kt:57,509-512,651-652 ; T:PhoneTest.kt:1281
R-313. Appel fermé après l'inactivité réglée par l'hôte (20 s par défaut), jamais pendant micro, voix, travail ou changement — Phone.kt:217,948-962 ; T:PhoneTest.kt:478,727
R-314. Une approbation en attente ne garde pas l'appel ouvert — Phone.kt:951 ; T:PhoneTest.kt:497
R-315. Renouvellement : dans une pause, l'appel est fermé sans prévenir le badge si l'accès finit dans moins de 180 s — Phone.kt:52,954-973 ; T:PhoneTest.kt:872
R-316. Conversation quittée après 600 s sans usage, appel fermé et liaison présente ; vérifié aussi à start, awake et connexion — Phone.kt:50,394,456,526,872-876 ; T:PhoneTest.kt:513,1483
R-317. Tour sans nouvelle pendant 180 s hors travail délégué : voice_unavailable — Phone.kt:56,931-939 ; T:PhoneTest.kt:1271
R-318. Horloge interne : un pas toutes les 500 ms ; délais comptés sur `ticks`, pas sur l'heure murale — Phone.kt:48,342-347,501 ; T:PhoneTest.kt:1294
R-319. Listes relues à la connexion, après une réponse, un changement, un réveil et au changement de jour — Phone.kt:403,457,672,721,940 ; T:PhoneTest.kt:1232
R-320. Lecture échouée : les anciennes listes restent, aucune erreur montrée ; seule la dernière lecture lancée compte — Phone.kt:1036-1056 ; T:PhoneTest.kt:855
R-321. 10 conversations triées par date décroissante ; 6 derniers messages user/assistant non vides de la branche — Phone.kt:1042,1065-1070
R-322. `forget_phone` : tout abandonné, code 100000 + (ms × 7919 mod 900000), effacé après 5 s, puis link et données renvoyés ; le compte est gardé — Phone.kt:51,894-900,921-930 ; T:PhoneTest.kt:764
R-323. Une erreur dans l'action d'un tour : failed pour ce tour, appel fermé ; une erreur hors tour est ignorée — Phone.kt:327-335,1007-1030 ; T:PhoneTest.kt:1247,1259
R-324. `hello` et `battery` sont acceptés sans effet ici — Phone.kt:448-450
R-325. Signaux à l'hôte (Cue) : OPEN, SENT, CANCELLED, ALERT, une fois chacun, jamais pour une liaison d'essai ; pas de OPEN si le send est déjà arrivé — Phone.kt:65-70,529,546-548,566,741 ; T:PhoneTest.kt:350-414
R-326. `dictate` : prise dont le texte répond à une alerte ; ni understood, ni écriture dans le chat, ni réponse vocale — Phone.kt:453,596,606-622 ; T:PhoneTest.kt:1339
R-327. Dictée en échec : alert_result no_network, session_expired ou failed ; abandonnée : rien — Phone.kt:626-630 ; T:PhoneTest.kt:1452,1469
R-328. L'appel qui a entendu une dictée est fermé dès que rien d'autre n'en a besoin — Phone.kt:633-643 ; T:PhoneTest.kt:1364,1377
R-329. Signal d'alerte retenu pendant micro, voix ou tour en cours ; perdu si plus rien n'attend ou si la liaison tombe — Phone.kt:362-368,414 ; T:PhoneTest.kt:1519-1566
R-330. Le badge est « en échange » avec un chat pendant le tour et 15 s après sa réponse — Phone.kt:59,336-338,371-377 ; T:PhoneTest.kt:1586,1685

## 16. Alertes (Alerts.kt)

R-331. Une demande bloquante ou une réponse finie par chat ; la demande prime — Alerts.kt:140-141,392,512-513
R-332. Les événements disent seulement quel chat relire ; une lecture à la fois par chat, plus une si signalé entre-temps — Alerts.kt:255-282,444-475 ; T:AlertsTest.kt:202
R-333. BLOCKED : lecture, réessayée une fois 5 s après un échec — Alerts.kt:58,263-266,487-492 ; T:AlertsTest.kt:644
R-334. À la jonction : chats en attente relus, liste réessayée une fois après 5 s — Alerts.kt:257-260,428-441 ; T:AlertsTest.kt:633
R-335. Nouveautés groupées pendant 1 s : une seule alerte, la plus importante — Alerts.kt:57,538-568 ; T:AlertsTest.kt:219
R-336. Ordre : demandes avant réponses, puis date décroissante, puis numéro décroissant — Alerts.kt:553-554 ; T:AlertsTest.kt:888
R-337. `waiting` : 10 éléments au plus, `count` total, texte coupé à 160 caractères — Alerts.kt:68,575-581 ; T:AlertsTest.kt:232
R-338. Identifiant d'alerte : 8 chiffres hexadécimaux aléatoires par exécution, tiret, numéro croissant ; un id d'une autre exécution → already_handled — Alerts.kt:74,404-405,524-525 ; T:AlertsTest.kt:710
R-339. `sound` faux et aucun signal si l'hôte dit que le téléphone est silencieux — Alerts.kt:101,215-217,563-566 ; T:AlertsTest.kt:772,1166
R-340. Au retour du badge : waiting, puis une seule alerte pour ce qu'il n'a pas reçu ; un accusé couvre tout le groupe — Alerts.kt:206-220,629-631 ; T:AlertsTest.kt:540,587
R-341. Réponse finie : chat calme pendant 10 s, chaque nouvelle fin relançant l'attente — Alerts.kt:60,284-294 ; T:AlertsTest.kt:827
R-342. Annoncée si non lue, ou si elle a pris plus de 60 s même lue — Alerts.kt:62,400,414-420 ; T:AlertsTest.kt:803,812
R-343. Date de question > 100 000 000 000 : lue en millisecondes — Alerts.kt:417-418
R-344. Jamais annoncée si l'échange est au badge, si elle a été dite par la voix sans délégation, ou déjà annoncée (50 ids gardés) — Alerts.kt:63,394-411 ; T:AlertsTest.kt:856,1035,1043
R-345. Texte d'une réponse : début coupé à 300 caractères ; vide et en erreur → « Le modèle a échoué » — Alerts.kt:64-65,402-405 ; T:AlertsTest.kt:794,868
R-346. Rattrapage à la jonction et au retour : parmi les 10 derniers chats, ceux modifiés après la dernière date vue et non lus — Alerts.kt:297-340 ; T:AlertsTest.kt:914
R-347. Premier démarrage : la date vue est posée à maintenant, rien n'est annoncé — Alerts.kt:298-301 ; T:AlertsTest.kt:904
R-348. Date vue : horloge du serveur, jamais au-delà d'une réponse non lue ou d'un rattrapage raté — Alerts.kt:371-376 ; T:AlertsTest.kt:944,1115,1219
R-349. Rattrapage raté : réessayé une fois après 5 s — Alerts.kt:360-368 ; T:AlertsTest.kt:1082
R-350. Lue ailleurs, ou chat choisi au badge : alert_gone et waiting ; une demande n'est pas retirée par une lecture — Alerts.kt:228,272-275,343-357 ; T:AlertsTest.kt:974,988
R-351. Chat supprimé (401 ou 404) : retiré seulement si la liste des attentes le confirme — Alerts.kt:498-508 ; T:AlertsTest.kt:556,577
R-352. Demande changée (contenu ou clé) : ancienne alert_gone, nouvelle alerte ; un titre changé seul est silencieux — Alerts.kt:510-536 ; T:AlertsTest.kt:290
R-353. Demande traitée : jamais annoncée de nouveau — Alerts.kt:143,511,750 ; T:AlertsTest.kt:301
R-354. Permission : outil coupé à 80, lignes « nom : valeur » exactes coupées à 1200 ; `cut` si l'un est coupé — Alerts.kt:603-609 ; T:AlertsTest.kt:430,623
R-355. Une permission coupée ne peut pas être accordée (failed) mais peut être refusée — Alerts.kt:668-669 ; T:AlertsTest.kt:417
R-356. Question : texte 1200, 12 choix au plus, libellé 80, détail 160, Markdown retiré — Alerts.kt:66-68,610-623 ; T:AlertsTest.kt:347
R-357. Questions multiples : réponses gardées, envoyées ensemble après la dernière ; chaque étape renvoie l'alerte sans son — Alerts.kt:705-716 ; T:AlertsTest.kt:315
R-358. Choix pour une autre question que la courante : la courante est renvoyée ; choix inexistant : ignoré — Alerts.kt:657-658 ; T:AlertsTest.kt:732
R-359. open_alert inconnu : alert_gone et waiting ; connu : alerte sans son, reçue — Alerts.kt:640-649
R-360. Pendant un envoi, les choix et décisions suivants sont ignorés ; une dictée reçoit already_handled — Alerts.kt:652,664,676 ; T:AlertsTest.kt:1243
R-361. Résultats d'envoi : sent, allowed ou refused ; 409 → already_handled ; sans réseau no_network ; session_expired ; sinon failed — Alerts.kt:719-740 ; T:AlertsTest.kt:357-400
R-362. Échec d'envoi : la demande reste, la dernière question est reposée, rien n'est renvoyé seul — Alerts.kt:745-749 ; T:AlertsTest.kt:370,386
R-363. Dictée : vide → not_understood ; sans choix reconnu → choose ; sur une permission → failed — Alerts.kt:674-687 ; T:AlertsTest.kt:437,455
R-364. Reconnaissance : sans accents, minuscules, ponctuation en espace ; choix exact, sinon texte libre si permis, sinon seul choix nommé en mots entiers — Alerts.kt:690-702 ; T:AlertsTest.kt:437
R-365. La reconnaissance vocale porte sur tous les choix, y compris au-delà des 12 montrés — Alerts.kt:66,692
R-366. Notification du téléphone par chat, même sans badge, texte de 300 caractères ; null quand il n'y a plus rien — Alerts.kt:103,570-573,633-636 ; T:AlertsTest.kt:474
R-367. `delays` : nombre d'attentes en cours, pour garder le processeur éveillé — Alerts.kt:169-199
R-368. `Told.toString` ne montre que le genre — Alerts.kt:82-85

## 17. Textes et dates affichés (Texts.kt)

R-369. Limites : texte 1200, titre 40, liste 10, messages 6 — Texts.kt:9-12
R-370. Titre vide ou « New Chat » → « Nouvelle conversation » — Texts.kt:13 ; Phone.kt:1032-1033 ; Alerts.kt:760-761
R-371. Markdown retiré : titres `#` à `######`, liens et images (texte gardé), `**gras**`, `__gras__` hors d'un mot, accents graves ; contenu du code intact — Texts.kt:15-29 ; T:PhoneTest.kt:1304
R-372. Blocs ``` : lignes de clôture retirées, contenu brut ; un bloc non fermé reste brut jusqu'à la fin — Texts.kt:32-45
R-373. Listes, citations, italiques et tableaux : laissés tels quels — Texts.kt:15-20
R-374. Coupe comptée en points de code, au dernier blanc, jamais dans un graphème ; sans blanc, à la limite ; blancs finaux retirés — Texts.kt:48-57 ; T:PhoneTest.kt:1312
R-375. Dates : « Aujourd'hui » (futur compris), « Hier », « Il y a N jours » (2 à 6), « La semaine dernière » (7 à 13), « Il y a N semaines » — Texts.kt:60-69 ; T:PhoneTest.kt:1318
R-376. Jours comptés entre dates locales du fuseau de l'hôte, pas par tranches de 24 h — Texts.kt:61

## 18. Assemblage (Host.kt)

R-377. Version d'Open WebUI prise en charge : 0.14.3 ; comparaison par nombres, suffixes ignorés — Host.kt:23-34
R-378. Autorisation d'un appel : jeton valable 5 min, expiration relue du stockage, cible du chat courant ; plusieurs modèles → SeveralModels — Host.kt:79-86
R-379. onCall est prévenu avant le téléphone, sur la coroutine de la conversation — Host.kt:91-94
R-380. Identifiants de messages et d'appels de la conversation : UUID aléatoires — Host.kt:90

## (a) Bugs apparents de l'original

Déduits à la lecture. La version 2.4 les corrige : voir `../SPEC.md`, « Corrections de la version 2.4 ».

B-01. `discard` pendant que la voix parle : le tour est marqué `dropped`, puis la fin de voix (Spoken(false)) est ignorée. `voice` reste posé : le badge ne reçoit jamais `speaking off`, les alertes restent muettes et la conversation n'est plus quittée, jusqu'au prochain start, mute, select ou badge redémarré — Phone.kt:676,739-747,950 ; call/Delegation.kt:339-345. Un `mute` envoyé avant l'évite.
B-02. Liaison perdue 10 s avec micro ouvert et prise précédente en transcription : `call.discard()` rend faux et l'appel reste ouvert, mais `callOpen` passe à faux. La fermeture d'inactivité ne joue plus ; l'appel vit jusqu'au renouvellement, à une perte ou au retour du badge — Phone.kt:914-919,959 ; call/Call.kt:366-373.
B-03. Prise gardée pendant un changement de conversation : le téléphone garde jusqu'à 14 400 000 octets, mais l'appel neuf n'en retient que 30 s avant d'être prêt. Au-delà, la prise finit toujours en voice_unavailable — Phone.kt:470,862-863 ; call/Call.kt:89,464-468.
B-04. Commentaire faux : MEMORY vaut 5 min à 24 kHz, mais aussi 7,5 min pour cette voix gardée à 16 kHz — Phone.kt:62-63,470.
B-05. Trame voix en retard : elle recule le numéro attendu, donc la trame normale suivante reçoit du silence pour des trames déjà entendues (5, 3, 6 → 40 ms) — link/Wire.kt:139-143.
B-06. Titres et étiquettes : toute apostrophe devient un guillemet, donc `{"title":"L'été"}` est illisible et le titre retombe sur la question. Fréquent en français — webui/WebUi.kt:749. De mémoire, la page web fait de même ; à vérifier.
B-07. L'appel et le suivi mesurent leurs délais sur l'heure murale : un saut de plus de 45 s en avant ferme l'appel en no_network, un recul fige les délais. Le téléphone, lui, utilise `ticks` — call/Call.kt:505-506 ; webui/WebUi.kt:640-667 ; Host.kt:77. L'application Android passe bien `Clock.systemDefaultZone()` (app/src/main/java/top/supergeoff/relais/App.kt:47).
B-08. Rattrapage limité à 10 chats : au-delà, les plus anciens sont manqués pour toujours, la date vue avançant au maximum — Alerts.kt:311-312,332.
B-09. L'arrêt « 15 s au plus » peut durer davantage : une requête HTTP bloquante n'est pas interrompue par withTimeoutOrNull (jusqu'à 30 s, 60 s avec la reprise du GET) — webui/WebUi.kt:110,676.
B-10. Un texte contenant U+0000, un nombre, U+0000 fait échouer `plain` (index hors bornes) ou y insère un morceau de code — Texts.kt:21-28.
B-11. `UUID.fromString` accepte des formes courtes (`1-1-1-1-1`) [lib] : le contrôle « seulement un UUID » est plus lâche qu'annoncé — account/SignIn.kt:74.
B-12. `accessEnds` est partagé sans @Volatile entre l'appel et le téléphone ; sans effet tant que l'hôte n'utilise qu'un fil à la fois — Host.kt:69,82,104.
B-13. Arrêt accepté par le serveur mais non confirmé en 15 s : l'id reste dans `stopped`. L'ancien travail est de nouveau suivi ; s'il finit normalement, il est lu comme Cancelled, donc rendu en model_failed et sa réponse est perdue pour le badge — webui/WebUi.kt:653-654,689-691 ; call/Delegation.kt:748-753.
B-14. Liaison d'essai : `Alerts.linked` est écrit mais jamais lu. Une alerte née pendant l'essai est donc envoyée au badge d'essai, alors que seules les anciennes sont retenues — Alerts.kt:151,207,556-568 ; Phone.kt:356-359,404.
B-15. Attente de 5 s dépassée (`bounded`) : l'action n'est pas annulée. La question peut encore être écrite et répondue après voice_unavailable — Phone.kt:509-512,651-652.
B-16. Question avec `allow_other:false` et sans option : aucune réponse possible depuis le badge. Au-delà de 12 options, les suivantes ne se choisissent qu'à la voix — Alerts.kt:616,658,690-699.
B-17. Les coupes par `take(n)` peuvent séparer une paire de substitution (emoji) — webui/WebUi.kt:732 ; webui/History.kt:90-104 ; call/Call.kt:289-297.

## (b) API JVM, OkHttp et coroutines de l'original

Cette section décrit l'original et n'oblige à rien.

L-01. Un seul fil logique : chaque classe (Phone, Alerts, Call, Conversation) a une file illimitée et une coroutine propriétaire ; les hôtes lancent tout sur `Dispatchers.Default.limitedParallelism(1)` (mac/src/main/kotlin/relay/mac/Run.kt:96, app/src/main/java/top/supergeoff/relais/App.kt:45). Une boucle d'événements unique convient ; l'ordre de dépôt doit être gardé.
L-02. `CoroutineStart.UNDISPATCHED` : endTake est déposé avant tout `start` suivant (Phone.kt:580,816). À reproduire par un appel synchrone.
L-03. Conversation : deux files, état et écritures ; les écritures sont strictement en série (call/Delegation.kt:208-218).
L-04. Le téléphone voit chaque événement de l'appel AVANT la conversation ; la mémoire de réécoute en dépend (call/Delegation.kt:467-474 ; Phone.kt:976-994).
L-05. SupervisorJob : l'échec d'une tâche fille n'arrête pas les autres ; CancellationException est toujours relancée.
L-06. `NonCancellable` autour du renouvellement et de la fermeture d'une liaison refusée (account/Session.kt:103 ; call/Call.kt:418).
L-07. `withTimeoutOrNull` annule, mais attend la fin d'un `withContext` bloquant (voir B-09). Dans `bounded`, le travail continue après l'abandon à 5 s (Phone.kt:509-512).
L-08. HTTP bloquant sur Dispatchers.IO : annuler la coroutine n'annule pas la requête en cours.
L-09. callTimeout 30 s couvre connexion, envoi et lecture du corps ; mis à zéro pour les WebSocket (webui/Live.kt:74 ; call/Bridge.kt:125). La poignée de main garde le délai de lecture : 30 s pour Live, celui du client d'origine pour l'appel (10 s par défaut [lib]).
L-10. WebSocket OkHttp [lib] : pas de ping automatique sauf réglage du client hôte, compression permessage-deflate proposée, file d'envoi de 16 Mio (résultat de `send` ignoré ici), fermeture forcée après 60 s, rappels sur un fil propre.
L-11. En-têtes ajoutés par OkHttp [lib] : `User-Agent: okhttp/5.3.2`, `Accept-Encoding: gzip`, `Connection: Keep-Alive`.
L-12. kotlinx.serialization garde le texte exact des nombres : `1.0` relu puis renvoyé reste `1.0` (params, user_message, voice). Un portage qui passe par des flottants change les corps envoyés.
L-13. L'ordre des clés est celui de la lecture ou de l'écriture ; la fusion `a + b` garde la place de la clé de `a`.
L-14. L'analyseur JSON accepte des valeurs non citées arbitraires, traitées en littéraux, et `toUIntOrNull` accepte `+3` [lib, à vérifier par essai] ; les booléens de l'API y sont lus sans tenir compte de la casse, ceux du badge non.
L-15. Longueurs et coupes : unités UTF-16 pour 100, 32 000, 64 000 et 100 000 (`take`, `length`), points de code et graphèmes pour les textes du badge.
L-16. BreakIterator (graphèmes), Normalizer NFD, `\p{M}`, `\p{L}`, `\p{N}` ; les `\w` et `\s` de Texts.kt sont ASCII sur la JVM mais Unicode sur Android [lib] : choisir la référence.
L-17. Arithmétique : divisions entières tronquées vers zéro, décalages arithmétiques, `roundToInt` arrondit les demis vers le haut, `floorMod` pour le code d'appairage.
L-18. Fuseau : `ZoneId.systemDefault()` pour les listes, celui de l'horloge pour les variables ; langue : `Locale.getDefault()`.
L-19. LineSpeaker : verrou, `wait`/`notifyAll` et fil démon ; idle est un flux à tampon de 64, les émissions en trop sont perdues.
L-20. ServerSocket avec accept de 200 ms et délai total de 2 s par client ; comparaison en temps constant par MessageDigest.isEqual.

## (c) Interfaces à fournir par la plateforme hôte

I-01. `SessionStore` : load, save (durable au retour), clear — account/Session.kt:61-65.
I-02. `OkHttpClient` : équivalent HTTP et WebSocket — Host.kt:53.
I-03. `Clock` (heure murale et fuseau) et `ticks` (ms monotones, qui courent pendant la veille) — Host.kt:54,59 ; webui/Live.kt:70-73.
I-04. `Speaker` : play, stop, playedSamples (jamais décroissant), available, idle — call/Delegation.kt:42-57. Ou `AudioLine` sous LineSpeaker : free, position, write, close — call/LineSpeaker.kt:13-23.
I-05. `name` : nom montré au badge — Host.kt:56.
I-06. `model` : modèle par défaut choisi — Host.kt:57.
I-07. `idleAfter` : délai d'inactivité, relu à chaque pas — Host.kt:58.
I-08. `onCue` : sons OPEN, SENT, CANCELLED, ALERT ; retour immédiat exigé — Host.kt:60 ; Phone.kt:205-206.
I-09. `seen` : date vue, à conserver entre deux exécutions ; en mémoire par défaut — Host.kt:61-63.
I-10. `audible` et `notify(chatId, Told?)` — Host.kt:64-65.
I-11. `onApproval(chatId)` et `onCall(événement)` — Host.kt:66-67.
I-12. Portée de coroutines à un fil à la fois — Host.kt:49.
I-13. Hors de `host()` : relier Live à `alerts.follow`, porter `phone.messages` vers le badge, appeler connected, lost, receive, audio, output, tenir le BLE, fragmenter avec `fragments` et `Reassembly`, répondre à hello — Phone.kt:383-472 ; Host.kt:38-39.

## (d) Ce que simulent les fausses implémentations (testFixtures)

F-01. `FakeWebUi` : Open WebUI en mémoire (chats, branche, runs, lecture, demandes en attente), derrière MockWebServer — F:webui/FakeWebUi.kt:17-54.
F-02. Routes simulées : activity/waiting, models, users/user/settings, config, auths, system_model/title, chats (liste, new, lecture, écriture, messages, resolve, runs/cancel), chat/completions — F:webui/FakeWebUi.kt:143-218.
F-03. Valeurs fixes : modèle `m`, autoTags faux, features vides, compte Ann rôle user, titre produit « Sky », ids `chat1`, `chat2`… — F:webui/FakeWebUi.kt:153-158,172.
F-04. Pannes : `failing` (préfixes de chemin → 500), `listFails`, `unlisted`, `resolveStatus`, `cancelWorks` ; chat inconnu → 401 — F:webui/FakeWebUi.kt:27-42,146,195.
F-05. Scénarios : seed, block, answered, finish, tool, resume, answer, stall, delete — F:webui/FakeWebUi.kt:47-140.
F-06. Traces : requests, asked, resolved, cancels — F:webui/FakeWebUi.kt:29-37.
F-07. Non simulés par FakeWebUi : authentification et contrôle du jeton, sessions, machines, tools, skills, tags, Socket.IO, `limit` et tri de la liste.
F-08. `FakeRealtime` : côté serveur de l'appel ; refuse les commandes mal formées, les champs en trop, une seconde réponse simultanée, un item inconnu, une troncature hors du son envoyé — F:call/FakeRealtime.kt:37-180.
F-09. Ses limites : append de 1 à 48 000 octets et pair, contexte 100 / 32 000 / 64 000, réponse 100 000, statuts working, approval, deferred — F:call/FakeRealtime.kt:116-174.
F-10. Un refus ferme l'appel, sauf pour truncate (`fatal:false`) — F:call/FakeRealtime.kt:81-102.
F-11. Il émet segments, transcriptions, réponses, son nul, délégations (`generate_chat_completion`) et gestes ; aucune reconnaissance ni synthèse — F:call/FakeRealtime.kt:183-265.
F-12. `FakeBridge` : même serveur sans réseau, en temps virtuel, avec refus et attente à l'ouverture — F:call/FakeRealtime.kt:269-297.
F-13. `FakeSocket` : même serveur derrière un vrai WebSocket ; répond bridge.ready à tout premier message, sans vérifier le jeton — F:call/FakeRealtime.kt:300-328.
F-14. `reply` : réponse HTTP simple, code 200 par défaut — F:account/Reply.kt:5.
F-15. Dans les tests seulement, à recopier pour un banc externe : serveur Socket.IO (T:webui/LiveTest.kt, `ServerSide`), réponse perdue `lost()` (T:account/HttpTest.kt), FakeClock et MemoryStore (T:account/Fakes.kt), ligne audio (T:call/LineSpeakerTest.kt).
