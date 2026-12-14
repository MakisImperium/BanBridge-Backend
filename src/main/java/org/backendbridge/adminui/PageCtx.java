package org.backendbridge.adminui;

import java.util.Map;
import java.util.Set;

/**
 * Was jede Admin-Seite über die Anfrage wissen muss.
 *
 * @param badges Zähler in der Navigation, z. B. offene Einsprüche ("appeals") oder Warnungen ("servers")
 */
public record PageCtx(String serverName, Lang lang, String username, Set<String> perms, Map<String, Integer> badges) {

    public PageCtx(String serverName, Lang lang, String username, Set<String> perms) {
        this(serverName, lang, username, perms, Map.of());
    }

    public boolean can(String perm) {
        return perms != null && perms.contains(perm);
    }

    public String t(String de, String en) {
        return AdminUiUtil.t(lang, de, en);
    }

    public int badge(String key) {
        return badges == null ? 0 : badges.getOrDefault(key, 0);
    }
}
