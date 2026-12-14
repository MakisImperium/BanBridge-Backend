package org.backendbridge.adminui;

import org.backendbridge.repo.AdminRepository;
import org.backendbridge.repo.ServersRepository;
import org.backendbridge.repo.UsersRepository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

import static org.backendbridge.adminui.AdminUiUtil.*;
import static org.backendbridge.adminui.Layout.*;

/**
 * Verwaltungsseiten: Login, Konto, Benutzer, Rollen, Server, Audit-Log.
 */
public final class AdminPagesAuth {

    private AdminPagesAuth() {}

    // ---------------------------------------------------------------- Login

    /** {@code err}: bad_credentials oder throttled. */
    public static String login(String serverName, Lang lang, String err) {
        String alert = switch (err == null ? "" : err) {
            case "bad_credentials" -> t(lang, "Benutzername oder Passwort stimmt nicht", "Username or password is wrong");
            case "throttled" -> t(lang, "Zu viele Fehlversuche. Bitte in 15 Minuten erneut versuchen",
                    "Too many failed attempts. Try again in 15 minutes");
            default -> "";
        };

        String body = """
            <main class="login">
              <div class="login-box">
                <div class="brand brand-lg">%s<span class="brand-text"><span class="brand-name">BackendBridge</span><span class="brand-sub">%s</span></span></div>
                <h1>%s</h1>
                %s
                <form class="stack" method="post" action="/admin/login">
                  %s
                  %s
                  <button class="btn btn-primary btn-block" type="submit">%s</button>
                </form>
                <div class="lang lang-inline" role="group" aria-label="%s">
                  <a href="/admin/lang?set=de&amp;back=/admin/login" class="%s" hreflang="de">DE</a>
                  <a href="/admin/lang?set=en&amp;back=/admin/login" class="%s" hreflang="en">EN</a>
                </div>
              </div>
            </main>
            """.formatted(
                AdminIcons.mark(),
                esc(serverName),
                esc(t(lang, "Anmelden", "Sign in")),
                alert.isBlank() ? "" : "<p class=\"alert\" role=\"alert\">" + esc(alert) + "</p>",
                field(t(lang, "Benutzername", "Username"), "<input class=\"input\" name=\"username\" autocomplete=\"username\" autofocus required>", null),
                field(t(lang, "Passwort", "Password"), "<input class=\"input\" type=\"password\" name=\"password\" autocomplete=\"current-password\" required>", null),
                esc(t(lang, "Anmelden", "Sign in")),
                esc(t(lang, "Sprache", "Language")),
                lang == Lang.DE ? "on" : "",
                lang == Lang.EN ? "on" : ""
        );
        return document(lang, t(lang, "Anmelden", "Sign in") + " · " + serverName, "is-login", body);
    }

    // ---------------------------------------------------------------- Konto

    public static String account(PageCtx ctx, String roleName, String err, String twoFactorHtml) {
        String body = "<div class=\"split\"><div class=\"split-main\">"
                + card(ctx.t("Passwort ändern", "Change password"), null, """
                    %s
                    <form class="stack form-narrow" method="post" action="/admin/account/password">
                      %s
                      %s
                      %s
                      <button class="btn btn-primary" type="submit">%s</button>
                    </form>
                    """.formatted(
                        err == null || err.isBlank() ? "" : "<p class=\"alert\" role=\"alert\">" + esc(err) + "</p>",
                        field(ctx.t("Aktuelles Passwort", "Current password"),
                                "<input class=\"input\" type=\"password\" name=\"currentPassword\" autocomplete=\"current-password\" required>", null),
                        field(ctx.t("Neues Passwort", "New password"),
                                "<input class=\"input\" type=\"password\" name=\"newPassword\" minlength=\"12\" autocomplete=\"new-password\" required>",
                                ctx.t("Mindestens 8 Zeichen", "At least 8 characters")),
                        field(ctx.t("Neues Passwort wiederholen", "Repeat new password"),
                                "<input class=\"input\" type=\"password\" name=\"newPassword2\" minlength=\"12\" autocomplete=\"new-password\" required>", null),
                        esc(ctx.t("Passwort ändern", "Change password"))))
                + twoFactorHtml
                + "</div><div class=\"split-side\">"
                + card(ctx.t("Angemeldet als", "Signed in as"), null, """
                    <div class="who who-lg"><span class="avatar avatar-lg">%s</span><span><span class="who-name">%s</span><span class="who-id">%s</span></span></div>
                    """.formatted(esc(initials(ctx.username())), esc(ctx.username()), esc(roleName)))
                + "</div></div>";
        return page(ctx, "account", ctx.t("Konto", "Account"), "", "", body);
    }

    // ---------------------------------------------------------------- Benutzer

    public static String users(PageCtx ctx, List<UsersRepository.WebUserRow> users, List<UsersRepository.RoleOption> roles,
                               List<String> usernamesNonRoot) {
        StringBuilder rows = new StringBuilder();
        for (var u : users) {
            rows.append("<tr><td><span class=\"who\"><span class=\"avatar\">").append(esc(initials(u.username()))).append("</span>")
                    .append("<span><span class=\"who-name\">").append(esc(u.username())).append("</span>")
                    .append("<span class=\"who-id mono\">#").append(u.id()).append("</span></span></span></td>")
                    .append("<td>").append(esc(u.roleName())).append(u.isProtected() ? " <span class=\"tag\">" + esc(ctx.t("Geschützt", "Protected")) + "</span>" : "")
                    .append(u.twoFactor() ? " <span class=\"tag\">2FA</span>" : "").append("</td>")
                    .append("<td><span class=\"status\">").append(u.active() ? dot("on") + esc(ctx.t("Aktiv", "Active")) : dot("off") + "<span class=\"muted\">" + esc(ctx.t("Deaktiviert", "Disabled")) + "</span>").append("</span></td></tr>");
        }

        String roleOpts = options(roles.stream().map(r -> new String[]{String.valueOf(r.id()), r.displayName()}).toList());
        String userOpts = options(usernamesNonRoot.stream().map(u -> new String[]{u, u}).toList());

        String forms = card(ctx.t("Neuer Benutzer", "New user"), null, """
                <form class="stack" method="post" action="/admin/users/create">
                  %s
                  %s
                  %s
                  <button class="btn btn-primary" type="submit">%s</button>
                </form>
                """.formatted(
                field(ctx.t("Benutzername", "Username"), "<input class=\"input\" name=\"username\" maxlength=\"64\" autocomplete=\"off\" required>", null),
                field(ctx.t("Passwort", "Password"), "<input class=\"input\" type=\"password\" name=\"password\" minlength=\"12\" autocomplete=\"new-password\" required>",
                        ctx.t("Mindestens 8 Zeichen", "At least 8 characters")),
                field(ctx.t("Rolle", "Role"), "<select class=\"input\" name=\"roleId\" required>" + roleOpts + "</select>", null),
                esc(ctx.t("Benutzer anlegen", "Create user"))))
                + card(ctx.t("Benutzer ändern", "Change user"), esc(ctx.t("root ist ausgenommen", "root is excluded")), """
                <form class="stack" method="post" action="/admin/users/role/set">
                  %s
                  %s
                  <button class="btn" type="submit">%s</button>
                </form>
                <hr>
                <form class="stack" method="post" action="/admin/users/reset" data-confirm="%s">
                  %s
                  %s
                  <button class="btn btn-danger" type="submit">%s</button>
                </form>
                """.formatted(
                field(ctx.t("Benutzer", "User"), "<select class=\"input\" name=\"username\" required>" + userOpts + "</select>", null),
                field(ctx.t("Neue Rolle", "New role"), "<select class=\"input\" name=\"roleId\" required>" + roleOpts + "</select>", null),
                esc(ctx.t("Rolle setzen", "Set role")),
                esc(ctx.t("Passwort zurücksetzen? Der Benutzer wird überall abgemeldet.", "Reset password? The user is signed out everywhere.")),
                field(ctx.t("Benutzer", "User"), "<select class=\"input\" name=\"username\" required>" + userOpts + "</select>", null),
                field(ctx.t("Neues Passwort", "New password"), "<input class=\"input\" type=\"password\" name=\"password\" minlength=\"12\" autocomplete=\"new-password\" required>", null),
                esc(ctx.t("Passwort zurücksetzen", "Reset password"))));

        String table = table(ctx.lang(), ctx.t("Web-Benutzer", "Web users"), null, null, rows.toString(), ctx.t("Keine Benutzer", "No users"),
                ctx.t("Benutzer", "User"), ctx.t("Rolle", "Role"), "Status");

        String body = "<div class=\"split\"><div class=\"split-main\">" + table + "</div><div class=\"split-side\">" + forms + "</div></div>";
        return page(ctx, "users", ctx.t("Benutzer", "Users"),
                esc(ctx.t("Zugänge zum Admin-Panel und ihre Rollen", "Admin panel accounts and their roles")), "", body);
    }

    private static String options(List<String[]> valueAndLabel) {
        if (valueAndLabel.isEmpty()) return "<option value=\"\" disabled selected>–</option>";
        StringBuilder sb = new StringBuilder();
        for (String[] o : valueAndLabel) sb.append("<option value=\"").append(esc(o[0])).append("\">").append(esc(o[1])).append("</option>");
        return sb.toString();
    }

    // ---------------------------------------------------------------- Rollen

    public static String roles(PageCtx ctx, List<AdminRepository.WebRole> roles, List<AdminRepository.WebPerm> perms,
                               Map<Long, Map<String, Boolean>> rolePerms) {
        String create = card(ctx.t("Neue Rolle", "New role"), esc(ctx.t("Startet ohne Rechte", "Starts without permissions")), """
            <form class="inline-form" method="post" action="/admin/roles/create">
              %s
              %s
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Schlüssel", "Key"), "<input class=\"input\" name=\"roleKey\" maxlength=\"64\" pattern=\"[a-z0-9_-]+\" placeholder=\"moderator\" required>", null),
                field(ctx.t("Anzeigename", "Display name"), "<input class=\"input\" name=\"displayName\" maxlength=\"64\" placeholder=\"Moderator\" required>", null),
                esc(ctx.t("Rolle anlegen", "Create role"))));

        StringBuilder head = new StringBuilder("<th scope=\"col\">" + esc(ctx.t("Recht", "Permission")) + "</th>");
        for (var r : roles) head.append("<th scope=\"col\" class=\"center\">").append(esc(r.displayName())).append("</th>");

        StringBuilder rows = new StringBuilder();
        for (var p : perms) {
            rows.append("<tr><th scope=\"row\"><span class=\"perm-key mono\">").append(esc(p.permKey())).append("</span>")
                    .append("<span class=\"perm-desc\">").append(esc(p.description())).append("</span></th>");
            for (var r : roles) {
                boolean on = Boolean.TRUE.equals(rolePerms.getOrDefault(r.id(), Map.of()).get(p.permKey()));
                rows.append("<td class=\"center\"><input class=\"switch\" type=\"checkbox\" data-role-id=\"").append(r.id())
                        .append("\" data-perm-key=\"").append(esc(p.permKey())).append('"').append(on ? " checked" : "")
                        .append(" aria-label=\"").append(esc(r.displayName() + ": " + p.permKey())).append("\"></td>");
            }
            rows.append("</tr>");
        }

        String matrix = """
            <section class="card card-table">
              <div class="card-head"><h2>%s</h2><div class="card-meta">%s</div></div>
              <div class="table-wrap"><table class="matrix"><thead><tr>%s</tr></thead><tbody>%s</tbody></table></div>
            </section>
            """.formatted(esc(ctx.t("Rechte", "Permissions")), esc(ctx.t("Änderungen werden sofort gespeichert", "Changes are saved instantly")), head, rows);

        return page(ctx, "roles", ctx.t("Rollen", "Roles"),
                esc(ctx.t("Admin hat standardmäßig alle Rechte", "Admin has every permission by default")), "", matrix + create);
    }

    // ---------------------------------------------------------------- Server

    /** {@code newToken}: frisch erzeugtes Token, wird genau einmal angezeigt. */
    public static String servers(PageCtx ctx, List<ServersRepository.ServerRow> servers, Map<String, Integer> pushConnections,
                                 String newTokenFor, String newToken, boolean sharedTokenActive, String alertsHtml) {
        StringBuilder out = new StringBuilder(alertsHtml);

        if (newToken != null) {
            out.append(card(ctx.t("Neues Token für ", "New token for ") + newTokenFor, null, """
                <p>%s</p>
                <div class="secret"><code class="mono">%s</code><button class="btn" type="button" data-copy="%s">%s<span>%s</span></button></div>
                """.formatted(
                    esc(ctx.t("Jetzt kopieren und im Plugin als Bearer-Token eintragen. Es wird nicht noch einmal angezeigt.",
                            "Copy it now and set it as bearer token in the plugin. It will not be shown again.")),
                    esc(newToken), esc(newToken), AdminIcons.copy(), esc(ctx.t("Kopieren", "Copy"))), "card-key"));
        }

        StringBuilder rows = new StringBuilder();
        long now = System.currentTimeMillis();
        for (var s : servers) {
            boolean fresh = s.lastSeenAt() != null && now - s.lastSeenAt().getTime() < 90_000;
            int push = pushConnections.getOrDefault(s.serverKey(), 0);
            String token = switch (s.tokenState()) {
                case OWN -> "<span class=\"tag\">" + esc(ctx.t("Eigenes Token", "Own token")) + "</span>";
                case LEGACY_PLAIN -> "<span class=\"tag tag-warn\">" + esc(ctx.t("Klartext, bitte erneuern", "Plain text, please rotate")) + "</span>";
                case REVOKED -> "<span class=\"tag\">" + esc(ctx.t("Gesperrt", "Revoked")) + "</span>";
            };
            String key = esc(s.serverKey());
            rows.append("<tr>")
                    .append("<td><span class=\"status\">").append(dot(fresh ? "on" : "off")).append("<span class=\"mono\">").append(key).append("</span></span></td>")
                    .append("<td>").append(token).append("</td>")
                    .append("<td class=\"num\">").append(s.playersOnline()).append("</td>")
                    .append("<td>").append(push > 0 ? esc(ctx.t("Verbunden", "Connected")) : "<span class=\"muted\">" + esc(ctx.t("Polling", "Polling")) + "</span>").append("</td>")
                    .append("<td data-sort=\"").append(esc(iso(s.lastSeenAt()))).append("\">").append(time(iso(s.lastSeenAt()), true)).append("</td>")
                    .append("<td class=\"actions\">")
                    .append("<form method=\"post\" action=\"/admin/servers/rotate\" data-confirm=\"").append(esc(ctx.t("Neues Token erzeugen? Das alte gilt sofort nicht mehr.", "Create a new token? The old one stops working right away."))).append("\">")
                    .append("<input type=\"hidden\" name=\"serverKey\" value=\"").append(key).append("\"><button class=\"btn btn-sm\" type=\"submit\">").append(AdminIcons.key()).append("<span>").append(esc(ctx.t("Neues Token", "New token"))).append("</span></button></form>");
            if (s.tokenState() != ServersRepository.TokenState.REVOKED) {
                rows.append("<form method=\"post\" action=\"/admin/servers/revoke\" data-confirm=\"").append(esc(ctx.t("Token sperren? Der Server kann sich dann nur noch mit dem gemeinsamen Token anmelden.", "Revoke token? The server can then only use the shared token."))).append("\">")
                        .append("<input type=\"hidden\" name=\"serverKey\" value=\"").append(key).append("\"><button class=\"btn btn-sm btn-ghost\" type=\"submit\">").append(esc(ctx.t("Sperren", "Revoke"))).append("</button></form>");
            }
            if (ctx.can("server.commands")) {
                rows.append(commandButton(key, "REFRESH_BANS", ctx.t("Bans neu laden", "Reload bans"), null))
                        .append(commandButton(key, "SHUTDOWN", ctx.t("Neu starten", "Restart"),
                                ctx.t("Server " + s.serverKey() + " wirklich neu starten? Alle Spieler werden getrennt.",
                                        "Really restart " + s.serverKey() + "? Every player gets disconnected.")));
            }
            rows.append("</td></tr>");
        }

        out.append(table(ctx.lang(), ctx.t("Spielserver", "Game servers"), null, null, rows.toString(),
                ctx.t("Noch keine Server", "No servers yet"),
                "Server", "Token", ctx.t("#Online", "#Online"), "Push", ctx.t("Zuletzt gesehen", "Last seen"), ctx.t("Aktionen", "Actions")));

        out.append(card(ctx.t("Server anlegen", "Add server"), null, """
            <form class="inline-form" method="post" action="/admin/servers/create">
              %s
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Server-Schlüssel", "Server key"),
                        "<input class=\"input\" name=\"serverKey\" maxlength=\"64\" pattern=\"[a-z0-9][a-z0-9_\\-]{1,63}\" placeholder=\"citybuild-1\" required>",
                        ctx.t("Wie im Plugin als serverKey eingetragen", "As configured as serverKey in the plugin")),
                esc(ctx.t("Anlegen und Token erzeugen", "Create and issue token")))));

        String sub = esc(sharedTokenActive
                ? ctx.t("Das gemeinsame Token aus backend.yml ist noch aktiv. Sobald alle Server ein eigenes Token haben, kann es raus.",
                "The shared token from backend.yml is still active. Remove it once every server has its own token.")
                : ctx.t("Jeder Server meldet sich mit seinem eigenen Token an", "Every server signs in with its own token"));
        return page(ctx, "servers", ctx.t("Server", "Servers"), sub, "", out.toString());
    }

    private static String commandButton(String key, String cmd, String label, String confirm) {
        return "<form method=\"post\" action=\"/admin/servers/command\"" + (confirm == null ? "" : " data-confirm=\"" + esc(confirm) + "\"") + ">"
                + "<input type=\"hidden\" name=\"serverKey\" value=\"" + key + "\"><input type=\"hidden\" name=\"cmd\" value=\"" + cmd + "\">"
                + "<button class=\"btn btn-sm btn-ghost\" type=\"submit\">" + esc(label) + "</button></form>";
    }

    private static String iso(Timestamp ts) {
        return ts == null ? "" : ts.toInstant().toString();
    }

    // ---------------------------------------------------------------- Audit

    public static String audit(PageCtx ctx, String actor, String action, String q, int limit, String rowsHtml, int resultCount) {
        String filters = """
            <form class="filters" method="get" action="/admin/audit">
              %s
              %s
              %s
              %s
              <button class="btn" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Akteur", "Actor"), "<input class=\"input\" name=\"actor\" value=\"" + esc(actor) + "\">", null),
                field(ctx.t("Aktion", "Action"), "<input class=\"input\" name=\"action\" value=\"" + esc(action) + "\" placeholder=\"players.ban\">", null),
                field(ctx.t("Details enthalten", "Details contain"), "<input class=\"input\" name=\"q\" value=\"" + esc(q) + "\">", null),
                field(ctx.t("Anzahl", "Limit"), limitSelect(limit), null),
                esc(ctx.t("Filtern", "Filter")));

        String table = table(ctx.lang(), ctx.t("Einträge", "Entries"), "audit", "/admin/api/live/audit", rowsHtml,
                ctx.t("Keine Einträge für diesen Filter", "No entries for this filter"),
                ctx.t("Zeit", "Time"), ctx.t("Akteur", "Actor"), ctx.t("Aktion", "Action"), "Details");

        String sub = "<span data-stat=\"resultCount\">" + esc(num(ctx.lang(), resultCount)) + "</span> "
                + esc(ctx.t("Einträge, neueste zuerst", "entries, newest first"));
        return page(ctx, "audit", ctx.t("Audit-Log", "Audit log"), sub, "", card(null, null, filters) + table);
    }

    private static String limitSelect(int limit) {
        StringBuilder sb = new StringBuilder("<select class=\"input\" name=\"limit\">");
        for (int v : new int[]{100, 500, 1000, 2000}) {
            sb.append("<option value=\"").append(v).append('"').append(v == limit ? " selected" : "").append('>').append(v).append("</option>");
        }
        return sb.append("</select>").toString();
    }

    public static String auditRow(String createdAtIso, String actorUsername, String actionKey, String details) {
        return """
            <tr>
              <td data-sort="%s">%s</td>
              <td>%s</td>
              <td><span class="tag mono">%s</span></td>
              <td class="wrap">%s</td>
            </tr>
            """.formatted(esc(createdAtIso), time(createdAtIso, false), esc(actorUsername == null ? "–" : actorUsername), esc(actionKey), esc(details));
    }
}
