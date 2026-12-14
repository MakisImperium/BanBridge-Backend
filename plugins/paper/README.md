# Helmvard for Paper

Connects a Paper server to the Helmvard panel: bans (UUID or XUID, IP), mutes, presence, stats, metrics including TPS, panel commands and plugin control. Uses Adventure components for kicks, messages and titles and Paper's `AsyncChatEvent` for mutes.

- **Jar:** `Helmvard-Paper.jar` → `plugins/`
- **Requires:** Paper 1.20 or newer (built against paper-api 26.4)
- **Optional:** Floodgate, so Bedrock players joining through Geyser keep their XUID
- **Config:** `plugins/Helmvard/config.yml`, see [plugins overview](../README.md#configuration)
- **Build:** `./mvnw -pl plugins/paper -am clean package`

Feature matrix and player identity: [plugins overview](../README.md).
