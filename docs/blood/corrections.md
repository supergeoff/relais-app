# Défauts trouvés après la version 2.5.1 et leurs corrections

Ces défauts ont été trouvés avec `pkg/verify`. Ils sont présents dans la version 2.5 et dans la version 2.5.1 publiée. La version 2.5.2 est la première à les contenir.

Un test dont le nom commence par `known:` fige un comportement connu et accepté, c'est-à-dire une limite. Il ne change que si cette limite est levée.

## Priorités

- **Corrigés** : les défauts 1, 2, 3, 5, 6, 7, 8, 9 (sauf son reste), 10 et 11.
- **Limites connues** : le point 4, le reste du défaut 9 et la déconnexion sans réseau (défauts 5 et 6).

## 1. Deux réponses partent en même temps pour une seule demande (règle 1c) : corrigé

**Suite la plus courte.** Une demande bloque une conversation et le téléphone la lit. Le serveur change le contenu sous le même `call_id`. Le téléphone relit et annonce une deuxième alerte. La personne autorise la première alerte, puis, pendant l'envoi, autorise la deuxième.

**Ce qui a changé.** `decide`, `choose`, `dictate`, `resolve` et `resolved` dans `phone/alerts.blood` verrouillent la demande du serveur (`key_of`). Un appui sur l'alerte de remplacement pendant l'envoi est ignoré. Une dictée reçoit « déjà traité ». Après un échec du réseau, un nouveau geste répond à l'alerte de remplacement.

**Tests.** `1c holds when the server changes a request being answered` et `one answer flies for one request of the server`. L'ancien comportement est l'erreur plantée `LocksTheAlert`.

## 2. Une demande déjà réglée est annoncée de nouveau quand son contenu a changé (règle 1e) : corrigé

**Suite la plus courte.** La personne autorise une demande. Le serveur avait changé le contenu et le téléphone avait créé une alerte de remplacement. Le serveur accepte la première réponse. La lecture suivante dure plus d'une seconde.

**Ce qui a changé.** Quand une réponse est réglée, `resolved` retire l'entrée qui porte la même clé, même sous une autre alerte, et le badge reçoit son retrait.

**Tests.** `1e holds when the server changes a request being answered` et `a request just settled is not announced under its new content`. Erreur plantée : `EndsItsOwnOnly`.

## 3. Une demande d'une conversation supprimée revient et reste (règle 1e) : corrigé

**Suite la plus courte.** Une lecture de la conversation est en cours. La conversation est supprimée. La personne répond et le serveur dit qu'il ne connaît plus la conversation. L'entrée est retirée, puis la lecture ancienne arrive.

**Ce qui a changé.** `Pending.Forget` ajoute la clé à `settled` quand la liste d'attente du serveur confirme que la conversation n'attend plus. Un 401 passager ne suffit pas : la liste doit avoir été lue. Si la liste est pleine (50 conversations), la clé n'est pas ajoutée, car la conversation peut manquer sans être réglée.

**Tests.** `1e holds when a chat is deleted during a reading` et `a deleted request is not announced again by a late reading`. Erreur plantée : `ForgetsUnsettled`.

## 4. Limite connue du côté du serveur (règle 1a)

Ce point n'est pas une correction prévue. `webui.resolve` envoie le `call_id` et l'action, mais jamais le contenu que la personne a vu. Le téléphone seul ne peut pas supprimer ce risque. Une nouvelle lecture juste avant l'envoi le réduit seulement.

Les tests `known: the server may take an answer for a content that was never shown` et `known: an answer does not say which content it is for` décrivent cette limite.

## 5. La déconnexion peut lancer un deuxième renouvellement avec un autre identifiant (règle 2a) : corrigé

**Suite la plus courte.** Le jeton d'accès a moins de trente secondes à vivre. La tâche du compte lit la session pour la renouveler. La personne se déconnecte avant que l'identifiant de la demande soit enregistré. La révocation renouvelait alors le même jeton avec un autre identifiant.

**Effet, et priorité surestimée.** Nous avions supposé que la session pouvait rester ouverte. La source d'Open WebUI 0.14.3 dit le contraire : un jeton déjà utilisé, présenté avec un autre identifiant, reçoit 401 et le serveur ferme toute la session. La priorité de ce défaut était donc surestimée. Ce comportement a été lu, pas exécuté.

**Ce qui a changé.** `Session.sign_out`, donc `account.revoke`, ne renouvelle plus rien et n'envoie plus `DELETE`. Il envoie `POST /api/v1/auths/signout` avec le jeton de renouvellement enregistré comme bearer. Seul le statut 200 compte comme une réussite.

**Tests.** `2a to 2e hold in the whole world, and an answered sign-out leaves no session open`, `2a a sign-out before the request id is saved renews nothing, and the session is closed`. L'ancien comportement est l'erreur plantée `RenewsToRevoke`.

## 6. La déconnexion peut envoyer deux fois le même renouvellement (règle 2a) : corrigé

**Suite la plus courte.** La tâche du compte a enregistré l'identifiant et sa demande attend la réponse. La personne se déconnecte. La révocation envoyait la même demande avec le même identifiant.

**Ce qui a changé.** Le même changement que pour le défaut 5.

**Tests.** `2a a sign-out during a renewal sends no second one`.

**Limite qui reste (défauts 5 et 6).** Sans réseau à la déconnexion, la demande n'est renvoyée qu'une fois (défaut 11). Le serveur garde la session jusqu'à son échéance (90 jours par défaut), comme avant. Test : `known: a sign-out without an answer is sent once more only, and says false`.

**Hypothèse à vérifier.** Lu dans la source d'Open WebUI 0.14.3, non exécuté : `signout` accepte un jeton de renouvellement, même déjà utilisé, et ferme la session. Le serveur peut aussi répondre 200 sans rien fermer pour un jeton qu'il ne sait pas lire.

## 7. Un changement de conversation jette la phrase en cours de dictée (règle 3a) : corrigé

**Suite la plus courte.** La personne commence une phrase. Pendant qu'elle parle, le badge choisit une autre conversation. Le badge envoie ensuite `send`.

**Ce qui a changé.** La phrase en cours reste ouverte et liée à la conversation choisie à son début. La file des changements l'attend, comme une dictée. Le badge n'en apprend rien. La borne de 30 s reste : une phrase encore dite 30 s après le changement est abandonnée sans message (R-310, R-299). La prise est alors terminée et ignorée côté appel et le micro est libéré : l'appel peut se fermer, les alertes sonnent et la réécoute remarche. Le `send` ou le `discard` qui arrive ensuite reste sans message, et la voix tardive n'entre dans aucun appel.

**Limite.** Une phrase finie dont la transcription n'est pas revenue après 30 s de changement est perdue, comme la 2.5.1 la perdait dès le changement.

**Deux défauts de la première correction, corrigés ensuite.** Après les 30 s, le micro restait pris : les alertes ne sonnaient plus et l'appel ne se fermait pas. Et quand le `send` d'une phrase se perdait, un nouveau `start` pendant l'attente du changement laissait l'ancienne prise ouverte dans l'appel, qui ne demandait alors plus aucune réponse. Le nouveau `start` termine maintenant cette prise.

**Tests.** `3a holds when the conversation changes while a sentence is spoken`, `the sentence being spoken is written where it began, after a change of conversation`, `a sentence still spoken after 30 s of a change is given up without a word`, `a sentence still spoken after 30 s of a change frees the microphone: the alert rings and the call closes` et `a start during a change ends the take left open: the response that waited is asked`. Erreurs plantées : `ThrowsSpoken` et `KeepsMic` (le micro reste pris). Le modèle des prises ne voit pas le second défaut : il n'a que deux prises et le badge n'y perd jamais un `send`.

## 8. Un ancien `send` répété répond que la phrase n'est pas comprise (règle 3b) : corrigé

**Suite la plus courte.** La personne envoie la phrase 1, puis la phrase 2. Le badge répète le `send` de la phrase 1.

**Ce qui a changé.** `Phone.end_take` ignore un `send` sans micro ouvert dont le numéro ne dépasse pas le dernier envoyé ou refusé. Un redémarrage du badge remet ces numéros à zéro. Un `send` plus récent sans `start` reçoit toujours un seul `not_understood` (R-292).

**Tests.** `3b holds when an older send is repeated` et `an older send repeated is ignored, and a send never started is told once`. Erreur plantée : `OnlyLastSend`.

## 9. Un message d'appairage en retard ou répété fait échouer une nouvelle association du même badge (règle 4a) : corrigé, sauf un reste

**Suite la plus courte.** La personne oublie le badge. Elle lance une nouvelle association. Le téléphone trouve le badge et se connecte. Le message `BOND_NONE` du retrait demandé par l'oubli arrive à ce moment.

**Ce qui a changé.** Dans `droid/ble/link.blood`, pendant une association, `bond_changed` ne tient compte d'un `BOND_NONE` que si la nouvelle connexion est établie et si Android n'a plus d'appairage. `key_missing` ignore un `KEY_MISSING` tant qu'Android dit que l'appairage est en cours. Hors association, rien ne change.

**Tests.** `4a one link, a new attempt and its refusals, 4b and 4c hold in the whole world`, `4a the late BOND_NONE of a forget does not end the next association of the same badge`, `4a a BOND_NONE said twice does not end the association of the same badge` et `4a a late KEY_MISSING does not end an association that pairs`. Erreurs plantées : `TakesAny` (l'ancien comportement) et `DropsAll` (un vrai refus perdu).

**Reste.** Un `KEY_MISSING` de l'ancienne liaison fait encore échouer l'association s'il arrive avant que le nouvel appairage commence, ou après qu'il a réussi. La suite la plus courte du modèle est : démarrage du service, connexion, perte de la clé, association, badge trouvé, `BOND_NONE`, `KEY_MISSING`. Avant la connexion, la liaison ne peut pas l'ignorer : le test `A-160 a lost key during an association refuses it, without blaming the saved badge` de `droid/ble/link_tests.blood` exige le refus dans cet état. Après l'appairage, ce message ne se distingue pas d'une vraie perte de clé. Test : `known: 4a a late KEY_MISSING ends the next association of the same badge`.

**Hypothèse à vérifier.** Le modèle suppose qu'Android change l'état d'appairage dès la demande. Sur un vrai téléphone, `getBondState` peut encore dire `BOND_NONE` juste après `createBond`. Un `BOND_NONE` en retard qui arrive dans cet intervalle ferait encore échouer l'association.

## 10. Un geste pendant l'envoi d'une réponse est ignoré, et la personne croit l'inverse de ce qui s'est passé : corrigé

**Suite la plus courte.** La personne touche « Autoriser », geste numéro 1. Le serveur met plus de 10 s. Le badge rend les boutons. La personne touche « Refuser », numéro 2, que le téléphone ignorait. L'autorisation réussit et son résultat porte le numéro 1, que le badge jette comme ancien. La personne croit avoir refusé alors que l'outil s'est exécuté.

**Ce qui a changé.** Le téléphone retient le dernier numéro reçu pour une demande en cours d'envoi, et l'identifiant d'alerte par lequel il est arrivé. Le résultat de l'envoi part une seule fois, sous ce numéro et cet identifiant. Pour une permission, il dit l'issue réelle (`allowed` ou `refused`). Pour une question, un autre choix ou une autre phrase reçoit `already_handled` si le premier envoi réussit, et son échec s'il échoue. Rien ne part deux fois vers le serveur.

**Dictées.** Une dictée reçoit son numéro au début du geste, mais n'arrive aux alertes qu'après sa transcription. Elle ne prend donc la place que si son numéro dépasse celui de l'envoi en cours et celui du geste déjà retenu. Sinon elle reçoit `already_handled` aussitôt, sous son propre numéro, comme dans la 2.5.1. C'est aussi le cas après un redémarrage du badge, dont les numéros repartent de 1.

**Limite.** Pour `already_handled`, le badge affiche « Tu as répondu depuis Open WebUI. », même quand la première réponse venait du badge. Le firmware n'est pas modifié.

**Tests.** Les tests `answer number:` de `phone/alerts_answer_number_tests.blood`.

## 11. La déconnexion n'est pas renvoyée quand la connexion gardée est morte : corrigé

**Suite la plus courte.** Une connexion gardée pour être réutilisée est fermée en silence. La personne se déconnecte. La demande `signout` est perdue et la session reste ouverte sur le serveur.

**Ce qui a changé.** `signout` seul est envoyé une seconde fois après une connexion perdue, jamais après une réponse HTTP ni après un délai de 30 s dépassé. Le répéter est sans risque, d'après la source d'Open WebUI.

**Tests.** `R-083 a sign-out whose connection is lost is sent once more, and only once` et les deux tests `R-083` qui le suivent dans `account/session_tests.blood`.

## Durée du modèle de la décision (5b, 5c)

Le test `5b 5c a decision is applied once…` rejoue chacune des 5 063 181 arêtes sur le vrai téléphone, depuis une remise à zéro. `verify.Spec.conform` le fait sur un seul fil, ce qui prend 15 à 17 min. `follow`, dans `phone/badge_verify_tests.blood`, fait les mêmes rejeux (mêmes chemins les plus courts, même comparaison) répartis sur les cœurs, et vérifie qu'il en a rejoué autant que le modèle a d'arêtes. `conform` de `pkg/verify` reste utilisé par les autres tests. Seul sur un Mac à 10 cœurs, le test passe d'environ 15 min 30 à moins de 3 min. Le temps de calcul total monte d'environ 40 % (cœurs lents et partage) : sur une machine chargée, le gain est plus faible.
