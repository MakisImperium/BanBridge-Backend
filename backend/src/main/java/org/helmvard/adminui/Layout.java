package org.helmvard.adminui;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.helmvard.adminui.AdminUiUtil.esc;
import static org.helmvard.adminui.AdminUiUtil.initials;

/**
 * Seitengerüst und wiederkehrende Bausteine der Admin-Oberfläche.
 *
 * <p>Gestaltung und Verhalten liegen in {@code /admin/assets/app.css} und {@code app.js}
 * (src/main/resources/admin). Hier entsteht nur Markup, ohne Inline-Styles oder -Skripte,
 * damit die Content-Security-Policy streng bleiben kann.</p>
 */
public final class Layout {

    private Layout() {}

    /** Kurzer Hash beider Assets; ändert sich bei jedem Build mit geänderten Dateien (Cache-Busting). */
    public static final String ASSET_VERSION = assetVersion();

    public record NavItem(String key, String href, String perm, String de, String en, String icon) {}

    private static final NavItem[] GAME = {
            new NavItem("players", "/admin/players", "players.view", "Spieler", "Players", AdminIcons.players()),
            new NavItem("analytics", "/admin/analytics", "analytics.view", "Analysen", "Analytics", AdminIcons.chart()),
            new NavItem("bans", "/admin/bans", "bans.view", "Bans", "Bans", AdminIcons.gavel()),
            new NavItem("stats", "/admin/stats", "stats.view", "Server-Statistik", "Server stats", AdminIcons.activity()),
    };
    private static final NavItem[] COLLAB = {
            new NavItem("chat", "/admin/chat", "chat.use", "Teamchat", "Team chat", AdminIcons.message()),
            new NavItem("team", "/admin/team", null, "Team", "Team", AdminIcons.userCheck()),
    };
    private static final NavItem[] ADMIN = {
            new NavItem("servers", "/admin/servers", "servers.manage", "Server", "Servers", AdminIcons.server()),
            new NavItem("broadcasts", "/admin/broadcasts", "broadcasts.manage", "Ankündigungen", "Announcements", AdminIcons.megaphone()),
            new NavItem("users", "/admin/users", "users.manage", "Benutzer", "Users", AdminIcons.userCog()),
            new NavItem("roles", "/admin/roles", "roles.manage", "Rollen", "Roles", AdminIcons.shield()),
            new NavItem("audit", "/admin/audit", "audit.view", "Audit-Log", "Audit log", AdminIcons.scroll()),
            new NavItem("settings", "/admin/settings", "settings.manage", "Einstellungen", "Settings", AdminIcons.sliders()),
    };

    /** Vollständiges HTML-Dokument. */
    public static String document(Lang lang, String title, String bodyClass, String body) {
        return """
            <!doctype html>
            <html lang="%s">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <meta name="color-scheme" content="dark light">
              <title>%s</title>
              <link rel="icon" type="image/svg+xml" href="/admin/assets/favicon.svg">
              <link rel="stylesheet" href="/admin/assets/app.css?v=%s">
              <script src="/admin/assets/app.js?v=%s" defer></script>
            </head>
            <body class="%s">
            %s
            <div class="toasts" id="toasts" role="status" aria-live="polite"></div>
            </body>
            </html>
            """.formatted(lang.cookieValue(), esc(title), ASSET_VERSION, ASSET_VERSION, bodyClass, body);
    }

    /**
     * Seite mit Seitenleiste.
     *
     * @param active    Schlüssel des aktiven Menüpunkts
     * @param title     Seitentitel (h1)
     * @param subHtml   Zeile unter dem Titel, bereits maskiert, darf leer sein
     * @param actions   Aktionen rechts vom Titel, bereits maskiert, darf leer sein
     * @param content   Seiteninhalt
     */
    public static String page(PageCtx ctx, String active, String title, String subHtml, String actions, String content) {
        String body = """
            <div class="app">
              <aside class="side">
                <a class="brand" href="/admin/players">
                  %s
                  <span class="brand-text"><span class="brand-name">Helmvard</span><span class="brand-sub">%s</span></span>
                </a>
                <nav class="nav" aria-label="%s">
                  %s
                  %s
                </nav>
                <div class="side-foot">
                  <div class="live" data-live-status><span class="dot"></span><span data-live-label>%s</span></div>
                  <div class="lang" role="group" aria-label="%s">
                    <a href="/admin/lang?set=de&amp;back=%s" class="%s" hreflang="de">DE</a>
                    <a href="/admin/lang?set=en&amp;back=%s" class="%s" hreflang="en">EN</a>
                  </div>
                  <div class="me">
                    <a class="me-link%s" href="/admin/account">
                      %s
                      <span class="me-name">%s</span>
                    </a>
                    <form method="post" action="/admin/logout">
                      <button class="icon-btn" type="submit" title="%s" aria-label="%s">%s</button>
                    </form>
                  </div>
                </div>
              </aside>
              <main class="main">
                <header class="page-head">
                  <div class="page-title">
                    <h1>%s</h1>
                    %s
                  </div>
                  <div class="page-actions">%s</div>
                </header>
                %s
                %s
              </main>
            </div>
            """.formatted(
                AdminIcons.mark(),
                esc(ctx.serverName()),
                esc(ctx.t("Hauptmenü", "Main menu")),
                navGroup(ctx, active, ctx.t("Spielbetrieb", "Game"), GAME) + navGroup(ctx, active, ctx.t("Zusammenarbeit", "Collaboration"), COLLAB),
                navGroup(ctx, active, ctx.t("Verwaltung", "Administration"), ADMIN),
                esc(ctx.t("Verbinde", "Connecting")),
                esc(ctx.t("Sprache", "Language")),
                esc(backPath(active)), ctx.lang() == Lang.DE ? "on" : "",
                esc(backPath(active)), ctx.lang() == Lang.EN ? "on" : "",
                "account".equals(active) ? " on" : "",
                avatar(ctx.username(), ctx.username(), ctx.avatarVersion(), ""),
                esc(ctx.username()),
                esc(ctx.t("Abmelden", "Sign out")), esc(ctx.t("Abmelden", "Sign out")), AdminIcons.logOut(),
                esc(title),
                subHtml == null || subHtml.isBlank() ? "" : "<div class=\"page-sub\">" + subHtml + "</div>",
                actions == null ? "" : actions,
                content,
                cookieNotice(ctx.lang())
        );
        return document(ctx.lang(), title + " · " + ctx.serverName(), ctx.showTour() ? "show-tour" : "", body);
    }

    private static String navGroup(PageCtx ctx, String active, String label, NavItem[] items) {
        StringBuilder links = new StringBuilder();
        for (NavItem it : items) {
            if (it.perm() != null && !ctx.can(it.perm())) continue; // ohne Recht: für jedes Teammitglied
            boolean on = it.key().equals(active);
            links.append("<a class=\"nav-item").append(on ? " on" : "").append("\" href=\"").append(it.href()).append('"')
                    .append(on ? " aria-current=\"page\"" : "").append('>')
                    .append(it.icon()).append("<span>").append(esc(ctx.t(it.de(), it.en()))).append("</span>");
            int n = ctx.badge(it.key());
            if (n > 0) links.append("<span class=\"badge").append("servers".equals(it.key()) ? " badge-bad" : "").append("\">").append(n).append("</span>");
            links.append("</a>");
        }
        if (links.isEmpty()) return "";
        return "<div class=\"nav-group\"><div class=\"nav-label\">" + esc(label) + "</div>" + links + "</div>";
    }

    private static String backPath(String active) {
        return switch (active == null ? "" : active) {
            case "bans", "analytics", "team", "chat", "settings", "stats", "servers", "broadcasts", "users", "roles", "audit", "account" -> "/admin/" + active;
            default -> "/admin/players";
        };
    }

    /** Hinweis auf technisch notwendige Cookies; blendet sich nach Entscheidung aus (per JS geprüft). */
    private static String cookieNotice(Lang lang) {
        return """
            <form class="cookie-note" method="post" action="/admin/cookies" data-cookie-note hidden>
              <input type="hidden" name="back" value="/admin/players" data-cookie-back>
              <p>%s</p>
              <div class="row">
                <button class="btn" type="submit" name="decision" value="declined">%s</button>
                <button class="btn btn-primary" type="submit" name="decision" value="accepted">%s</button>
              </div>
            </form>
            """.formatted(
                esc(AdminUiUtil.t(lang,
                        "Wir setzen nur Cookies für Anmeldung und Sprache. Ohne sie funktioniert das Admin-Panel nicht.",
                        "We only use cookies for sign-in and language. The admin panel does not work without them.")),
                esc(AdminUiUtil.t(lang, "Ablehnen", "Decline")),
                esc(AdminUiUtil.t(lang, "Verstanden", "Accept"))
        );
    }

    // ---------------------------------------------------------------- Bausteine

    /** Kennzahl. {@code statKey} verbindet den Wert mit Live-Updates ({@code data-stat}). */
    public static String stat(String label, String valueHtml, String statKey, String noteHtml, boolean key) {
        return """
            <div class="stat%s">
              <div class="stat-label">%s</div>
              <div class="stat-value"%s>%s</div>
              %s
            </div>
            """.formatted(
                key ? " stat-key" : "",
                esc(label),
                statKey == null ? "" : " data-stat=\"" + esc(statKey) + "\"",
                valueHtml,
                noteHtml == null || noteHtml.isBlank() ? "" : "<div class=\"stat-note\">" + noteHtml + "</div>"
        );
    }

    /** Profilbild oder, ohne Bild, Initialen. {@code sizeClass}: "", "avatar-lg" oder "avatar-xl". */
    public static String avatar(String username, String label, int version, String sizeClass) {
        String cls = "avatar" + (sizeClass == null || sizeClass.isBlank() ? "" : " " + sizeClass);
        if (version > 0) {
            return "<img class=\"" + cls + "\" src=\"/admin/avatar?u=" + esc(AdminUiUtil.urlEncode(username)) + "&amp;v=" + version
                    + "\" alt=\"\" width=\"64\" height=\"64\" decoding=\"async\">";
        }
        return "<span class=\"" + cls + "\" aria-hidden=\"true\">" + esc(initials(label)) + "</span>";
    }

    public static String card(String title, String metaHtml, String bodyHtml) {
        return card(title, metaHtml, bodyHtml, "");
    }

    public static String card(String title, String metaHtml, String bodyHtml, String extraClass) {
        String head = title == null ? "" : """
            <div class="card-head"><h2>%s</h2>%s</div>
            """.formatted(esc(title), metaHtml == null || metaHtml.isBlank() ? "" : "<div class=\"card-meta\">" + metaHtml + "</div>");
        return "<section class=\"card " + extraClass + "\">" + head + bodyHtml + "</section>";
    }

    /**
     * Tabelle mit Suchfeld, Trefferzahl und CSV-Export (per JS befüllt).
     *
     * @param liveKey  Ziel der Live-Aktualisierung, z. B. "players", oder null
     * @param liveUrl  JSON-Endpunkt mit {@code rowsHtml}, oder null
     * @param headers  Spaltenköpfe; ein führendes {@code #} richtet die Spalte rechtsbündig aus
     */
    public static String table(Lang lang, String title, String liveKey, String liveUrl, String rowsHtml, String emptyText, String... headers) {
        StringBuilder th = new StringBuilder();
        for (String h : headers) {
            boolean num = h.startsWith("#");
            th.append("<th").append(num ? " class=\"num\"" : "").append(" scope=\"col\"><button type=\"button\" class=\"sort\">")
                    .append(esc(num ? h.substring(1) : h)).append("</button></th>");
        }
        String live = liveKey == null ? "" : " data-live=\"" + esc(liveKey) + "\" data-live-url=\"" + esc(liveUrl) + "\"";
        return """
            <section class="card card-table" data-table>
              <div class="card-head">
                <h2>%s</h2>
                <div class="tools">
                  <label class="search">%s<input class="input" type="search" placeholder="%s" aria-label="%s" data-table-search><kbd class="kbd" aria-hidden="true">/</kbd></label>
                  <span class="count" data-table-count></span>
                  <button class="btn btn-ghost" type="button" data-table-csv="%s">%s<span>CSV</span></button>
                </div>
              </div>
              <div class="table-wrap">
                <table>
                  <thead><tr>%s</tr></thead>
                  <tbody%s data-empty="%s">%s</tbody>
                </table>
              </div>
            </section>
            """.formatted(
                esc(title),
                AdminIcons.search(),
                esc(AdminUiUtil.t(lang, "Suchen", "Search")),
                esc(AdminUiUtil.t(lang, "Tabelle durchsuchen", "Search table")),
                esc(title.toLowerCase().replace(' ', '-')),
                AdminIcons.download(),
                th,
                live,
                esc(emptyText),
                rowsHtml == null ? "" : rowsHtml
        );
    }

    /** Beschriftetes Eingabefeld. */
    public static String field(String label, String controlHtml, String hint) {
        return """
            <label class="field"><span class="field-label">%s</span>%s%s</label>
            """.formatted(esc(label), controlHtml, hint == null || hint.isBlank() ? "" : "<span class=\"field-hint\">" + esc(hint) + "</span>");
    }

    /** Zeitstempel; JS formatiert ihn in Ortszeit, {@code relative} zeigt "vor 3 Min." mit vollem Datum im Tooltip. */
    public static String time(String iso, boolean relative) {
        if (iso == null || iso.isBlank()) return "<span class=\"muted\">–</span>";
        return "<time datetime=\"" + esc(iso) + "\"" + (relative ? " data-rel" : "") + ">" + esc(iso) + "</time>";
    }

    /** QR-Code als SVG; Module als ein einziger Pfad, damit das Markup klein bleibt. */
    public static String qrSvg(String text) {
        io.nayuki.qrcodegen.QrCode qr = io.nayuki.qrcodegen.QrCode.encodeText(text, io.nayuki.qrcodegen.QrCode.Ecc.MEDIUM);
        int border = 2, size = qr.size + border * 2;
        StringBuilder d = new StringBuilder();
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (qr.getModule(x, y)) d.append('M').append(x + border).append(',').append(y + border).append("h1v1h-1z");
            }
        }
        return "<svg viewBox=\"0 0 " + size + " " + size + "\" role=\"img\" aria-label=\"QR\" shape-rendering=\"crispEdges\">"
                + "<rect width=\"100%\" height=\"100%\" fill=\"#fff\"/><path d=\"" + d + "\" fill=\"#000\"/></svg>";
    }

    public static String dot(String state) {
        return "<span class=\"dot dot-" + state + "\" aria-hidden=\"true\"></span>";
    }

    public static String empty(String text) {
        return "<p class=\"empty\">" + esc(text) + "</p>";
    }

    // ---------------------------------------------------------------- Assets

    public static byte[] asset(String name) {
        // Feste Liste: kein Pfad aus der Anfrage erreicht andere Ressourcen
        if (!java.util.Set.of("app.css", "app.js", "chat.js", "favicon.svg", "fonts/geist.woff2", "fonts/geist-mono.woff2").contains(name)) return null;
        try (InputStream is = Layout.class.getResourceAsStream("/admin/" + name)) {
            return is == null ? null : is.readAllBytes();
        } catch (Exception e) {
            return null;
        }
    }

    private static String assetVersion() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String n : new String[]{"app.css", "app.js", "chat.js"}) {
                byte[] b = asset(n);
                if (b != null) md.update(b);
            }
            return HexFormat.of().formatHex(md.digest()).substring(0, 10);
        } catch (Exception e) {
            return String.valueOf(System.currentTimeMillis());
        }
    }
}
