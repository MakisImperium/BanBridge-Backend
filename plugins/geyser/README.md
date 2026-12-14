# Helmvard for Geyser

A Geyser extension that checks Bedrock players before they reach the Java server.

- **Jar:** `Helmvard-Geyser.jar` → Geyser's `extensions/` folder
- **Requires:** Geyser with API 2.12, Java 21
- **Config:** `extensions/helmvard/config.yml`, see [plugins overview](../README.md#configuration)
- **Build:** `./mvnw -pl plugins/geyser -am clean package`

## What it does

- Refuses banned Bedrock players at login (by XUID, with the ban reason) and drops connections from banned IPs before a session exists
- Reports presence and playtime of Bedrock players, plus RAM, CPU and network metrics
- Delivers panel messages, broadcasts and warnings

## Limits

The Geyser API cannot disconnect a running session and has no chat or plugin hooks. Kicks, mutes, shutdown, blocked commands and plugin control are not available here; install the [Spigot](../spigot) or [Paper](../paper) plugin on the Java server for those. Use a separate `serverKey` for the extension.
