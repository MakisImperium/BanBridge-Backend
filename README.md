<div align="center">

<img src="docs/helmvard-icon.svg" width="112" height="112" alt="Helmvard logo">

# Helmvard

**The control room for a network of Minecraft Bedrock servers: bans, moderation, player analytics, plugin control and an end-to-end encrypted team chat, in one web panel that is for your team only.**

[![Java 25](https://img.shields.io/badge/Java-25%20LTS-f89820?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/25/)
[![MySQL](https://img.shields.io/badge/MySQL-8.4%20%7C%209.7-4479a1?logo=mysql&logoColor=white)](https://dev.mysql.com/)
[![Docker](https://img.shields.io/badge/run-Docker%20Compose-2496ed?logo=docker&logoColor=white)](#-quick-start)
[![CodeQL](https://github.com/MakisImperium/Helmvard/actions/workflows/codeql.yml/badge.svg)](https://github.com/MakisImperium/Helmvard/actions/workflows/codeql.yml)
[![License](https://img.shields.io/badge/license-AGPL--3.0-e8a33d)](LICENSE)

[Features](#-features) · [Quick start](#-quick-start) · [Operations](#-operations-startsh) · [Configuration](#-configuration) · [Game server API](#-game-server-api) · [Admin panel](#-admin-panel) · [Security](#-security) · [Development](#-development)

</div>

> [!NOTE]
> Helmvard was called **BackendBridge / BanBridge** before. Existing installations keep working: the old `BB_*` variables and `backend.yml` are still read, the database is upgraded automatically, and the game-server plugin takes over its old config.

---

## ✨ Features

| | |
|---|---|
| 🎮 **Game server sync** | Servers report presence, stats, metrics and their own bans, and receive ban changes and commands (kick, message, broadcast, warn, mute). Plugins for Nukkit, PowerNukkitX, Spigot, Paper and a Geyser extension; Java players are tracked by UUID, Bedrock players by XUID. |
| 🧩 **Server management** | See every plugin on every server, what it does, which commands it has and which default commands it **overrides**. Disable plugins and block commands from the panel (own permission, re-applied after every restart). |
| 📈 **Player analytics** | Sessions, active and new players per day, a weekday × hour heatmap, return rates after 1/7/30 days, regulars who stopped playing, popular servers, worlds and commands. |
| 🧭 **Risk score** | Every player gets a 0–100 score with reasons: ban evasion, banned alts, record, unusual K/D, brand-new account. |
| 🛠️ **Root cause analysis** | Average TPS by player count, the player count where lag starts, every drop below 15 TPS with its likely cause (RAM, CPU, players). |
| 🔨 **Moderation** | Warnings, mutes, notes, ban templates with escalation, alt-account and ban-evasion detection, a timeline per player, skins via mc-api.io. |
| 👥 **Team** | Profiles with picture, rank and last seen; team directory; moderation stats per member; invite with starter password; simple user management. |
| 💬 **Team chat** | Channels and direct messages, **end-to-end encrypted** in the browser. The server cannot read them. |
| 🚀 **Setup in minutes** | `./start.sh install` runs everything as a Docker service (optionally with automatic HTTPS), then a setup assistant in the browser does the rest. |
| 🔒 **Team only** | No public pages. Everything except the game-server API needs a login with mandatory 2FA. |

```mermaid
flowchart LR
    GS["🎮 Game servers<br/>(Helmvard plugin)"] -- "presence · stats · metrics · inventory" --> HV["🛡️ Helmvard"]
    HV -- "SSE push: commands · bans · mutes · controls" --> GS
    HV <--> DB[("MySQL")]
    Team["🧑‍💼 Team"] -- "HTTPS (Caddy) · 2FA · E2E chat" --> HV
    HV -. "alerts · logins" .-> DC["💬 Discord"]
```

## 🚀 Quick start

You need a Linux server with **Docker** and **Docker Compose v2**. Nothing else: Java, Maven and MySQL run in containers.

```bash
git clone https://github.com/MakisImperium/Helmvard.git helmvard
cd helmvard
./start.sh install
```

The installer asks for the network name, time zone, a **domain** (then Caddy gets a certificate automatically) or a port, and an optional Discord webhook. It generates all secrets, builds the image, starts the services and shows a **secret setup link**. Open it in your browser:

1. **Network**: name and message prefix (with a live colour-code preview)
2. **Main account**: password for `root`, the protected emergency account
3. **Your account**: a personal admin account for everyday work
4. **Game server**: the first server key; the assistant shows its token and the finished plugin config

After that the setup assistant is locked for good. Sign in, set up 2FA, and a short tour shows you around.

> [!IMPORTANT]
> The encrypted team chat needs a secure context: **HTTPS** (domain mode) or `localhost` (e.g. via `ssh -L 8080:127.0.0.1:8080 server`).

**Connect a game server:** pick the jar for your server software (see [`plugins/`](plugins/README.md)), drop it into the server's `plugins` folder (Geyser: `extensions`) and fill `config.yml` in the `Helmvard` data folder with `baseUrl`, `serverKey` and `serverToken` from the setup assistant or from *Servers* in the panel.

| Server software | Jar | Folder |
|---|---|---|
| Nukkit (CloudburstMC) | `Helmvard-Nukkit.jar` | [`plugins/nukkit`](plugins/nukkit) |
| PowerNukkitX | `Helmvard-PNX.jar` | [`plugins/pnx`](plugins/pnx) |
| Spigot | `Helmvard-Spigot.jar` | [`plugins/spigot`](plugins/spigot) |
| Paper | `Helmvard-Paper.jar` | [`plugins/paper`](plugins/paper) |
| Geyser (extension) | `Helmvard-Geyser.jar` | [`plugins/geyser`](plugins/geyser) |

<details>
<summary><b>Without Docker</b></summary>

Requirements: Java 25, MySQL 8.4 LTS or 9.7 LTS.

```sql
CREATE DATABASE helmvard CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'helmvard'@'%' IDENTIFIED BY '...';
GRANT ALL ON helmvard.* TO 'helmvard'@'%';
```

```bash
./mvnw clean package                                       # builds the panel and the plugin
java -jar backend/target/helmvard.jar                       # uses ./helmvard.yml, creates it if missing
java -jar backend/target/helmvard.jar /etc/helmvard.yml     # or a config path
```

On an empty database Helmvard prints the setup link to the log (`HV_SETUP_TOKEN` fixes the token). With `HV_ROOT_PASSWORD_HASH` set it skips the assistant and creates `root` directly.

Console commands: `stop` · `resetroot <newPassword>` · `reset2fa <user>`.
Maintenance without a console: `HV_NEW_PASSWORD=... java -jar helmvard.jar admin resetroot [config]` · `java -jar helmvard.jar admin reset2fa <user> [config]`.

</details>

## 🧰 Operations (`start.sh`)

`./start.sh` without arguments opens a menu. Every action also works directly. The script speaks **German and English**: `install` asks for the language and remembers it; override it any time with `--lang de|en` (for example `./start.sh --lang en status`) or `HV_LANG=en`.

| Command | What it does |
|---|---|
| `install` | Guided setup and start. Can be run again to change settings; data and secrets are kept. |
| `setup-link` | Shows the link to the setup assistant while setup is pending. |
| `start` · `stop` · `restart` · `status` | Service control. Services restart on their own after a crash or reboot (`restart: unless-stopped`). |
| `logs [lines]` | Live log of the panel. |
| `update` | `git pull`, automatic backup, rebuild, restart. Database changes are applied on start. |
| `backup` | Database dump to `./backups` (gzip, mode 600). |
| `restore <file>` | Restores a dump; makes a backup first. |
| `reset-root` | New password for `root` (asked hidden, passed via environment, never as an argument). |
| `reset-2fa <user>` | Turns 2FA off for an account (lost phone); it is set up again at next sign-in. |
| `config` | Shows settings (no secrets) and lets you change them. |
| `uninstall [--purge]` | Removes the services; `--purge` also deletes all data after two confirmations. |

All settings and secrets live in `.env` (mode 600, git-ignored). **Keep a copy of `.env` with your backups**: without `DATA_KEY`, 2FA secrets cannot be decrypted.

## 🔧 Configuration

`helmvard.yml` holds the defaults. Every value can be overridden by an environment variable, so secrets never have to live in the file. The old `BB_*` names still work.

| Variable | YAML key | Default |
|---|---|---|
| `HV_WEB_BIND` | `web.bind` | `0.0.0.0` |
| `HV_WEB_PORT` | `web.port` | `8080` |
| `HV_DB_URL` | `db.jdbcUrl` | **required** |
| `HV_DB_USER` | `db.username` | |
| `HV_DB_PASSWORD` | `db.password` | |
| `HV_SERVER_AUTH_ENABLED` | `serverAuth.enabled` | `true` |
| `HV_SERVER_TOKEN` | `serverAuth.token` | shared legacy token, optional |
| `HV_SERVER_NAME` | `admin.serverName` | `MyServer` (the name set in the panel wins) |
| `HV_ROOT_PASSWORD_HASH` | `admin.rootPasswordHash` | empty: setup assistant on an empty database |
| `HV_BROADCAST_PREFIX` | `admin.broadcastPrefix` | `§8[§bHelmvard§8] §r` (the prefix set in the panel wins) |
| `HV_DATA_KEY` | `admin.dataKey` | empty: 2FA secrets stored unencrypted; set to `openssl rand -base64 32` |
| `HV_DISCORD_WEBHOOK` | `features.discordWebhookUrl` | empty: no Discord messages |
| `HV_IP_RETENTION_DAYS` | `features.ipRetentionDays` | `90` |
| `HV_TIME_ZONE` | `features.timeZone` | `Europe/Berlin` (day boundaries and heatmap) |
| `HV_SETUP_TOKEN` | | token of the setup link (random if unset) |

Network name and message prefix can be changed at any time under *Settings*; they apply without a restart.

## 🔌 Game server API

Every request except `health` needs `Authorization: Bearer <token>`. Create each game server under *Servers*; it gets its own token (shown once, stored as SHA-256). A server token may only act for its own `serverKey`.

| Method | Path | Purpose |
|:---:|---|---|
| `GET` | `/api/server/health` | Health check |
| `POST` | `/api/server/presence` | Online players (also feeds sessions and analytics) |
| `POST` | `/api/server/stats/batch` | Playtime, kills, deaths; optional world time and command uses |
| `POST` | `/api/server/metrics` | RAM, CPU, TPS, players, network |
| `POST` | `/api/server/inventory` | Plugins and commands of the server; the response is the desired state |
| `GET` | `/api/server/bans/changes?since=<ISO-8601>` | Ban changes with IP/device targets |
| `POST` | `/api/server/bans/report` | Report a ban issued on the server |
| `GET` | `/api/server/commands/poll?serverKey=…&sinceId=0` | Open commands |
| `POST` | `/api/server/commands/ack` | Acknowledge a command |
| `GET` | `/api/server/mutes/active` | Active mutes |
| `GET` | `/api/server/events?serverKey=…` | Push channel (SSE): `commands`, `bans`, `mutes` |

<details>
<summary><b>📦 New payloads</b></summary>

**`POST /api/server/inventory`**
```json
{"serverKey":"lobby","software":"Nukkit","version":"1.0","plugins":[
  {"name":"Essentials","version":"1.2","description":"…","authors":["…"],"enabled":true,"commands":[
    {"name":"ban","description":"…","aliases":["eban"],"overrides":["ban"],"shadowedBy":null}]}]}
```
Response (also sent as command `APPLY_CONTROLS`): `{"disabledPlugins":["…"],"blockedCommands":["home"]}`

**`POST /api/server/stats/batch`** with usage (daily totals, no player link)
```json
{"serverKey":"lobby","players":[…],"worlds":[{"world":"spawn","seconds":120}],"commands":[{"command":"home","count":3}]}
```

</details>

**Commands** from `commands/poll` (acknowledge each with `commands/ack`): `KICK`, `MESSAGE`, `BROADCAST`, `WARN`, `MUTE`, `UNMUTE`, `REFRESH_BANS`, `SHUTDOWN`, `APPLY_CONTROLS`.

## 💻 Admin panel

Pages appear in the navigation only with the matching permission. Roles combine permissions freely under *Roles*.

| Area | Permission |
|---|---|
| Players, player detail · alt accounts | `players.view` · `players.alts` |
| Warn, mute, notes · ban / unban · templates | `players.moderate` · `bans.ban` / `bans.unban` · `bans.templates` |
| Bans · server stats | `bans.view` · `stats.view` |
| Analytics (activity, popularity, risk) | `analytics.view` |
| Team directory, profiles | every team member |
| Moderation stats per team member | `team.view` |
| Team chat · create channels | `chat.use` · `chat.channels` |
| Kick, message, broadcast, restart | `server.commands` |
| Servers and tokens · plugins and commands · disable/block | `servers.manage` · `servers.view` · `servers.plugins` |
| Users · roles · audit log · settings · announcements | `users.manage` · `roles.manage` · `audit.view` · `settings.manage` · `broadcasts.manage` |

## 🔒 Security

> [!WARNING]
> **2FA is mandatory and cannot be switched off.** New accounts with a starter password must first set their own password, then 2FA; until then only the account page is open.

<details open>
<summary><b>Team chat encryption</b></summary>

- Each member has an ECDH P-256 key pair created in the browser. The private key leaves the browser only encrypted with the member's chat passphrase (PBKDF2-SHA-256, 600,000 rounds, AES-256-GCM). On a known device it stays as a non-extractable key in IndexedDB.
- Every chat has an AES-256-GCM key per version, wrapped for each member via ECDH + HKDF-SHA-256. Messages bind channel, key version and sender as associated data.
- Removing a member creates a new key version; new members receive the history from any member who is online.
- The server stores only public keys, wrapped keys and ciphertext. It still sees metadata: who wrote when in which chat.
- A forgotten chat passphrase cannot be recovered by anyone. After setting up new keys, earlier messages come back as soon as another member of each chat is online.

</details>

<details open>
<summary><b>Authentication & sessions</b></summary>

- Sessions are stored in the database (only the SHA-256 of the cookie), survive restarts and expire after 12 hours. Password reset, disabling an account and "sign out everywhere" end all sessions.
- Login is throttled: 5 failures per IP and user, 20 per IP, within 15 minutes. Invalid server tokens: 30 per IP within 15 minutes, then `429`.
- Passwords: PBKDF2-HMAC-SHA256 with 600,000 iterations. New passwords need 12+ characters, must not contain the username and must not be on a list of common passwords. Starter passwords are 16 random characters.
- 2FA secrets are encrypted with AES-256-GCM when `dataKey` is set.
- The setup assistant needs a secret one-time link, compares it in constant time and locks itself after use.
- `root` can only be reset from the console or `./start.sh reset-root`, not from the panel.

</details>

<details open>
<summary><b>Web hardening</b></summary>

- Cookies are `HttpOnly` and `SameSite=Lax`, plus `Secure` over HTTPS.
- Form and JSON posts from other sites are rejected (`Sec-Fetch-Site` / `Origin`).
- Strict Content Security Policy: no inline scripts or styles, no external resources. Charts are server-side SVG; skins are fetched by the backend (TLS 1.3 only), never by the browser.
- Profile pictures are re-encoded to a 256 px PNG; size and dimensions are checked before decoding.

</details>

<details open>
<summary><b>Data & privacy</b></summary>

- IP and device id of players inactive for `ipRetentionDays` are deleted automatically, as are IP/device targets of old bans.
- Sessions are kept 400 days, metrics 30 days. World and command usage is stored as daily totals without any player link.
- Viewing a player profile sends the player's XUID (Bedrock) or UUID (Java) to mc-api.io to show the skin; mention this in your privacy policy.

</details>

### Production

`./start.sh install` with a domain runs Caddy in front ([`deploy/Caddyfile`](deploy/Caddyfile)): automatic certificates, **TLS 1.3 only**, hybrid post-quantum key exchange (`X25519MLKEM768`) with X25519 as fallback. The panel container is then bound to `127.0.0.1` and reachable only through Caddy; the database has no port outside the Docker network.

Dependabot proposes dependency updates weekly, CodeQL scans every push.

## 🧪 Development

```bash
./mvnw test
```

| Test | Needs | Covers |
|---|---|---|
| `UnitTests` | nothing | analytics maths, risk score, root cause analysis, avatars, colour codes, password policy, and a guard that released migrations never change |
| `EndToEndTest` | Docker (skipped without) | MySQL 9.7 via Testcontainers: migrations, setup assistant, login with 2FA and starter passwords, permissions, bans, alts, mutes, alerts, sessions, analytics, server control, chat rules |

Build a single module with `./mvnw -pl backend package` or one plugin with `./mvnw -pl plugins/paper -am package` (`-am` also builds the shared core).

**Releases:** bump the version in `plugins/pom.xml`, then push a tag such as `v2.1.0` (or run the *Release* workflow by hand). The workflow builds everything, runs all tests and publishes a GitHub release with the panel jar, all five plugin jars and `SHA256SUMS.txt`.

```
backend/                                   the panel (helmvard.jar)
plugins/core/                              shared plugin logic behind the Platform interface (no jar)
plugins/bukkit/                            shared Bukkit layer for Spigot and Paper (no jar)
plugins/{nukkit,pnx,spigot,paper,geyser}/  one folder and one jar per server software (Helmvard-*.jar)

backend/src/main/java/org/helmvard/
├── BackendMain, AppConfig, Db             start, config, connection pool + migrations, admin CLI
├── HttpApiServer                          all routes, one virtual thread per request
├── ServerAuth, AdminAuth, LoginThrottle   authentication
├── Avatars, SkinFetcher, LiveBus          profile pictures, skins, SSE
├── repo/                                  database access (analytics, chat, server control, settings, …)
└── adminui/                               HTML of the pages
backend/src/main/resources/
├── admin/app.css, app.js, chat.js         look and behaviour, E2E chat
└── db/migration/                          Flyway migrations
Dockerfile, docker-compose.yml, start.sh   running it as a service
```

> [!IMPORTANT]
> New schema change: add `V<n>__description.sql`. **Never edit a migration that has already shipped**; a unit test fails if you do.

## 📄 License

Helmvard is free software, licensed under the [GNU Affero General Public License v3.0](LICENSE) (`AGPL-3.0-only`). This covers the panel and all game-server plugins.

You may use, modify and share it, also commercially. If you distribute a modified version, or run one as a network service for others, you must publish its source under the same license.

Copyright (C) 2026 MakisImperium
