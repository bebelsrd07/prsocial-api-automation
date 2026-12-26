# Décomposition de l'APK de référence `pr-social-auto.apk` — et reconstruction v5

> Analyse faite en **lecture seule** (listage des fichiers, manifest, chaînes des
> assets JS). Aucun code de cette APK n'a été copié dans notre application :
> seuls les **comportements** observés ont été réimplémentés proprement, avec
> notre propre code et l'API officielle PR.SOCIAL. L'identité PocketBuilder de
> la référence et son serveur privé ne sont **pas** réutilisés.

## Ce qu'est l'APK de référence

- App « SocialBot » générée par **PocketBuilder** (35 fichiers, un seul `classes.dex` de 343 Ko).
- Package `com.pocketbuilder.app_wsprsocialauto1797099932489`, signature `POCKETBU.*`.
- Permissions sobres : Internet, foreground service, notifications, batterie, fenêtre flottante, wake-lock.
- 14 scripts JS dans `assets/browser/` qui pilotent un WebView.

Elle fonctionne en **deux couches** :

### Couche A — pilote de missions sur le site PR.SOCIAL (WebView + JS injecté)

1. Force le tri **« Les mieux payées »**.
2. Choisit la carte visible à encourager : **moins de places restantes**, puis **meilleure récompense** ; ignore les lignes d'historique (Payée/Rejetée) et garde la trace des cartes déjà essayées.
3. Ouvre la fiche, lit son type d'après le texte du panneau (« Abonnement sur Instagram », « J'aime sur Instagram », « Commenter… »). Types non souhaités → « Annuler la tâche » (confirmation « Oui, l'annuler ») ou Fermer.
4. Si « **Toutes les places sont prises** » → clique **« Tâche suivante »** immédiatement (boucle rapide).
5. Extrait le lien Instagram cible (liens du panneau, segments réservés exclus ; `/p/<code>/` ou `/reel/<code>/` pour les likes ; repli sur le @pseudo mentionné), clique **« Commencer »** une seule fois.
6. Sur Instagram : clique « Suivre » / le cœur ; « Demandé/Requested » (compte privé) ≠ suivi ; limites (« Réessayer plus tard », « limitons la fréquence »…) détectées.
7. Retour sur PR.SOCIAL : clique **« Vérifier »**, lit l'état (validée / échec / en cours), puis enchaîne.
8. Lit les compteurs du tableau de bord : aujourd'hui $, tâches, en vérification, rejetées, versé total.
9. Helpers : diagnostic de page (dump pour le support), scan de liens, et un script « stealth » d'apparence navigateur (non repris chez nous : notre WebView garde un UA mobile honnête).

### Couche B — profils API (20 profils isolés)

- 20 écrans `ApiProfile1..20Activity` + 20 services `ApiOrderService1..20` : **chaque profil garde sa propre session Instagram** (connexion manuelle dans un WebView isolé ; message « Profil indisponible : isolation des cookies impossible » si la séparation échoue).
- Les ordres API **ne passent pas** par l'API officielle depuis l'APK : ils sont relayés par **son serveur privé** (`automatisation-production-…up.railway.app`, routes `/api/app/orders/*`, comptes utilisateurs, clé API stockée côté serveur).
- Fenêtre flottante de suivi des missions par-dessus les autres apps (notre bulle v3 couvre le même besoin).

## Ce que la v5 reconstruit (notre manière)

| Comportement de la référence | Notre v5 |
|---|---|
| Session Instagram complète par profil | Migration base **v3** : cookie Instagram entier chiffré par compte, capturé après connexion validée ou tâche, restauré avant chaque tâche (`IgCookies`). Les cookies PR.SOCIAL ne sont jamais effacés. |
| « Demandé/Requested » ≠ suivi | Détection dans l'Executor, le headless et le pilote ; ordre libéré sans rapport, tâche suivante. |
| Rate-limit (« Réessayer plus tard »…) | Phrases FR ajoutées aux détecteurs existants → pause de sécurité du compte. |
| Pilote de missions du site (tri, fiche, Commencer, Vérifier, tâche suivante, places prises) | **Pilote intégré** dans notre navigateur PR.SOCIAL (bouton ▶ Pilote) : agent JS maison piloté par Kotlin, compte Instagram choisi avec sa session restaurée, annulation des types non souhaités, likes optionnels. |
| Compteurs du tableau de bord | Lecture des compteurs du site, affichage dans le navigateur et dans Plus. |
| 20 services API relayés par serveur privé | **Non repris volontairement** : notre mode API appelle directement l'**API officielle** `api.pr.social` v1 avec **ta** clé (jusqu'à 500 comptes/clé, un seul moteur séquentiel adapté au Moto Z3 Play). Pas de serveur tiers, pas de compte créé chez un tiers. |
| Scripts « stealth » | Non repris : nous gardons un comportement de navigateur mobile ordinaire et honnête. |

## Limites honnêtes de notre pilote

- Le pilote vit dans l'écran navigateur PR.SOCIAL : **garde cet écran ouvert** pendant qu'il travaille (comme la référence garde son WebView). Le mode API headless, lui, tourne en service écran éteint.
- Les textes/boutons du site PR.SOCIAL peuvent changer : le pilote est « best effort », les blocages Instagram (checkpoint, session expirée, lien cassé, demande sur compte privé) le font toujours revenir proprement à la tâche suivante au lieu de rester bloqué.
- Rien ne garantit à 100 % qu'Instagram ne limitera jamais un compte : les pauses anti-ban, caps horaires/journaliers et repos restent la protection principale.
