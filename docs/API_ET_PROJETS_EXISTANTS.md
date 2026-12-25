# PR.SOCIAL Worker API et projets existants — notes de recherche

*Recherches effectuées le 25 décembre 2026. Source officielle : https://api.pr.social/docs/worker*

## 1. Réponse à la question « 500 comptes Instagram via l'API ? »

**Oui, c'est possible — et c'est même le cœur de l'API officielle PR.SOCIAL Worker v1.**

| Fait officiel | Détail |
|---|---|
| Comptes actifs par clé | **500 par défaut** (`limit_reached` dans `/accounts/add` au-delà). Augmentation possible en demandant au Support (ticket « API key »). |
| Liaison en masse | `POST /accounts/add` lie jusqu'à **1000 usernames par appel** (1 plateforme par appel). Formes acceptées : `pseudo`, `@pseudo`, URL de profil. Pays optionnel par compte : `{"username":"...","country":"MG"}`. |
| Déliaison | `POST /accounts/unlink`, jusqu'à 1000/appel. |
| Ordres (batch) | `POST /getOrders` : jusqu'à **200 ordres/appel**, un par compte libre, assignation de **600 s**. |
| Signalement (batch) | `POST /report` : jusqu'à **500 confirmations/appel**, idempotent. |
| Ordres (single) | `GET /getOrder` + `GET /check` (+ `/ignore`, `/cancel`) : le flux classique compatible avec la plupart des bots. |
| Limites de débit | 60 requêtes/min/clé, 50 000 req/jour, 25 000 tâches/jour/clé ; en cas de dépassement : `{"error":"flood","retry_after":N}` + en-tête `Retry-After` (HTTP 429 au niveau IP). **Toujours attendre `retry_after`.** |
| Erreurs métier | HTTP **200** avec `{"error":"..."}` : il faut tester le champ `error`, pas le code HTTP. |
| Clé API | Commence par `prsa_`, délivrée personnellement par l'équipe PR.SOCIAL (Support → ticket « API key », visible ensuite dans Developer area / pr.social/worker/key). Pas d'auto-génération. |

### Ce que l'API fait — et ne fait pas

> « The PR.SOCIAL Public API is a bot-operator API: you link a fleet of social media accounts to your API key, pull orders (follow, like, subscribe, view...), **execute them with your accounts** and report the results. »

- L'API **donne** les ordres et **paie** (balance PR.SOCIAL, instantanément à la confirmation). Elle **n'effectue pas** le like/follow sur Instagram.
- Pour Instagram, le paiement est « **paid once seen** » : la réponse est `status:"on_check"`, le like est décidé en quelques minutes, le follow en quelques heures. Si l'action n'est pas vue → pas payé, la place retourne dans l'ordre. **Ne jamais retirer le like/follow.**
- Il faut donc un **exécuteur** connecté à Instagram avec le compte assigné : navigateur/WebView connecté, session (`sessionid`), extension, ou Playwright sur PC. C'est ce que font tous les projets ci-dessous.
- Gains Instagram **gelés 24–48 h** avant retrait (le jour J + J-1 en UTC restent bloqués).

### Confirmation d'un nouveau compte Instagram

Un compte non confirmé ne reçoit que des **likes** (son premier like est l'examen) :

| État (`GET /accounts/confirm`) | Sens |
|---|---|
| `none` | Pas encore confirmé → prendre une tâche like |
| `waiting` | Un post PR.SOCIAL + une date limite sont donnés (`post_url`, `until`) → liker ce post |
| `checking` | Premier like en vérification → redemander après `retry_after` (60 s) |
| `failed` | Like pas vu → nouvel examen plus tard |
| `confirmed` | Confirmé → tous les services (likes + follows) |

Sans ordre like disponible : `GET /accounts/confirm?post=1` demande un post à liker.

### Rythme par compte (`GET /accounts/limits`)

Chaque compte IG a une pause entre actions, un plafond horaire et un plafond journalier (moitié la première semaine). Dépassement → `account_limit` (limit: pace|hour|day) ou `account_paused`, avec `retry_after`. `/getOrders` liste les comptes sautés dans `skipped`. **Planifier avec `/accounts/limits` évite les rejets.**

### Format d'erreur à connaître

`api_token_invalid`, `empty` (pause 60 s sur ce service), `flood`, `account_not_linked`, `account_not_confirmed`, `account_check_pending|failed`, `order_not_taken` (TTL 600 s expiré), `service_not_for_software` (commentaires IG : jamais fournis aux logiciels), `platform_not_allowed` (clé pas ouverte à Instagram → demander au Support), `on_site` (compte lié au profil du site : inutilisable via clé), `taken` (actif chez un autre opérateur).

## 2. Ce qui existe déjà

### Côté officiel PR.SOCIAL

- **Site pr.social** : tâches manuelles avec screenshot (1 compte lié par plateforme sur le site), wallet USDT/TON/TRX.
- **Outils officiels** (section Tools) : extension Chrome, application Desktop, app Android, et l'API Worker ci-dessus.
- **PR Worker sur Telegram** : le bot/worker Telegram officiel + le formulaire « Worker Card » du site. Aussi `@prsocialfree_bot` pour lier un compte Telegram par code. L'interface Telegram type : boutons inline (solde, tâches, comptes, démarrer/pause), statut du worker, gains du jour, tâches like/follow avec récompense affichée avant prise. **C'est cette interface que l'app Android de ce dépôt reproduit** (onglets Accueil/Tâches/Comptes/Gains/Réglages, statuts Éveillé/Pacing/Dormir/Pause/Éteint).

### Projets connus (GitHub, y compris payants)

| Projet | Forme | Multi-comptes | Exécution IG | Notes |
|---|---|---|---|---|
| **Rhythm Studio** (patihrz) | App locale payante + extension navigateur | **Jusqu'à 500** | Playwright (Chrome/Edge) ou extension compagnon ; Android via Termux + Lemur/Quetta | Dashboard web local, file SQLite, caps heure/jour réglables, délais aléatoires, TTL 600 s géré. Le plus proche d'un produit fini. Extension 1 compte gratuite. |
| **WanzWorker** (irwan38) | Python (Windows/Linux/Docker) | Oui (profils navigateur par compte) | Playwright, connexion manuelle 1 fois, **aucun mot de passe stocké** | Pacing officiel respecté, confirmation auto des nouveaux comptes, `--once`, `--max-tasks`. |
| **Donsmart234/prsocial-bot** | Bot Telegram + Mini App (privé, owner-only) | Oui (Supabase) | Sessions IG chiffrées au repos, worker conservateur | Dashboard earnings, statuts « Awake/Pacing/Sleeping/Paused », pings Telegram réveil/pause/première tâche du jour, réglage clé API. Modèle d'interface le plus proche d'un « PR Worker Telegram ». |
| **Haddad05/pr-social-bot** | Python + Playwright (CLI, cron) | Oui | Chromium par compte, `--batch` ou single | FR/EN, limites lues via `/accounts/limits`, pas d'endpoint balance (stats locales). |
| **MandaHarou/Pr_Sociale_Automation-** | Python + Playwright | Oui | Session persistante ou import `sessionid` | Français, `login --sessionid`, pacing configurable, marge TTL 520 s. |
| **HirokiAkihiko/prsocial-bot** | Python **Termux** (Android) | 1 compte | Cookie IG en fichier local, HTTP | Pensé téléphone : cookie + clé API en fichiers locaux, notifications Telegram optionnelles, shield checkpoint/429. |
| **Chungg222/bot_prsocial** | Bot Telegram multi-utilisateurs | Oui (SQLite) | IG Web GraphQL en HTTP (curl_cffi), sans navigateur | `/ig_run`, `/ig_accounts`, commandes FR/EN/VN/ID. Le plus « technique » : pas de Chromium. |
| **joucymaster/pr-social** | Script Termux de suivi | — | **Manuel** (tracker + screenshots) | Ne fait aucun like auto : organise les tâches manuelles. Utile comme alternative 100 % manuelle. |

**Enseignements repris dans cette app :**
1. Le pacing officiel (`retry_after`, `/accounts/limits`, pause 15 s) est la seule protection crédible — tous les bots sérieux le respectent.
2. Deux familles d'exécution : navigateur par compte (Playwright/extension) ou HTTP GraphQL/cookie. Sur un téléphone Android 9, Playwright est trop lourd → ici, **WebView par compte** (+ sessionid importé) en mode semi-auto, auto-clic expérimental optionnel.
3. Confirmation des nouveaux comptes par le premier like, toujours prévue.
4. Aucun projet sérieux ne stocke le mot de passe Instagram : session navigateur ou cookie `sessionid`.

## 3. Choix pour le Motorola Z3 Play (Android 9)

- **Kotlin natif, `minSdk = 28`**, framework uniquement (aucune dépendance) : APK léger, démarrage rapide, compatible Snapdragon 636 / 4 Go RAM.
- **SQLite local** pour les 500 comptes + historique/gains ; liste affichée **par pages de 50** (jamais 500 vues d'un coup).
- **Clé API + sessionid chiffrés** via Android Keystore (AES-256-GCM). Aucun mot de passe Instagram demandé.
- **Mode single par défaut** (`/getOrder` + `/check`) : sur téléphone en semi-auto, prendre 200 ordres batch à la fois serait ingérable (chacun expire dans 600 s). Le batch (`/getOrders` + `/report`) existe, avec petit compteur conseillé (5).
- **Executor WebView** : les cookies sont remplacés par le `sessionid` du compte assigné avant chargement de la cible ; bouton « J'ai fait l'action » → `/check` ; « Ignorer » → `/ignore` ; « Lien cassé » → `/cancel`. Libération automatique à 520 s si rien n'est fait.
- **Auto-clic expérimental désactivé par défaut** : heuristique JS (cœur `aria-label=Like`, bouton « Suivre »). Instagram peut détecter l'automatisation (checkpoint, limite d'action, bannissement) : comptes secondaires uniquement, et toujours vérifier à l'écran avant de signaler.

## 4. Endpoints utilisés par l'app

Base : `https://api.pr.social/api/v1` — `api_token` en query partout sauf `/health`.

```
GET  /health
GET  /services
POST /accounts/add        {platform, usernames[]}          (chunks de 200 dans l'app)
GET  /accounts?platform=instagram&page=&limit=500
POST /accounts/unlink     {platform, usernames[]}
GET  /accounts/confirm?usernames=&post=1&fresh=1
GET  /accounts/limits?usernames= | ?page=
GET  /getOrder?service_id=&account_identity=
POST /getOrders           {service_id, count<=200}
GET  /check?order_id=&account_identity=
POST /report              {reports:[{order_id, account}]}  (<=500/appel)
GET  /ignore?order_id=&account_identity=
GET  /cancel?order_id=&account_identity=
```

## 5. Avertissements

- Utiliser uniquement des **comptes secondaires**, publics, avec avatar/posts/abonnés (le contrôle qualité `check_status` les classe `failed` sinon).
- L'API ne garantit ni les gains (dépend des ordres disponibles) ni la sécurité des comptes face à Instagram.
- Ne jamais signaler (`/check`, `/report`) une action qui n'a pas réellement été faite sur Instagram par le compte assigné : non vu = non payé, et les abus peuvent faire perdre les gains gelés.
- La clé `prsa_...` et les `sessionid` sont des secrets : ne pas les partager, ne pas les commiter dans Git.

## 6. Mise à jour v2 — captures officielles, arrière-plan, anti-ban

Les captures fournies montrent l'app officielle **PR Worker** (Android) : thème clair, carte bleue « Gagné aujourd'hui $ / tâches comptées » avec compteurs par type d'action (vue/cœur/follow/commentaire), rangée d'avatars ronds avec badge de pause et bouton « Ajouter », interrupteur « Travail désactivé — X comptes prêts », onglet Comptes avec « X sur 10 sur ce téléphone », statuts Instagram en orange (« Pause des lancements de bots jusqu'à 14:01 », « Pause des stories jusqu'à 14:00 »), compteur journalier, menu ⋮, tri/synchro en haut à droite et gros bouton « + Ajouter ». Navigation : Travail / Comptes / Journal / Plus.

Conséquences implémentées dans cette app :

- **Reproduction de cette interface** (4 onglets, carte gains, cercles de comptes scrollables horizontalement, interrupteur Travail branché sur le service, lignes de comptes avec statut coloré + heure + compteur + menu ⋮, FAB Ajouter).
- **Arrière-plan écran éteint** : service foreground Android (`dataSync`) avec notification d'état permanente et notification haute priorité à chaque ordre, WakeLock partiel renouvelé pendant les cycles, `START_STICKY`, exemption batterie guidée, démarrage après reboot optionnel. Limite honnête du mode semi-auto : l'action manuelle dans Instagram demande l'écran ; le mode headless (WebView de service) vise le sans-écran mais reste expérimental — Instagram peut le détecter ou bloquer le chargement. Dans les deux cas, si rien n'est vérifié, l'ordre est libéré (`/ignore`) plutôt que rapporté à tort.
- **Santé des comptes / erreurs** : chaque erreur API est classée par compte (`limited` avec le champ `limit` pace/hour/day, `resting`, `quality_failed`, `gone`, `session_expired`) et la page Instagram est inspectée (phrases de limitation connues, `/challenge`, `/accounts/login`) : détection ⇒ pause longue du compte (`checkpointRestHours`, défaut 24 h), ordre libéré sans rapport, ligne de statut rouge/orange dans Comptes et journal. Un compte absent de la synchro complète est marqué `gone` plutôt que supprimé en silence.
- **Anti-ban** : la seule protection réelle reste le respect des limites officielles (`/accounts/limits`, `retry_after`, pause 15 s) + repos anti-ban programmés + plafonds prudents par compte + plages horaires + phases. Le proxy est conservé **par compte** ; Android ne permet pas de proxy WebView par compte dans une app classique (sans app VPN/proxy par-application), donc l'IP réelle d'Instagram se change via une telle app — le champ proxy reste prêt pour les modes HTTP. **Aucun système n'est 100 % infaillible** : concentrer des centaines de comptes sur une même IP/empreinte reste détectable ; changer de réseau (4G/WiFi/VPN par-app) et garder des comptes secondaires sont indispensables.
- **Paiement** : l'API worker n'expose ni solde ni retrait. Un navigateur intégré séparé ouvre pr.social (compte, retraits, page clé `pr.social/worker/key`) ; localement, l'app suit les gains, le `on_check` et une estimation « libérable >48 h » (gel IG 24–48 h).
- **Timers/phases** : pause/aléa/plafond/sommeil globaux, surcharges par compte (pause, caps heure/jour, plage horaire, proxy), phases horaires `HH:MM-HH:MM like,follow` avec presets, repos anti-ban tous les N accomplissements.
- **Inter-follow interne** : file séquentielle « mes comptes → mon compte cible » hors API PR.SOCIAL (aucun `/report`), confirmation réelle par compte (écran ou headless), pause + aléa entre chaque follow, plafond journalier par source, arrêt immédiat sur checkpoint. À petite dose : une rafale de centaines de follows vers un seul profil est un motif de spam classique côté Instagram.
