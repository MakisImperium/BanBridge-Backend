# BackendBridge

Central ban management, player stats and live presence for a network of Minecraft Bedrock servers, with a web admin panel.

- Game servers report presence, stats, metrics and their own bans, and receive ban changes and commands (kick, message, broadcast).
- Admins work in a web panel: players, bans, server performance, users, roles, game servers and an audit log.
- Changes reach game servers instantly over a push channel; polling keeps working as a fallback.
- Moderation beyond bans: warnings, mutes, notes, ban templates with escalation, alt-account detection, a timeline per player.
- Team only: there are no public pages. Everything except the game-server API requires an admin login.
- Operations: server alerts (low TPS, server silent), scheduled announcements, restart and ban reload per server, Discord webhook, 2FA for admins.

## Requirements

- Java 25 (LTS) or newer
- MySQL 8.4 LTS or 9.7 LTS (the tests run on 9.7; MariaDB is untested)
- Docker, only to run the end-to-end tests

Maven does not need to be installed: the wrapper (`./mvnw`, `mvnw.cmd`) downloads the pinned Maven version.

## Quick start

```bash
./mvnw clean package
java -jar target/BackendBridge-1.0-SNAPSHOT.jar            # uses ./backend.yml, creates it if missing
java -jar target/BackendBridge-1.0-SNAPSHOT.jar /etc/bb.yml # or a config path
```

On start the backend migrates the database schema on its own (Flyway, `src/main/resources/db/migration`).
An existing database from before Flyway is adopted as version 1 and only receives the newer migrations; data stays untouched.
An empty database gets the full schema. You only create the database and the user:

```sql
CREATE DATABASE banbridge CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'banbridge'@'%' IDENTIFIED BY '...';
GRANT ALL ON banbridge.* TO 'banbridge'@'%';
```

If no `root` admin exists yet, one is created and its password is printed once to the console.
Console commands: `stop`, `resetroot <newPassword>`.

## Configuration

`backend.yml` holds the defaults. Every value can be overridden by an environment variable, so secrets never have to live in the file:

| Variable | YAML key | Default |
|---|---|---|
| `BB_WEB_BIND` | `web.bind` | `0.0.0.0` |
| `BB_WEB_PORT` | `web.port` | `8080` |
| `BB_DB_URL` | `db.jdbcUrl` | required |
| `BB_DB_USER` | `db.username` | |
| `BB_DB_PASSWORD` | `db.password` | |
| `BB_SERVER_AUTH_ENABLED` | `serverAuth.enabled` | `true` |
| `BB_SERVER_TOKEN` | `serverAuth.token` | shared legacy token, optional |
| `BB_SERVER_NAME` | `admin.serverName` | `MyServer` |
| `BB_ROOT_PASSWORD_HASH` | `admin.rootPasswordHash` | empty: random password on first start |
| `BB_BROADCAST_PREFIX` | `admin.broadcastPrefix` | `§8[§bBackendBridge§8] §r` |
| `BB_DATA_KEY` | `admin.dataKey` | empty: 2FA secrets stored unencrypted; set to `openssl rand -base64 32` |
| `BB_DISCORD_WEBHOOK` | `features.discordWebhookUrl` | empty: no Discord messages |
| `BB_IP_RETENTION_DAYS` | `features.ipRetentionDays` | `90` |

Generate a password hash: `java -cp target/BackendBridge-1.0-SNAPSHOT.jar org.backendbridge.PrintPasswordHash <password>`.

## Game server API

Every request except `health` needs `Authorization: Bearer <token>`.

**Tokens.** Create each game server in the admin panel under *Servers*. It gets its own token, shown once and stored only as SHA-256.
A server token may only act for its own `serverKey`; requests for another key are rejected with `403`.
The shared token from `serverAuth.token` still works for every server, so existing plugins keep running.
Once every server has its own token, remove the shared one.

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/server/health` | `{"status":"ok","serverTime":"…","dbOk":true}` |
| POST | `/api/server/presence` | `{"serverKey":"lobby","snapshot":true,"players":[{"xuid":"…","name":"…","online":true,"ip":"…","hwid":"…"}]}` |
| POST | `/api/server/stats/batch` | `{"players":[{"xuid":"…","name":"…","playtimeDeltaSeconds":60,"killsDelta":1,"deathsDelta":0}]}` |
| POST | `/api/server/metrics` | `{"serverKey":"lobby","ramUsedMb":2048,"ramMaxMb":4096,"cpuLoad":0.42,"playersOnline":31,"playersMax":100,"tps":19.9,"rxKbps":420,"txKbps":980}` |
| GET | `/api/server/bans/changes?since=<ISO-8601>` | Ban changes since a point in time (`BAN_UPSERT` entries) |
| POST | `/api/server/bans/report` | `{"serverKey":"lobby","ban":{"xuid":"…","reason":"…","durationSeconds":86400,"ip":"…","hwid":"…"}}` |
| GET | `/api/server/commands/poll?serverKey=…&sinceId=0` | Open commands (`KICK`, `MESSAGE`, `BROADCAST`, …) |
| POST | `/api/server/commands/ack` | `{"serverKey":"lobby","id":42}` |
| GET | `/api/server/mutes/active` | Active mutes: `{"mutes":[{"xuid":"…","reason":"…","createdAt":"…","expiresAt":null}]}` |
| GET | `/api/server/events?serverKey=…` | Push channel, see below |

Request bodies are limited to 1 MB. Name a player only when you know it: a presence or stats entry without `name` keeps the stored name.

### Push channel

`GET /api/server/events?serverKey=lobby` is a Server-Sent Events stream. It sends:

- `commands`: new commands are waiting, call `commands/poll` now
- `bans`: bans changed, call `bans/changes` now
- `mutes`: mutes changed, call `mutes/active` now
- a keep-alive comment every 15 seconds; the connection also counts as "last seen"

The events are hints only, the data still comes from the endpoints above. A plugin that keeps polling works as before.
In the admin panel, *Servers* shows per server whether it is connected via push.

### What a plugin has to handle

Commands from `commands/poll` (`payloadJson` is a JSON string). Acknowledge each one with `commands/ack`.

| `cmdType` | Payload | Expected behavior |
|---|---|---|
| `KICK` | `{"xuid","reason"}` | kick the player |
| `MESSAGE` | `{"xuid","message"}` | private message |
| `BROADCAST` | `{"message"}` | message to every player |
| `WARN` | `{"xuid","reason"}` | show the warning to the player (title or chat) |
| `MUTE` | `{"xuid","reason","expiresAt"}` | block chat until `expiresAt` (`null` = until unmuted) |
| `UNMUTE` | `{"xuid"}` | allow chat again |
| `REFRESH_BANS` | `{}` | load `bans/changes` from the beginning |
| `SHUTDOWN` | `{"reason"}` | stop the server; the host restarts it |

`bans/changes` entries carry `targets`: `[{"type":"IP","value":"…"},{"type":"HWID","value":"…"}]`.
A player whose IP or device matches an active ban target should be refused as well (alt-account bans).
On start, a plugin loads `mutes/active` once and then follows the `mutes` push event.

## Admin panel

Open `http://<host>:8080/admin/`. Pages appear in the navigation only with the matching permission.

| Page | Permission |
|---|---|
| Players, player detail | `players.view` |
| Ban / unban | `bans.ban` / `bans.unban` |
| Bans | `bans.view` |
| Server stats | `stats.view` |
| Kick, message, broadcast | `server.commands` |
| Servers and tokens | `servers.manage` |
| Users | `users.manage` |
| Roles and permissions | `roles.manage` |
| Audit log | `audit.view` |
| Alt accounts, ban IP/device and alts | `players.alts` |
| Warn, mute, notes | `players.moderate` |
| Ban templates | `bans.templates` |
| Announcements | `broadcasts.manage` |

Ban templates hold a reason and duration steps in hours, e.g. `24, 168, 0`: the first ban with this template lasts 24 h, the second 7 days, every further one is permanent.

Server alerts open when a server has not reported for 2 minutes (only servers active in the last 24 h) or its last three TPS values average below 15. They show in the panel and go to Discord.

Security in short:

- Sessions are stored in the database (only the SHA-256 of the cookie), survive restarts and expire after 12 hours. A password reset signs the user out everywhere.
- Login is throttled: 5 failures per IP and user, 20 per IP, within 15 minutes. Invalid server tokens: 30 per IP within 15 minutes, then `429`.
- Passwords: PBKDF2-HMAC-SHA256 with 600,000 iterations; older hashes are upgraded on the next login. New passwords need 12+ characters, must not contain the username and must not be on a list of common passwords.
- 2FA is mandatory and cannot be switched off: until it is set up, an admin (including `root`) only sees the account page, and every permission, page, action and live API stays locked. 2FA secrets are encrypted with AES-256-GCM when `dataKey` is set; existing plaintext secrets are encrypted on startup. Keep the key safe, losing it means every admin has to set up 2FA again (`reset2fa <user>`).
- A Discord message is sent when an admin signs in from a different IP than last time.
- Cookies are `HttpOnly` and `SameSite=Lax`, plus `Secure` when the request came over HTTPS (directly or `X-Forwarded-Proto: https`).
- Form posts from other sites are rejected (`Sec-Fetch-Site` / `Origin`). Logout is a POST.
- Strict Content Security Policy: no inline scripts or styles, no external resources.
- `root` can only be reset from the console, not from the panel.
- 2FA per admin (TOTP, any authenticator app) under *Account*. Lost phone: console command `reset2fa <user>`.
- IP and device id of players inactive for `ipRetentionDays` are deleted automatically, as are IP/device targets of old bans.
- The database connection always runs in UTC, so ban end times do not shift with the server's time zone.

Run it behind a TLS-terminating reverse proxy in production. [`deploy/Caddyfile`](deploy/Caddyfile) is a ready-made config: automatic certificates, TLS 1.3 only, and hybrid post-quantum key exchange (`X25519MLKEM768`, ML-KEM per FIPS 203) with plain X25519 as fallback. Bind the backend to `127.0.0.1` (`BB_WEB_BIND`) so it is reachable only through the proxy. `X-Forwarded-For` is honored only when the direct peer is loopback, so login throttling keeps working per client behind a local proxy and cannot be bypassed from outside.

Dependabot (`.github/dependabot.yml`) proposes dependency updates weekly, CodeQL (`.github/workflows/codeql.yml`) scans every push.

Everything else (password hashes, session and server tokens, TOTP) uses symmetric primitives and hashes, which are not meaningfully weakened by quantum computers.

## Development

```bash
./mvnw test
```

`UnitTests` run without a database. `EndToEndTest` starts MySQL 9.7 in Docker (Testcontainers) and covers migration, login with 2FA, permissions, bans with templates and alts, mutes, alerts, announcements, tokens and the push channel. Without Docker it is skipped.

Layout:

```
src/main/java/org/backendbridge/
  BackendMain, AppConfig, Db           start, config, connection pool + migrations
  HttpApiServer                        all routes, one virtual thread per request
  ServerAuth, AdminAuth, LoginThrottle authentication
  LiveBus                              SSE for the admin panel and game servers
  repo/                                database access
  adminui/                             HTML of the admin pages
src/main/resources/
  admin/app.css, admin/app.js          look and behavior of the panel
  db/migration/                        Flyway migrations (V1 = schema before Flyway)
```

New schema change: add `V<n>__description.sql` to `db/migration`. Never edit a migration that has already shipped.

## License

Proprietary. All rights reserved.

## Credits

Built for admins who are tired of "it says online, but he's gone", and want a system that stays correct under real-world conditions.
