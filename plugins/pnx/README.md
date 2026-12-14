# Helmvard for PowerNukkitX

Connects a PowerNukkitX 3.x server to the Helmvard panel: bans (XUID, IP, device), mutes, presence, stats, metrics, panel commands and plugin control.

- **Jar:** `Helmvard-PNX.jar` → `plugins/`
- **Requires:** PowerNukkitX with API 3.0.x, Java 25, started with `--add-opens java.base/java.lang=ALL-UNNAMED` (part of the official PNX start command and Docker image; without it no plugin can register event listeners)
- **Config:** `plugins/Helmvard/config.yml`, see [plugins overview](../README.md#configuration)
- **Build:** `./mvnw -pl plugins/pnx -am clean package`

Feature matrix and player identity: [plugins overview](../README.md).
