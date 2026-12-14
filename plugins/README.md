# Helmvard game-server plugins

One shared core, one folder and one jar per server software. All jars talk to the same Helmvard panel with the same `config.yml`.

| Server software | Folder | Jar | Java | Install to |
|---|---|---|---|---|
| Nukkit (CloudburstMC) | [`nukkit`](nukkit) | `Helmvard-Nukkit.jar` | 17 | `plugins/` |
| PowerNukkitX 3.x | [`pnx`](pnx) | `Helmvard-PNX.jar` | 25 | `plugins/` |
| Spigot | [`spigot`](spigot) | `Helmvard-Spigot.jar` | 17 | `plugins/` |
| Paper | [`paper`](paper) | `Helmvard-Paper.jar` | 17 | `plugins/` |
| Geyser (standalone or plugin) | [`geyser`](geyser) | `Helmvard-Geyser.jar` | 21 | `extensions/` |

## Feature matrix

| Feature | Nukkit | PNX | Spigot | Paper | Geyser |
|---|:-:|:-:|:-:|:-:|:-:|
| Ban sync and enforcement at login (ID, IP) | yes | yes | yes | yes | yes |
| Ban by device id | yes | yes | – | – | – |
| Kick online players when banned | yes | yes | yes | yes | – |
| Mutes | yes | yes | yes | yes | – |
| Presence, playtime, kills/deaths | yes | yes | yes | yes | presence, playtime |
| Metrics (RAM, CPU, network, TPS) | yes | yes | yes, TPS measured by the plugin | yes | no TPS |
| Panel commands: message, broadcast, warn | yes | yes | yes | yes | yes |
| Panel commands: kick, mute, shutdown | yes | yes | yes | yes | – |
| Plugin control and blocked commands | yes | yes | yes | yes | – |

The Geyser API cannot disconnect a running session and has no chat or plugin hooks. Run the Spigot or Paper plugin on the Java server behind Geyser for the full feature set; the Geyser extension then adds early login checks for Bedrock players.

## Player identity

- **Bedrock** players are identified by their **XUID**, on Nukkit, PNX and Geyser directly, on Spigot and Paper through [Floodgate](https://geysermc.org/wiki/floodgate/) (optional soft dependency). The same person is therefore one player in the panel, no matter which server they join.
- **Java** players are identified by their **UUID** (`069a79f4-44e9-4726-a5be-e5b0a8bd5d8b`).

## Configuration

Every jar writes the same `config.yml` into its data folder (`plugins/Helmvard/` or `extensions/helmvard/`) on first start:

```yaml
api:
  baseUrl: "http://127.0.0.1:8080"
  serverKey: "survival-1"
  serverToken: "<SERVER_TOKEN_PLACEHOLDER>"
```

Server key and token come from *Servers* in the panel. All other settings (poll intervals, retries, ban cache file) are documented in [`core/src/main/resources/helmvard-default-config.yml`](core/src/main/resources/helmvard-default-config.yml).

## Building

```bash
./mvnw clean package                         # panel and all plugins
./mvnw -pl plugins/paper -am clean package   # one plugin, -am builds the shared core too
```

Jars land in `plugins/<software>/target/Helmvard-<Software>.jar`.

## Layout

```
plugins/
├── core/     platform-neutral logic: HelmvardCore, Platform, backend client, ban cache, stats
├── bukkit/   shared Bukkit layer for Spigot and Paper (Floodgate lookup, events)
├── nukkit/   Nukkit adapter
├── pnx/      PowerNukkitX adapter
├── spigot/   Spigot adapter
├── paper/    Paper adapter (Adventure texts, AsyncChatEvent)
└── geyser/   Geyser extension
```

A new platform only needs a class that implements `org.helmvard.plugin.core.Platform` and forwards its events to `HelmvardCore`.
