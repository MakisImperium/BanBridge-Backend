package org.backendbridge.adminui;

import org.backendbridge.repo.ModerationRepository;
import org.backendbridge.repo.OperationsRepository;

import java.util.List;

import static org.backendbridge.adminui.AdminUiUtil.*;
import static org.backendbridge.adminui.Layout.*;

/**
 * Seiten für Ankündigungen, Bann-Vorlagen, Server-Warnungen und 2FA.
 */
public final class AdminPagesOps {

    private AdminPagesOps() {}

    // ---------------------------------------------------------------- Bann-Vorlagen (Teil der Bans-Seite)

    public static String templatesCard(PageCtx ctx, List<ModerationRepository.Template> templates) {
        StringBuilder rows = new StringBuilder();
        for (var t : templates) {
            rows.append("<tr><td>").append(esc(t.name())).append("</td><td class=\"wrap\">").append(esc(t.reason())).append("</td><td>")
                    .append(esc(describeSteps(ctx, t.durationsHours()))).append("</td><td class=\"actions\">")
                    .append("<form method=\"post\" action=\"/admin/bans/templates/delete\" data-confirm=\"")
                    .append(esc(ctx.t("Vorlage löschen? Bestehende Bans bleiben.", "Delete template? Existing bans stay."))).append("\">")
                    .append("<input type=\"hidden\" name=\"id\" value=\"").append(t.id()).append("\"><button class=\"btn btn-sm btn-ghost\" type=\"submit\">")
                    .append(esc(ctx.t("Löschen", "Delete"))).append("</button></form></td></tr>");
        }
        String table = table(ctx.lang(), ctx.t("Bann-Vorlagen", "Ban templates"), null, null, rows.toString(),
                ctx.t("Noch keine Vorlagen", "No templates yet"),
                ctx.t("Name", "Name"), ctx.t("Grund", "Reason"), ctx.t("Stufen", "Steps"), ctx.t("Aktionen", "Actions"));
        String form = card(ctx.t("Neue Vorlage", "New template"), esc(ctx.t("Jede Wiederholung nimmt die nächste Stufe", "Each repeat takes the next step")), """
            <form class="inline-form" method="post" action="/admin/bans/templates/create">
              %s
              %s
              %s
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Name", "Name"), "<input class=\"input\" name=\"name\" maxlength=\"64\" placeholder=\"Hacking\" required>", null),
                field(ctx.t("Grund", "Reason"), "<input class=\"input\" name=\"reason\" maxlength=\"255\" placeholder=\"Unerlaubte Mods\" required>", null),
                field(ctx.t("Stufen in Stunden", "Steps in hours"), "<input class=\"input\" name=\"durations\" maxlength=\"128\" placeholder=\"24, 168, 0\" required>",
                        ctx.t("Komma-getrennt, 0 = permanent", "Comma separated, 0 = permanent")),
                esc(ctx.t("Vorlage anlegen", "Create template"))));
        return table + form;
    }

    static String describeSteps(PageCtx ctx, String durations) {
        StringBuilder sb = new StringBuilder();
        for (String s : durations.split(",")) {
            int h = Integer.parseInt(s.trim());
            if (!sb.isEmpty()) sb.append(" → ");
            if (h == 0) sb.append(ctx.t("permanent", "permanent"));
            else if (h % 24 == 0) sb.append(h / 24).append(" d");
            else sb.append(h).append(" h");
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- Ankündigungen

    public static String broadcasts(PageCtx ctx, List<OperationsRepository.Scheduled> items, List<String> serverKeys) {
        StringBuilder rows = new StringBuilder();
        for (var s : items) {
            rows.append("<tr><td data-sort=\"").append(esc(s.nextRunIso())).append("\">").append(time(s.nextRunIso(), false)).append("</td><td>")
                    .append(s.intervalMinutes() == null ? esc(ctx.t("einmalig", "once")) : esc(ctx.t("alle ", "every ")) + every(s.intervalMinutes()))
                    .append("</td><td>").append("__all__".equals(s.target()) ? esc(ctx.t("Alle Server", "All servers")) : "<span class=\"mono\">" + esc(s.target()) + "</span>")
                    .append("</td><td class=\"wrap\">").append(esc(s.message())).append("</td><td>").append(esc(s.createdBy()))
                    .append("</td><td class=\"actions\"><form method=\"post\" action=\"/admin/broadcasts/delete\"><input type=\"hidden\" name=\"id\" value=\"")
                    .append(s.id()).append("\"><button class=\"btn btn-sm btn-ghost\" type=\"submit\">").append(esc(ctx.t("Löschen", "Delete")))
                    .append("</button></form></td></tr>");
        }
        StringBuilder opts = new StringBuilder("<option value=\"__all__\">" + esc(ctx.t("Alle Server", "All servers")) + "</option>");
        for (String k : serverKeys) opts.append("<option value=\"").append(esc(k)).append("\">").append(esc(k)).append("</option>");

        String form = card(ctx.t("Neue Ankündigung", "New announcement"), null, """
            <form class="schedule" method="post" action="/admin/broadcasts/create" data-local-time>
              %s
              %s
              %s
              %s
              <input type="hidden" name="startIso" data-local-time-iso>
              <button class="btn btn-primary" type="submit">%s</button>
            </form>
            """.formatted(
                field(ctx.t("Ziel", "Target"), "<select class=\"input\" name=\"target\">" + opts + "</select>", null),
                field(ctx.t("Nachricht", "Message"), "<input class=\"input\" name=\"message\" maxlength=\"256\" required>", null),
                field(ctx.t("Erster Termin", "First run"), "<input class=\"input\" type=\"datetime-local\" name=\"start\" data-local-time-input required>", null),
                field(ctx.t("Wiederholen alle (Minuten)", "Repeat every (minutes)"), "<input class=\"input\" type=\"number\" name=\"interval\" min=\"5\" max=\"10080\" inputmode=\"numeric\">",
                        ctx.t("Leer = einmalig", "Empty = once")),
                esc(ctx.t("Planen", "Schedule"))));

        String table = table(ctx.lang(), ctx.t("Geplant", "Scheduled"), null, null, rows.toString(), ctx.t("Nichts geplant", "Nothing scheduled"),
                ctx.t("Nächster Termin", "Next run"), ctx.t("Rhythmus", "Repeat"), ctx.t("Ziel", "Target"), ctx.t("Nachricht", "Message"),
                ctx.t("Von", "By"), ctx.t("Aktionen", "Actions"));
        return page(ctx, "broadcasts", ctx.t("Ankündigungen", "Announcements"),
                esc(ctx.t("Geplante und wiederkehrende Nachrichten an alle Spieler", "Scheduled and recurring messages to every player")), "", form + table);
    }

    private static String every(int minutes) {
        if (minutes % 1440 == 0) return (minutes / 1440) + " d";
        if (minutes % 60 == 0) return (minutes / 60) + " h";
        return minutes + " min";
    }

    // ---------------------------------------------------------------- Server-Warnungen

    /** Leer, wenn alles in Ordnung ist. */
    public static String alertsCard(PageCtx ctx, List<OperationsRepository.Alert> alerts) {
        if (alerts.isEmpty()) return "";
        StringBuilder items = new StringBuilder();
        for (var a : alerts) {
            items.append("<li><span class=\"status\">").append(dot("bad")).append("<b class=\"mono\">").append(esc(a.serverKey())).append("</b> ")
                    .append(esc("OFFLINE".equals(a.kind()) ? ctx.t("meldet sich nicht", "is not reporting") : ctx.t("TPS zu niedrig", "TPS too low")))
                    .append(a.detail() == null ? "" : " <span class=\"muted\">" + esc(a.detail()) + "</span>")
                    .append("</span><span class=\"muted\">").append(esc(ctx.t("seit ", "since "))).append(time(a.startedIso(), true)).append("</span></li>");
        }
        return card(ctx.t("Warnungen", "Alerts"), null, "<ul class=\"plain alerts\">" + items + "</ul>", "card-alert");
    }

    // ---------------------------------------------------------------- 2FA

    /** Abschnitt auf der Kontoseite. {@code pendingSecret}/{@code qrSvg} nur während der Einrichtung. */
    public static String twoFactorCard(PageCtx ctx, boolean enabled, String pendingSecret, String qrSvg) {
        if (enabled) {
            return card(ctx.t("Zwei-Faktor-Anmeldung", "Two-factor sign-in"), "<span class=\"tag\">" + esc(ctx.t("Aktiv", "On")) + "</span>", """
                <form class="stack" method="post" action="/admin/account/2fa/disable" data-confirm="%s">
                  <p class="muted">%s</p>
                  %s
                  <button class="btn btn-danger" type="submit">%s</button>
                </form>
                """.formatted(
                    esc(ctx.t("2FA wirklich abschalten?", "Really turn off 2FA?")),
                    esc(ctx.t("Zum Abschalten den aktuellen Code eingeben.", "Enter the current code to turn it off.")),
                    field(ctx.t("Code", "Code"), "<input class=\"input code-input\" name=\"code\" inputmode=\"numeric\" autocomplete=\"one-time-code\" pattern=\"[0-9 ]{6,7}\" required>", null),
                    esc(ctx.t("Abschalten", "Turn off"))));
        }
        if (pendingSecret != null) {
            return card(ctx.t("Zwei-Faktor-Anmeldung einrichten", "Set up two-factor sign-in"), null, """
                <div class="totp-setup">
                  <div class="qr">%s</div>
                  <form class="stack" method="post" action="/admin/account/2fa/confirm">
                    <p>%s</p>
                    <p class="muted">%s <code class="mono">%s</code></p>
                    %s
                    <button class="btn btn-primary" type="submit">%s</button>
                  </form>
                </div>
                """.formatted(
                    qrSvg,
                    esc(ctx.t("QR-Code mit einer Authenticator-App scannen und den angezeigten Code eingeben.",
                            "Scan the QR code with an authenticator app and enter the code it shows.")),
                    esc(ctx.t("Ohne Kamera diesen Schlüssel eintippen:", "Without a camera, type this key:")),
                    esc(pendingSecret.replaceAll("(.{4})", "$1 ").trim()),
                    field(ctx.t("Code", "Code"), "<input class=\"input code-input\" name=\"code\" inputmode=\"numeric\" autocomplete=\"one-time-code\" pattern=\"[0-9 ]{6,7}\" autofocus required>", null),
                    esc(ctx.t("Bestätigen und einschalten", "Confirm and turn on"))));
        }
        return card(ctx.t("Zwei-Faktor-Anmeldung", "Two-factor sign-in"), "<span class=\"tag\">" + esc(ctx.t("Aus", "Off")) + "</span>", """
            <form class="stack" method="post" action="/admin/account/2fa/start">
              <p class="muted">%s</p>
              <button class="btn" type="submit">%s</button>
            </form>
            """.formatted(
                esc(ctx.t("Beim Anmelden wird zusätzlich ein Code aus einer Authenticator-App abgefragt.",
                        "Sign-in additionally asks for a code from an authenticator app.")),
                esc(ctx.t("Einrichten", "Set up"))));
    }

    public static String loginCode(String serverName, Lang lang, boolean wrong) {
        String body = """
            <main class="login">
              <div class="login-box">
                <div class="brand brand-lg">%s<span class="brand-text"><span class="brand-name">BackendBridge</span><span class="brand-sub">%s</span></span></div>
                <h1>%s</h1>
                %s
                <form class="stack" method="post" action="/admin/login/2fa">
                  %s
                  <button class="btn btn-primary btn-block" type="submit">%s</button>
                </form>
                <p class="muted login-foot"><a class="link" href="/admin/login">%s</a></p>
              </div>
            </main>
            """.formatted(
                AdminIcons.mark(), esc(serverName),
                esc(t(lang, "Code eingeben", "Enter code")),
                wrong ? "<p class=\"alert\" role=\"alert\">" + esc(t(lang, "Der Code stimmt nicht", "The code is wrong")) + "</p>" : "",
                field(t(lang, "Code aus der Authenticator-App", "Code from your authenticator app"),
                        "<input class=\"input code-input\" name=\"code\" inputmode=\"numeric\" autocomplete=\"one-time-code\" pattern=\"[0-9 ]{6,7}\" autofocus required>", null),
                esc(t(lang, "Anmelden", "Sign in")),
                esc(t(lang, "Abbrechen", "Cancel")));
        return document(lang, t(lang, "Code eingeben", "Enter code") + " · " + serverName, "is-login", body);
    }
}
