package org.helmvard.plugin.core;

/**
 * Ein Spieler, wie der Kern ihn sieht.
 *
 * @param id     Bedrock-XUID (nur Ziffern) oder Java-UUID ({@code UUID.toString()}); null = nicht verwaltbar
 * @param handle plattformeigenes Spielerobjekt, nur für den Adapter
 */
public record PlayerRef(String id, String name, String ip, String hwid, String world, Object handle) {}
