package org.helmvard.adminui;

import org.helmvard.repo.UsersRepository.RoleOption;
import org.helmvard.repo.UsersRepository.TeamMember;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.helmvard.adminui.AdminUiUtil.*;
import static org.helmvard.adminui.Layout.*;

/**
 * Teamverzeichnis, Profile, Benutzerverwaltung und Einstellungen.
 */
public final class AdminPagesTeam {

    private AdminPagesTeam() {}

    /** Als "online" gilt, wer in den letzten 3 Minuten im Panel aktiv war (last_seen wird minütlich geschrieben). */
    public static boolean isOnline(TeamMember m) {
        if (m.lastSeenIso() == null) return false;
        return Duration.between(Instant.parse(m.lastSeenIso()), Instant.now()).toMinutes() < 3;
    }

    private static String presence(PageCtx ctx, TeamMember m) {
        if (!m.active()) return "<span class=\"status\">" + dot("off") + "<span class=\"muted\">" + esc(ctx.t("Gesperrt", "Disabled")) + "</span></span>";
        if (isOnline(m)) return "<span class=\"status\">" + dot("on") + "<span>" + esc(ctx.t("Online", "Online")) + "</span></span>";
        if (m.lastSeenIso() == null) return "<span class=\"muted\">" + esc(ctx.t("Noch nie angemeldet", "Never signed in")) + "</span>";
        return "<span class=\"muted\">" + esc(ctx.t("Zuletzt ", "Last seen ")) + "</span>" + time(m.lastSeenIso(), true);
    }

    private static String roleTag(TeamMember m) {
        return "<span class=\"tag role-tag role-" + esc(m.roleKey()) + "\">" + esc(m.roleName()) + "</span>";
    }

    private static String profileHref(String username) {
        return "/admin/profile?u=" + urlEncode(username);
    }

    // ================================================================ Teamverzeichnis

    public static String directory(PageCtx ctx, List<TeamMember> members, String moderationHtml) {
        long online = members.stream().filter(m -> m.active() && isOnline(m)).count();
        StringBuilder grid = new StringBuilder("<div class=\"member-grid\">");
        for (TeamMember m : members) {
            if (!m.active()) continue;
            grid.append("<a class=\"member-card\" href=\"").append(esc(profileHref(m.username()))).append("\">")
                    .append("<span class=\"member-avatar").append(isOnline(m) ? " is-online" : "").append("\">")
                    .append(avatar(m.username(), m.label(), m.avatarVersion(), "avatar-lg")).append("</span>")
                    .append("<span class=\"member-name\">").append(esc(m.label())).append("</span>")
                    .append("<span class=\"member-user mono\">@").append(esc(m.username())).append("</span>")
                    .append(roleTag(m))
                    .append("<span class=\"member-seen\">").append(presence(ctx, m)).append("</span></a>");
        }
        grid.append("</div>");
        String sub = esc(online + ctx.t(" gerade online · ", " online now · ") + members.stream().filter(TeamMember::active).count()
                + ctx.t(" Mitglieder", " members"));
        return page(ctx, "team", ctx.t("Team", "Team"), sub, "",
                "<div class=\"stack\">" + card(null, null, grid.toString()) + moderationHtml + "</div>");
    }

    // ================================================================ Profil

    public static String profile(PageCtx ctx, TeamMember m, boolean self, String activityHtml) {
        StringBuilder actions = new StringBuilder();
        if (self) {
            actions.append("<a class=\"btn\" href=\"/admin/account\">").append(esc(ctx.t("Profil bearbeiten", "Edit profile"))).append("</a>");
        } else if (ctx.can("chat.use")) {
            actions.append("<a class=\"btn btn-primary\" href=\"/admin/chat?dm=").append(esc(urlEncode(m.username()))).append("\">")
                    .append(AdminIcons.message()).append("<span>").append(esc(ctx.t("Nachricht", "Message"))).append("</span></a>");
        }
        if (ctx.can("users.manage") && !self) {
            actions.append("<a class=\"btn\" href=\"/admin/users/edit?u=").append(esc(urlEncode(m.username()))).append("\">")
                    .append(esc(ctx.t("Verwalten", "Manage"))).append("</a>");
        }

        String head = """
            <section class="card profile-head">
              <span class="member-avatar%s">%s</span>
              <div class="profile-main">
                <h2 class="profile-name">%s</h2>
                <div class="profile-meta"><span class="mono">@%s</span>%s%s</div>
                <div class="profile-meta">%s</div>
                %s
              </div>
              <div class="profile-actions">%s</div>
            </section>
            """.formatted(
                isOnline(m) && m.active() ? " is-online" : "",
                avatar(m.username(), m.label(), m.avatarVersion(), "avatar-xl"),
                esc(m.label()), esc(m.username()), roleTag(m),
                m.twoFactor() ? "<span class=\"tag\">2FA</span>" : "",
                presence(ctx, m),
                m.bio() == null ? "" : "<p class=\"profile-bio\">" + esc(m.bio()) + "</p>",
                actions);

        String facts = card(ctx.t("Über", "About"), null, """
            <dl class="facts">
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
            </dl>
            """.formatted(
                esc(ctx.t("Rang", "Rank")), esc(m.roleName()),
                esc(ctx.t("Zuletzt online", "Last online")), m.lastSeenIso() == null ? esc("–") : time(m.lastSeenIso(), false),
                esc(ctx.t("Im Team seit", "Member since")), time(m.createdIso(), false)));

        return page(ctx, "team", m.label(), "", "<a class=\"btn btn-ghost\" href=\"/admin/team\">" + AdminIcons.back()
                + "<span>" + esc(ctx.t("Team", "Team")) + "</span></a>", "<div class=\"stack\">" + head + facts + activityHtml + "</div>");
    }

    // ================================================================ Konto (eigenes Profil)

    public static String profileEditor(PageCtx ctx, TeamMember me) {
        return card(ctx.t("Profil", "Profile"), "<a href=\"" + esc(profileHref(me.username())) + "\">" + esc(ctx.t("Ansehen", "View")) + "</a>", """
            <div class="avatar-edit">
              <span class="member-avatar">%s</span>
              <div class="stack">
                <label class="btn">%s<span>%s</span><input type="file" accept="image/png,image/jpeg,image/gif" data-avatar-input hidden></label>
                <span class="field-hint">%s</span>
                %s
              </div>
            </div>
            <form class="stack form-narrow" method="post" action="/admin/account/profile">
              %s
              %s
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                avatar(me.username(), me.label(), me.avatarVersion(), "avatar-xl"),
                AdminIcons.upload(), esc(ctx.t("Bild hochladen", "Upload picture")),
                esc(ctx.t("PNG, JPG oder GIF bis 5 MB. Wird quadratisch zugeschnitten.", "PNG, JPG or GIF up to 5 MB. Cropped to a square.")),
                me.avatarVersion() > 0 ? "<form method=\"post\" action=\"/admin/account/avatar/remove\"><button class=\"btn btn-ghost btn-sm\" type=\"submit\">"
                        + esc(ctx.t("Bild entfernen", "Remove picture")) + "</button></form>" : "",
                field(ctx.t("Anzeigename", "Display name"), "<input class=\"input\" name=\"displayName\" maxlength=\"64\" value=\""
                        + esc(me.displayName() == null ? "" : me.displayName()) + "\" placeholder=\"" + esc(me.username()) + "\">", null),
                field(ctx.t("Über mich", "About me"), "<textarea class=\"input\" name=\"bio\" maxlength=\"280\" rows=\"3\">"
                        + esc(me.bio() == null ? "" : me.bio()) + "</textarea>", ctx.t("Bis 280 Zeichen, sieht das ganze Team", "Up to 280 characters, visible to the whole team")),
                esc(ctx.t("Speichern", "Save"))));
    }

    // ================================================================ Benutzerverwaltung

    /** {@code createdUser}/{@code createdPassword}: frisch angelegtes Konto, Startpasswort wird genau einmal gezeigt. */
    public static String users(PageCtx ctx, List<TeamMember> members, List<RoleOption> roles, String createdUser, String createdPassword) {
        StringBuilder rows = new StringBuilder();
        for (TeamMember m : members) {
            rows.append("<tr><td><a class=\"who\" href=\"").append(esc(profileHref(m.username()))).append("\">")
                    .append(avatar(m.username(), m.label(), m.avatarVersion(), ""))
                    .append("<span><span class=\"who-name\">").append(esc(m.label())).append("</span>")
                    .append("<span class=\"who-id mono\">@").append(esc(m.username())).append("</span></span></a></td>")
                    .append("<td>").append(roleTag(m)).append(m.isProtected() ? " <span class=\"tag\">" + esc(ctx.t("Geschützt", "Protected")) + "</span>" : "").append("</td>")
                    .append("<td data-sort=\"").append(esc(m.lastSeenIso() == null ? "" : m.lastSeenIso())).append("\">").append(presence(ctx, m)).append("</td>")
                    .append("<td>").append(m.twoFactor() ? "<span class=\"tag\">2FA</span>" : "<span class=\"tag tag-warn\">" + esc(ctx.t("Ohne 2FA", "No 2FA")) + "</span>")
                    .append(m.mustChangePassword() ? " <span class=\"tag\">" + esc(ctx.t("Startpasswort", "Starter password")) + "</span>" : "").append("</td>")
                    .append("<td class=\"actions\">").append(m.isProtected() ? "" : "<a class=\"btn btn-sm\" href=\"/admin/users/edit?u=" + esc(urlEncode(m.username())) + "\">"
                            + esc(ctx.t("Bearbeiten", "Edit")) + "</a>").append("</td></tr>");
        }

        StringBuilder out = new StringBuilder();
        if (createdPassword != null) out.append(secretCard(ctx, ctx.t("Konto angelegt: ", "Account created: ") + createdUser, createdPassword));

        String invite = card(ctx.t("Teammitglied hinzufügen", "Add team member"), null, """
            <form class="stack" method="post" action="/admin/users/create">
              %s
              %s
              %s
              %s
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Benutzername", "Username"), "<input class=\"input\" name=\"username\" maxlength=\"64\" pattern=\"[A-Za-z0-9._\\-]{3,64}\" autocomplete=\"off\" required>",
                        ctx.t("3 bis 64 Zeichen: Buchstaben, Ziffern, Punkt, Strich", "3 to 64 characters: letters, digits, dot, dash")),
                field(ctx.t("Anzeigename", "Display name"), "<input class=\"input\" name=\"displayName\" maxlength=\"64\" autocomplete=\"off\">", ctx.t("Optional", "Optional")),
                field(ctx.t("Rolle", "Role"), roleSelect(roles, -1), null),
                field(ctx.t("Passwort", "Password"), "<input class=\"input\" type=\"password\" name=\"password\" minlength=\"12\" autocomplete=\"new-password\">",
                        ctx.t("Leer lassen: Startpasswort wird erzeugt und muss beim ersten Login geändert werden",
                                "Leave empty: a starter password is generated and must be changed at first sign-in")),
                esc(ctx.t("Hinzufügen", "Add"))));

        out.append("<div class=\"split\"><div class=\"split-main\">")
                .append(table(ctx.lang(), ctx.t("Teammitglieder", "Team members"), null, null, rows.toString(), ctx.t("Keine Benutzer", "No users"),
                        ctx.t("Mitglied", "Member"), ctx.t("Rolle", "Role"), ctx.t("Zuletzt online", "Last online"), ctx.t("Sicherheit", "Security"), ""))
                .append("</div><div class=\"split-side\">").append(invite).append("</div></div>");
        return page(ctx, "users", ctx.t("Benutzer", "Users"),
                esc(ctx.t("Zugänge zum Panel, Rollen und Sicherheit", "Panel accounts, roles and security")),
                "<a class=\"btn\" href=\"/admin/roles\">" + esc(ctx.t("Rollen und Rechte", "Roles and permissions")) + "</a>", out.toString());
    }

    public static String editUser(PageCtx ctx, TeamMember m, List<RoleOption> roles, String newPassword) {
        String u = esc(m.username());
        StringBuilder out = new StringBuilder();
        if (newPassword != null) out.append(secretCard(ctx, ctx.t("Neues Startpasswort für ", "New starter password for ") + m.username(), newPassword));

        String general = card(ctx.t("Konto", "Account"), null, """
            <form class="stack form-narrow" method="post" action="/admin/users/update">
              <input type="hidden" name="username" value="%s">
              %s
              %s
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(u,
                field(ctx.t("Anzeigename", "Display name"), "<input class=\"input\" name=\"displayName\" maxlength=\"64\" value=\"" + esc(m.displayName() == null ? "" : m.displayName()) + "\">", null),
                field(ctx.t("Rolle", "Role"), roleSelect(roles, m.roleId()), ctx.t("Rechte je Rolle legst du unter Rollen fest", "Set permissions per role under Roles")),
                esc(ctx.t("Speichern", "Save"))));

        String security = card(ctx.t("Sicherheit", "Security"), null, """
            <div class="action-list">
              %s
              %s
              %s
              %s
            </div>
            """.formatted(
                action(ctx, "/admin/users/reset", u, ctx.t("Passwort zurücksetzen", "Reset password"),
                        ctx.t("Erzeugt ein Startpasswort und meldet überall ab.", "Creates a starter password and signs out everywhere."),
                        ctx.t("Passwort von " + m.username() + " zurücksetzen?", "Reset password of " + m.username() + "?"), false),
                m.twoFactor() ? action(ctx, "/admin/users/reset2fa", u, ctx.t("2FA zurücksetzen", "Reset 2FA"),
                        ctx.t("Für ein verlorenes Handy. Beim nächsten Login wird 2FA neu eingerichtet.", "For a lost phone. 2FA is set up again at next sign-in."),
                        ctx.t("2FA von " + m.username() + " zurücksetzen?", "Reset 2FA of " + m.username() + "?"), false) : "",
                action(ctx, "/admin/users/signout", u, ctx.t("Überall abmelden", "Sign out everywhere"),
                        ctx.t("Beendet alle Sitzungen dieses Kontos.", "Ends every session of this account."), null, false),
                m.active()
                        ? action(ctx, "/admin/users/disable", u, ctx.t("Konto sperren", "Disable account"),
                        ctx.t("Sofort kein Zugang mehr. Lässt sich jederzeit rückgängig machen.", "No access right away. Can be undone any time."),
                        ctx.t(m.username() + " sperren?", "Disable " + m.username() + "?"), true)
                        : action(ctx, "/admin/users/enable", u, ctx.t("Konto entsperren", "Enable account"),
                        ctx.t("Zugang wieder erlauben.", "Allow access again."), null, false)));

        out.append("<div class=\"split\"><div class=\"split-main\">").append(general).append(security)
                .append("</div><div class=\"split-side\">").append(card(null, null, "<div class=\"who who-lg\">"
                        + avatar(m.username(), m.label(), m.avatarVersion(), "avatar-lg") + "<span><span class=\"who-name\">" + esc(m.label())
                        + "</span><span class=\"who-id\">" + presence(ctx, m) + "</span></span></div>")).append("</div></div>");
        return page(ctx, "users", m.label(), "<span class=\"mono\">@" + u + "</span>",
                "<a class=\"btn btn-ghost\" href=\"/admin/users\">" + AdminIcons.back() + "<span>" + esc(ctx.t("Alle Benutzer", "All users")) + "</span></a>", out.toString());
    }

    private static String action(PageCtx ctx, String path, String user, String label, String hint, String confirm, boolean danger) {
        return """
            <form class="action-row" method="post" action="%s"%s>
              <input type="hidden" name="username" value="%s">
              <span><span class="action-title">%s</span><span class="field-hint">%s</span></span>
              <button class="btn btn-sm%s" type="submit">%s</button>
            </form>
            """.formatted(path, confirm == null ? "" : " data-confirm=\"" + esc(confirm) + "\"" + (danger ? " data-confirm-danger" : ""),
                user, esc(label), esc(hint), danger ? " btn-danger" : "", esc(label));
    }

    private static String roleSelect(List<RoleOption> roles, long selected) {
        StringBuilder sb = new StringBuilder("<select class=\"input\" name=\"roleId\" required>");
        for (RoleOption r : roles) {
            sb.append("<option value=\"").append(r.id()).append('"').append(r.id() == selected ? " selected" : "").append('>')
                    .append(esc(r.displayName())).append("</option>");
        }
        return sb.append("</select>").toString();
    }

    private static String secretCard(PageCtx ctx, String title, String secret) {
        return card(title, null, """
            <p>%s</p>
            <div class="secret"><code class="mono">%s</code><button class="btn" type="button" data-copy="%s">%s<span>%s</span></button></div>
            """.formatted(esc(ctx.t("Jetzt sicher weitergeben. Es wird nicht noch einmal angezeigt und muss beim ersten Login geändert werden.",
                        "Pass it on securely now. It will not be shown again and must be changed at first sign-in.")),
                esc(secret), esc(secret), AdminIcons.copy(), esc(ctx.t("Kopieren", "Copy"))), "card-key");
    }

    // ================================================================ Einstellungen

    public static String settings(PageCtx ctx, String serverName, String prefix) {
        String general = card(ctx.t("Netzwerk", "Network"), null, """
            <form class="stack form-narrow" method="post" action="/admin/settings">
              %s
              %s
              <div class="prefix-preview"><span class="field-label">%s</span><div class="mc-chat" data-prefix-preview>%s<span class="mc-f">%s</span></div></div>
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Netzwerkname", "Network name"), "<input class=\"input\" name=\"serverName\" maxlength=\"64\" required value=\"" + esc(serverName) + "\">",
                        ctx.t("Steht in der Seitenleiste, im Fenstertitel und in 2FA-Apps", "Shown in the sidebar, window title and 2FA apps")),
                field(ctx.t("Präfix für Nachrichten", "Message prefix"), "<input class=\"input mono\" name=\"broadcastPrefix\" maxlength=\"128\" value=\""
                                + esc(prefix) + "\" data-prefix-input>",
                        ctx.t("Steht vor jedem Broadcast und jeder Nachricht aus dem Panel. Farbcodes mit § oder &, z. B. §8[§bNetz§8] §r",
                                "Put in front of every broadcast and panel message. Colour codes with § or &, e.g. §8[§bNet§8] §r")),
                esc(ctx.t("Vorschau im Chat", "Chat preview")), McText.toHtml(prefix), esc(ctx.t("Server startet in 5 Minuten neu.", "Server restarts in 5 minutes.")),
                esc(ctx.t("Speichern", "Save"))));
        return page(ctx, "settings", ctx.t("Einstellungen", "Settings"),
                esc(ctx.t("Gilt sofort, ohne Neustart", "Applies right away, no restart")), "", general);
    }
}
