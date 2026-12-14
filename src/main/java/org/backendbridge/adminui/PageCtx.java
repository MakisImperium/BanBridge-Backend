package org.backendbridge.adminui;

import java.util.Set;

/**
 * Was jede Admin-Seite über die Anfrage wissen muss.
 */
public record PageCtx(String serverName, Lang lang, String username, Set<String> perms) {

    public boolean can(String perm) {
        return perms != null && perms.contains(perm);
    }

    public String t(String de, String en) {
        return AdminUiUtil.t(lang, de, en);
    }
}
