# PR Worker IG — Android 9 (Motorola Z3 Play)

Application Android native pour piloter **jusqu'à 500 comptes Instagram** via l'**API officielle PR.SOCIAL Worker v1**, avec une interface dans l'esprit du **PR Worker Telegram** (statut du worker, gains du jour, tâches, comptes, réglages).

> **Oui, 500 comptes via l'API, c'est réel** : la doc officielle indique 500 comptes actifs par clé par défaut, `/accounts/add` jusqu'à 1000 usernames/appel, `/getOrders` 200 ordres/appel et `/report` 500/appel. Détails et projets existants (Rhythm Studio, WanzWorker, bots Telegram/Termux...) : voir [docs/API_ET_PROJETS_EXISTANTS.md](docs/API_ET_PROJETS_EXISTANTS.md).
>
> **Nuance essentielle** : l'API donne les ordres et paie si Instagram *voit* l'action (like/follow = `on_check`). Elle ne clique pas à ta place sur Instagram : l'app ouvre donc Instagram connecté au bon compte, tu fais l'action, l'app signale.

## Interface (type PR Worker Telegram)

- **Accueil** — carte de statut (🟢 Éveillé · ⏳ Pacing · 🌙 Dort · ⏸ Pause · ⚫ Éteint), boutons Démarrer/Pause/Stop, gains du jour, comptes prêts x/500, ordre en cours avec compte à rebours 600 s, journal.
- **Tâches** — services Instagram like/follow (`/services`) avec récompense et ordres libres, bouton « Prendre un ordre », historique local des statuts (ok / on_check / erreur...).
- **Comptes** — liaison en masse (un pseudo par ligne → `/accounts/add`, chunks de 200), synchro complète (comptes + limites `/accounts/limits` + confirmation `/accounts/confirm`), recherche, pages de 50, badges confirmation (*none/waiting/checking/confirmed*) et qualité, limites like/follow du jour, import `sessionid` chiffré par compte, déliaison.
- **Gains** — totaux locaux d'après `/check` et `/report` (pas d'endpoint `/balance` officiel), par compte, compteur `on_check`.
- **Réglages** — clé `prsa_` chiffrée (Android Keystore), test `/health` + `/services`, toggles like/follow, mode batch, auto-clic expérimental (désactivé par défaut), rythme (pause mini, aléa, plafond perso/jour), sommeil nocturne.

## Téléphone visé

| | |
|---|---|
| Modèle | Motorola Moto Z3 Play |
| Android | 9 (Pie) → `minSdk = 28` |
| RAM/CPU | 4 Go / Snapdragon 636 → app Kotlin framework-only, SQLite, listes paginées |

## Installation de l'APK (sans Android Studio)

1. Pousse ce dépôt sur GitHub (le workflow `.github/workflows/build-apk.yml` se déclenche sur push des dossiers `android/**`).
2. Onglet **Actions** → run « Build APK (Android 9+) » → artifact **pr-worker-ig-debug-apk** → télécharge l'APK, copie-le sur le téléphone, autorise « Sources inconnues » pour l'installer.
3. Ou sur étiquette `v*` : l'APK est joint à la **Release** GitHub.
4. Ou en local : Android Studio → ouvrir `android/` → Run (Java 17, SDK 34).

## Démarrage (1ère fois)

1. Sur pr.social : demande une clé via **Support → ticket « API key »** (elle apparaît dans *Developer area*). Une clé commence par `prsa_`.
2. Dans l'app : **Réglages** → colle la clé → **Tester l'API**.
3. **Comptes** → colle tes pseudos IG (compteurs publics, non liés à ton profil sur le site) → **Lier** → **Synchroniser**.
4. Pour chaque compte, confirme-le : bouton **Confirmer** (1er like = examen ; sinon `?post=1` donne un post à liker).
5. Optionnel mais recommandé : **Session** → importe le `sessionid` du compte (cookie, *jamais* le mot de passe). Sinon, connecte-toi à la main dans l'écran Instagram de l'app.
6. **Accueil → Démarrer** : l'app prend un ordre (`/getOrder`), ouvre Instagram, tu fais le like/follow, tu touches « J'ai fait l'action » → `/check`. Respecte le pacing (15 s mini, limites heure/jour PR.SOCIAL).

## Client Python de secours (Termux)

`worker/prsocial_client.py` (stdlib uniquement) pour tester les endpoints sur le même téléphone :

```bash
export PRSOCIAL_API_KEY=prsa_...
python3 worker/prsocial_client.py health
python3 worker/prsocial_client.py services --instagram
python3 worker/prsocial_client.py accounts-add @pseudo1 @pseudo2 --country MG
python3 worker/prsocial_client.py get-order --service-id 41 --account pseudo1
python3 -m unittest discover tests -v
```

## Démo visuelle

`preview/index.html` : maquette navigable de l'interface (aucun appel réseau, données fictives), dans un cadre téléphone. Servir le dossier `preview/` avec n'importe quel serveur statique.

## Nouveautés v3 (demandes suivantes)

Voir section dédiée ci-dessous.

## Nouveautés v2 (retour captures officielles + demandes)

- **Interface type app officielle** : thème clair bleu/blanc, onglets **Travail / Comptes / Journal / Plus**, carte bleue « Gagné aujourd'hui » (compteurs ♥/👤+ du jour), rangée de comptes ronds scrollable avec anneau de statut et **+ Ajouter**, carte interrupteur « Travail actif/désactivé — X comptes prêts ».
- **Comptes façon capture** : lignes avatar + pseudo + statut coloré (« Pause … jusqu'à HH:MM », « Limite … », « Checkpoint … », « Session expirée »), heure de dernière activité, compteur du jour, menu **⋮** : Détails, **Reconnecter**, Session, Confirmer, **éteindre/allumer (interrupteur)**, Timers/limites/proxy par compte, Délier. Tri (nom/récents/prêts) + synchro en haut à droite, gros bouton **+ Ajouter**.
- **Arrière-plan écran éteint** : `WorkerService` foreground (notification d'état + notification haute priorité « Ordre prêt »), WakeLock pendant les cycles, `START_STICKY`, redémarrage après reboot (optionnel), bouton d'exemption batterie. Deux modes d'exécution : **écran** (semi-auto, vérifiable) et **headless expérimental** (WebView de service, sans écran — Instagram peut le détecter/bloquer : désactivé par défaut).
- **Gestion d'erreurs & santé des comptes** : classification de chaque erreur API (`account_limit` avec champ `limit`, `account_paused`, `account_check_failed`, `account_not_linked`...) et détection dans la page Instagram (phrases checkpoint/limite, page `/challenge`, `/accounts/login`) → compte mis en pause longue (`checkpointRestHours`), ordre libéré **sans** rapport, journalisation. Champs `health_status/detail/until` par compte, affichés en rouge/orange/vert.
- **Anti-ban** (réduction de risque, **aucun système n'est infaillible**) : pause mini + aléa par compte, plafonds heure/jour effectifs (override compte > limites officielles `/accounts/limits` > plafond global), plage horaire par compte, **repos programmés** (tous les N accomplissements), phases horaires globales, proxy **conservé par compte** (limite Android : pas de proxy WebView par compte sans app VPN/proxy par-app — le pacing reste la vraie protection).
- **Navigateur PR.SOCIAL intégré** (`BrowserActivity`) : compte, solde/retraits et clé API (`pr.social/worker/key`) — car l'API n'a pas d'endpoint de paiement. Séparé de l'executor Instagram.
- **Timers & phases** : réglages globaux (pause, aléa, plafond/jour, sommeil), timers par compte (pause, caps, plage horaire, proxy), et **phases horaires** automatiques par lignes `HH:MM-HH:MM like,follow` avec presets.
- **Inter-follow interne** : tes comptes suivent ton compte cible (hors PR.SOCIAL, rien à reporter), file séquentielle avec pause par compte (réglable), plafond/jour par source, arrêt sur checkpoint. Petits nombres recommandés.

## Nouveautés v3 (demandes suivantes)

- **Lien du navigateur PR.SOCIAL modifiable** (Plus > Paiements) : colle ton **lien de parrainage** complet pour inviter quelqu'un à créer un nouveau compte PR.SOCIAL avec ton code, ou une page précise (paiement, clé API). La barre d'adresse du navigateur intégré est aussi éditable et le lien tapé devient le lien d'entrée par défaut.
- **Aide « ? » sur chaque paramètre** : rythmes, anti-ban, phases horaires, inter-follow, bulle, thème, timers par compte, clé API... un petit point d'interrogation ouvre une explication simple, complète et fermable (« Compris »).
- **Thème clair / système / sombre doux** (Plus > Apparence) : palette bleu-gris « pas très sombre », appliquée immédiatement et mémorisée.
- **Bulle flottante** (Plus > Apparence, interrupteur désactivable) : petit rond « PR » tactile et déplaçable par-dessus toutes les apps ; un toucher ouvre un panneau (état, ordre en cours, comptes prêts, Démarrer/Arrêter, Ouvrir l'app, Masquer la bulle). Autorisation Android « affichage par-dessus d'autres applications » guidée.
- **Export du journal** (Plus > Journal & dépannage) : fichier `.txt` via le sélecteur Android ou copie presse-papiers — toutes les actions, erreurs et statuts, **sans aucun secret** (ni clé API, ni sessionid), à joindre en cas de bug.
- **Validation du bon compte Instagram à la reconnexion** : après connexion dans l'Executor (un compte Meta peut contenir plusieurs comptes IG), l'écran « Choisir le compte et valider » liste les comptes détectés dans la page (profil, navigation, sélecteur Meta) ; la session n'est enregistrée que pour le compte sélectionné. En mode reconnexion, les pages de login/challenge ne ferment plus l'écran.

## Nouveautés v7 — passage à l'échelle 500 comptes

- Sélection du compte optimisée pour les centaines de comptes : l'éligibilité se calcule en mémoire, les plafonds (requêtes SQL) ne sont vérifiés que sur les comptes triés, jusqu'au premier libre — le Moto Z3 Play ne rame plus à chaque cycle quand la liste est pleine.
- L'accueil distingue clairement les deux modes : « Profil unique » (1 compte, pour démarrer ou tester) et « Multi-comptes » jusqu'à 500 comptes liés par clé (plafond officiel), avec rotation du compte le moins récemment utilisé. L'ajout en masse (un pseudo par ligne, envoi par paquets) et la synchronisation des limites existaient déjà dans Comptes.

## Nouveautés v6 — « Profil unique sans serveur »

Le mode le plus simple, comme les profils de l'application de référence mais **sans son serveur ni licence** : sur l'accueil, active « Profil unique sans serveur (un compte à la fois) » puis « Choisir le profil ». Le worker ne prend alors des ordres API que pour ce seul compte (un par un, session Instagram complète restaurée), en direct avec ta clé officielle. Ce compte devient aussi celui du pilote de missions du site. Désactive l'interrupteur pour revenir à la rotation entre tous les comptes.

## Nouveautés v5 — reconstruction « comme la référence » (APK décomposé)

L'APK de référence fourni (`pr-social-auto.apk`, app « SocialBot » générée par PocketBuilder, décomposée en lecture seule) combine deux couches : un pilote de missions sur le site PR.SOCIAL et des profils API à session Instagram isolée relayés par **son serveur privé**. Ces comportements ont été **réécrits proprement** dans cette app (voir `docs/REFERENCE_APK_NOTES.md`) — aucun code de la référence n'est repris, son serveur privé et son identité ne sont pas utilisés, et le mode API reste l'**API officielle PR.SOCIAL avec ta clé**.

- **Session Instagram complète par compte** (migration base v3) : après une connexion validée ou une tâche réussie, l'app conserve le cookie Instagram entier du compte (sessionid, csrftoken, ds_user_id…) chiffré, et le restaure avant chaque tâche de ce compte — comme un profil isolé. Les cookies PR.SOCIAL ne sont jamais effacés.
- **« Demandé / Requested » enfin détecté** : sur un compte privé, Instagram affiche « Demandé » et non « Suivi ». Ce n'est pas un abonnement payé : l'ordre est libéré immédiatement et la tâche suivante démarre (mode API comme inter-follow).
- **Rate-limit Instagram en français** : « Réessayer plus tard », « Nous limitons la fréquence », « Action bloquée »… déclenchent la même pause de sécurité que les messages anglais.
- **Pilote de missions du site** (bouton ▶ Pilote dans le navigateur PR.SOCIAL, interrupteur dans Plus) : tri « Les mieux payées », ouverture de la fiche avec le moins de places restantes (puis la meilleure récompense), annulation immédiate des types non souhaités (commentaires, autres réseaux, likes si désactivés), « Toutes les places sont prises » → « Tâche suivante » tout de suite, « Commencer » → lien Instagram de la fiche → action avec le compte choisi → retour → « Vérifier » → fiche suivante. Le pilote lit aussi les compteurs du tableau de bord du site (aujourd'hui $, tâches, en vérification, rejetées, versé) affichés ensuite dans Plus.
- Interrupteur Plus « Pilote : accepter aussi les likes » pour limiter le pilote aux abonnements ou inclure les likes.

## Nouveautés v4 (liens cassés, full auto, cookies, installation)

- **Retour automatique sur lien cassé** : la page Instagram « page pas disponible » (FR/EN/ES/PT) ou une erreur HTTP 404/410 est détectée dans l'Executor **et** en headless → l'ordre est annulé via `/cancel` et le worker passe au suivant, sans attendre le timer de 10 minutes.
- **« Déjà fait » libéré sans rapport** : si le post est déjà liké ou le compte déjà suivi, l'ordre est libéré (`/ignore`) immédiatement au lieu d'être rapporté (comportement des workers existants, ex. WanzWorker).
- **Bouton introuvable en headless** : un second essai après quelques secondes, puis libération rapide (au lieu d'attendre 90 s).
- **Mode sans écran vraiment respecté** : quand le headless est actif, les tâches partent dans le service **même si l'app est ouverte** (avant, l'écran de tâche s'ouvrait quand même). En headless, les comptes sans sessionid importée sont sautés.
- **Interrupteur « Mode 100% automatique (sans écran) »** dans la carte Travail de l'accueil : active sans-écran + auto-clic + images coupées en un geste.
- **Photos/vidéos Instagram non chargées** (réglage dédié, activé par défaut) : pages plus rapides, beaucoup moins de données mobiles ; les boutons Like/Suivre restent détectés.
- **Cookies PR.SOCIAL préservés** : l'Executor et le headless n'effacent plus **tous** les cookies du CookieManager partagé (seuls les cookies Instagram du compte sont écrasés) ; le navigateur PR.SOCIAL accepte les cookies tiers et les enregistre explicitement (`flush`) à chaque page/pause.
- **Installation par-dessus l'ancienne version** : la CI met en cache la clé de signature debug pour que les builds suivants aient la **même signature** et s'installent en mise à jour (une désinstallation reste nécessaire pour la toute première fois si la version précédente était signée avec une autre clé éphémère).

## Sécurité

- Clé API et `sessionid` chiffrés au repos (Keystore AES-GCM), jamais loggés, `allowBackup=false`.
- **Aucun mot de passe Instagram** n'est demandé ni stocké.
- Comptes secondaires uniquement : Instagram peut limiter/bannir un compte qui like/follow trop vite. L'auto-clic est expérimental et désactivé par défaut.
- Ne signale (`/check`, `/report`) que des actions réellement faites par le compte assigné, garde le like/follow (sinon pas payé).

## Structure

```
android/                     App Kotlin (minSdk 28, framework only)
  app/src/main/java/com/prworker/ig/
    MainActivity.kt          5 onglets type PR Worker Telegram
    ExecutorActivity.kt      WebView Instagram par compte (+ auto-clic optionnel)
    api/PrSocialApi.kt       Client officiel v1 (tous endpoints worker)
    data/Store.kt            SQLite + Keystore (clé API, sessionid)
    data/Models.kt           Modèles + normalisation des pseudos
    worker/WorkerEngine.kt   Boucle worker (pacing, TTL 520s, batch/single, phases, sante, inter-follow)
    worker/WorkerService.kt  Service foreground arriere-plan (notification, WakeLock)
    worker/HeadlessExecutor.kt Execution sans ecran experimentale
    worker/BootReceiver.kt   Redemarrage apres reboot (optionnel)
    BrowserActivity.kt       Navigateur PR.SOCIAL integre (paiement)
worker/prsocial_client.py    Client Python de référence (Termux/tests)
preview/index.html           Démo visuelle navigable
docs/API_ET_PROJETS_EXISTANTS.md  Recherche API + projets existants
.github/workflows/build-apk.yml   APK automatique sur GitHub
tests/                       Tests unitaires du client Python
```
