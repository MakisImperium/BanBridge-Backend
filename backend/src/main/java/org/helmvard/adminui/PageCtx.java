package org.helmvard.adminui;

import java.util.Map;
import java.util.Set;

/**
 * Was jede Admin-Seite über die Anfrage wissen muss.
 *
 * @param badges Zähler in der Navigation, z. B. offene Warnungen ("servers")
 */
/**
 * @param avatarVersion Profilbild des angemeldeten Benutzers, 0 = Initialen
 * @param showTour      Einführung beim ersten Login einblenden
 */
public record PageCtx(String serverName, Lang lang, String username, Set<String> perms, Map<String, Integer> badges,
                      int avatarVersion, boolean showTour) {

    public PageCtx(String serverName, Lang lang, String username, Set<String> perms) {
        this(serverName, lang, username, perms, Map.of());
    }

    public PageCtx(String serverName, Lang lang, String username, Set<String> perms, Map<String, Integer> badges) {
        this(serverName, lang, username, perms, badges, 0, false);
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
