# Helmvard for Spigot

Connects a Spigot server to the Helmvard panel: bans (UUID or XUID, IP), mutes, presence, stats, metrics, panel commands and plugin control.

- **Jar:** `Helmvard-Spigot.jar` → `plugins/`
- **Requires:** Spigot 1.20 or newer (built against spigot-api 26.4)
- **Optional:** Floodgate, so Bedrock players joining through Geyser keep their XUID
- **Config:** `plugins/Helmvard/config.yml`, see [plugins overview](../README.md#configuration)
- **Build:** `./mvnw -pl plugins/spigot -am clean package`

Spigot has no TPS API, so the plugin measures it itself: every 20 ticks it times how long they took and averages over the last minute, like Paper's 1-minute value. Feature matrix and player identity: [plugins overview](../README.md).
