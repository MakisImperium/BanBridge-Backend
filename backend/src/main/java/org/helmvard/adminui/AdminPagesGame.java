package org.helmvard.adminui;

import org.helmvard.Json;
import org.helmvard.PlayerIds;
import org.helmvard.repo.ModerationRepository;
import org.helmvard.repo.MetricsRepository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.helmvard.adminui.AdminUiUtil.*;
import static org.helmvard.adminui.Layout.*;

/**
 * Seiten rund um den Spielbetrieb: Spieler, Bans, Server-Statistik.
 */
public final class AdminPagesGame {

    private AdminPagesGame() {}

    public record PlayerView(
            String xuid, String name, boolean online, String onlineUpdatedIso, String onlineServerKey,
            String lastSeenIso, long playtimeSeconds, long kills, long deaths
    ) {}

    public record BanView(long banId, String reason, String createdAtIso, String expiresAtIso, String updatedAtIso, String actor) {}

    // ---------------------------------------------------------------- Spieler

    public static String players(PageCtx ctx, long online, long total, long withStats, long activeBans, long totalBans,
                                 List<String> serverKeys, String rowsHtml, Map<String, Long> onlineByServer) {
        Lang l = ctx.lang();

        String stats = "<div class=\"stats\">"
                + stat(ctx.t("Online jetzt", "Online now"), esc(num(l, online)), "online", null, true)
                + stat(ctx.t("Spieler gesamt", "Players total"), esc(num(l, total)), "totalPlayers",
                "<span data-stat=\"playersWithStats\">" + esc(num(l, withStats)) + "</span> " + esc(ctx.t("mit Statistik", "with stats")), false)
                + stat(ctx.t("Aktive Bans", "Active bans"), esc(num(l, activeBans)), "activeBans", null, false)
                + stat(ctx.t("Bans gesamt", "Bans total"), esc(num(l, totalBans)), "totalBans", null, false)
                + "</div>";

        String broadcast = "";
        if (ctx.can("server.commands")) {
            StringBuilder opts = new StringBuilder();
            opts.append("<option value=\"__all__\">").append(esc(ctx.t("Alle Server", "All servers"))).append("</option>");
            for (String sk : serverKeys) opts.append("<option value=\"").append(esc(sk)).append("\">").append(esc(sk)).append("</option>");

            broadcast = card(ctx.t("Broadcast", "Broadcast"), null, """
                <form class="stack" method="post" action="/admin/players/broadcast">
                  <select class="input" name="serverKey" aria-label="%s">%s</select>
                  <input class="input" name="message" maxlength="256" placeholder="%s" aria-label="%s" required>
                  <button class="btn btn-primary" type="submit">%s<span>%s</span></button>
                </form>
                """.formatted(
                    esc(ctx.t("Ziel-Server", "Target server")), opts,
                    esc(ctx.t("Nachricht", "Message")), esc(ctx.t("Nachricht", "Message")),
                    AdminIcons.send(), esc(ctx.t("Senden", "Send"))));
        }

        String table = table(l, ctx.t("Alle Spieler", "All players"), "players", "/admin/api/live/players", rowsHtml,
                ctx.t("Noch keine Spieler gemeldet", "No players reported yet"),
                ctx.t("Spieler", "Player"), "Status", ctx.t("#Spielzeit", "#Playtime"), "#Kills", "#Deaths",
                ctx.t("Zuletzt gesehen", "Last seen"), ctx.t("Stats aktualisiert", "Stats updated"));

        String sub = "<span data-stat=\"online\">" + esc(num(l, online)) + "</span> " + esc(ctx.t("Spieler online", "players online"));
        String share = card(ctx.t("Online nach Server", "Online by server"), dot("on") + " Live",
                "<div data-live-html=\"share\">" + serverShare(ctx, onlineByServer) + "</div>", "share-card");
        String row = "<div class=\"row-2-1\">" + share + broadcast + "</div>";
        return page(ctx, "players", ctx.t("Spieler", "Players"), sub, "", stats + row + table);
    }

    /**
     * Anteil der Online-Spieler je Server als ein gestapelter Balken. Der größte Server trägt den Akzent,
     * die übrigen stehen in Graustufen. SVG statt Inline-Styles, damit die CSP streng bleibt.
     */
    public static String serverShare(PageCtx ctx, Map<String, Long> onlineByServer) {
        long total = onlineByServer.values().stream().mapToLong(Long::longValue).sum();
        if (total == 0) return empty(ctx.t("Gerade ist niemand online", "Nobody is online right now"));
        List<Map.Entry<String, Long>> list = onlineByServer.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).toList();
        StringBuilder bar = new StringBuilder("<svg class=\"share-bar\" viewBox=\"0 0 1000 12\" preserveAspectRatio=\"none\" aria-hidden=\"true\">");
        StringBuilder legend = new StringBuilder("<ul class=\"share-legend\">");
        double x = 0;
        for (int i = 0; i < list.size(); i++) {
            var e = list.get(i);
            double w = 1000.0 * e.getValue() / total;
            String tone = "s" + Math.min(i, 3);
            // 2 Einheiten Lücke zwischen den Segmenten
            bar.append("<rect class=\"").append(tone).append("\" x=\"").append(String.format(java.util.Locale.ROOT, "%.1f", x))
                    .append("\" width=\"").append(String.format(java.util.Locale.ROOT, "%.1f", Math.max(0, w - (i < list.size() - 1 ? 2 : 0))))
                    .append("\" height=\"12\"/>");
            x += w;
            legend.append("<li><span class=\"swatch ").append(tone).append("\"></span><span class=\"mono\">").append(esc(e.getKey()))
                    .append("</span><span class=\"share-num\">").append(e.getValue()).append("</span><span class=\"muted\">")
                    .append(Math.round(100.0 * e.getValue() / total)).append(" %</span></li>");
        }
        return bar.append("</svg>").toString() + legend.append("</ul>");
    }

    public static String playerRow(Lang lang, String xuid, String name, boolean online, String onlineUpdatedIso,
                                   String onlineServer, long playtimeSeconds, long kills, long deaths,
                                   String lastSeenIso, String statsUpdatedIso) {
        String href = "/admin/player?xuid=" + urlEncode(xuid);
        String display = (name == null || name.isBlank()) ? t(lang, "Unbekannt", "Unknown") : name;
        String status = online
                ? dot("on") + "<span>" + esc(onlineServer == null || onlineServer.isBlank() ? "Online" : onlineServer) + "</span>"
                : dot("off") + "<span class=\"muted\">Offline</span>";

        return """
            <tr>
              <td><a class="who" href="%s"><span class="who-name">%s</span><span class="who-id mono">%s</span></a></td>
              <td data-sort="%d"><span class="status">%s</span></td>
              <td class="num" data-sort="%d">%s</td>
              <td class="num" data-sort="%d">%s</td>
              <td class="num" data-sort="%d">%s</td>
              <td data-sort="%s">%s</td>
              <td data-sort="%s">%s</td>
            </tr>
            """.formatted(
                esc(href), esc(display), esc(xuid),
                online ? 1 : 0, status,
                playtimeSeconds, esc(formatSeconds(playtimeSeconds)),
                kills, esc(num(lang, kills)),
                deaths, esc(num(lang, deaths)),
                esc(lastSeenIso), time(lastSeenIso, true),
                esc(statsUpdatedIso), time(statsUpdatedIso, true)
        );
    }

    // ---------------------------------------------------------------- Bans

    /** {@code afterHtml}: Zusatz unter der Tabelle, z. B. die Bann-Vorlagen. */
    public static String bans(PageCtx ctx, long totalPlayers, long activeBans, long revokedBans, long totalBans, String rowsHtml, String afterHtml) {
        Lang l = ctx.lang();
        String stats = "<div class=\"stats\">"
                + stat(ctx.t("Aktive Bans", "Active bans"), esc(num(l, activeBans)), "activeBans", null, true)
                + stat(ctx.t("Aufgehoben", "Revoked"), esc(num(l, revokedBans)), "revokedBans", null, false)
                + stat(ctx.t("Bans gesamt", "Bans total"), esc(num(l, totalBans)), "totalBans", null, false)
                + stat(ctx.t("Spieler gesamt", "Players total"), esc(num(l, totalPlayers)), "totalPlayers", null, false)
                + "</div>";

        String table = table(l, ctx.t("Bann-Verlauf", "Ban history"), "bans", "/admin/api/live/bans", rowsHtml,
                ctx.t("Noch keine Bans", "No bans yet"),
                "#ID", ctx.t("Spieler", "Player"), ctx.t("Grund", "Reason"), "Status",
                ctx.t("Erstellt", "Created"), ctx.t("Läuft ab", "Expires"), ctx.t("Aufgehoben", "Revoked"));

        String sub = esc(ctx.t("Bans aller Server, neueste Änderung zuerst", "Bans from every server, latest change first"));
        return page(ctx, "bans", "Bans", sub, "", stats + table + afterHtml);
    }

    /** {@code state}: active, expired oder revoked. */
    public static String banRow(Lang lang, long banId, String xuid, String name, String reason, String createdAtIso,
                                String expiresAtIsoOrNull, String revokedAtIsoOrNull, String state) {
        String href = "/admin/player?xuid=" + urlEncode(xuid);
        String display = (name == null || name.isBlank() || "Unknown".equals(name)) ? xuid : name;
        String tag = switch (state) {
            case "active" -> "<span class=\"tag tag-danger\">" + esc(t(lang, "Aktiv", "Active")) + "</span>";
            case "expired" -> "<span class=\"tag\">" + esc(t(lang, "Abgelaufen", "Expired")) + "</span>";
            default -> "<span class=\"tag\">" + esc(t(lang, "Aufgehoben", "Revoked")) + "</span>";
        };
        String expires = expiresAtIsoOrNull == null
                ? "<span class=\"muted\">" + esc(t(lang, "Permanent", "Permanent")) + "</span>"
                : time(expiresAtIsoOrNull, false);

        return """
            <tr>
              <td class="num mono" data-sort="%d">%d</td>
              <td><a class="who" href="%s"><span class="who-name">%s</span><span class="who-id mono">%s</span></a></td>
              <td class="wrap">%s</td>
              <td>%s</td>
              <td data-sort="%s">%s</td>
              <td data-sort="%s">%s</td>
              <td data-sort="%s">%s</td>
            </tr>
            """.formatted(
                banId, banId,
                esc(href), esc(display), esc(xuid),
                esc(reason),
                tag,
                esc(createdAtIso), time(createdAtIso, false),
                esc(expiresAtIsoOrNull == null ? "9999" : expiresAtIsoOrNull), expires,
                esc(revokedAtIsoOrNull == null ? "" : revokedAtIsoOrNull), time(revokedAtIsoOrNull, false)
        );
    }

    // ---------------------------------------------------------------- Server-Statistik

    public static String serverStats(PageCtx ctx, String serverKeyOrNull, List<String> serverKeys, MetricsRepository.Metrics latest,
                                     String alertsHtml, String healthHtml) {
        String sk = serverKeyOrNull == null ? "" : serverKeyOrNull;

        if (sk.isBlank()) {
            String body = card(null, null, empty(ctx.t(
                    "Noch kein Server angelegt. Lege unter Server einen an und trage sein Token im Plugin ein.",
                    "No server yet. Create one under Servers and put its token into the plugin.")));
            return page(ctx, "stats", ctx.t("Server-Statistik", "Server stats"), "", "", body);
        }

        StringBuilder opts = new StringBuilder();
        for (String k : serverKeys) {
            opts.append("<option value=\"").append(esc(k)).append('"').append(k.equals(sk) ? " selected" : "")
                    .append('>').append(esc(k)).append("</option>");
        }
        String picker = """
            <form method="get" action="/admin/stats" class="picker" data-autosubmit>
              <select class="input" name="serverKey" aria-label="%s">%s</select>
            </form>
            """.formatted(esc(ctx.t("Server wählen", "Choose server")), opts);

        String stats = "<div class=\"stats\">"
                + stat(ctx.t("Spieler online", "Players online"),
                "<span data-m=\"playersOnline\">–</span><span class=\"of\"> / <span data-m=\"playersMax\">–</span></span>", null, null, true)
                + stat("TPS", "<span data-m=\"tps\">–</span>", null, esc(ctx.t("Ziel 20", "Target 20")), false)
                + stat("CPU", "<span data-m=\"cpu\">–</span>", null, "<span class=\"bar\"><span data-bar=\"cpu\"></span></span>", false)
                + stat("RAM", "<span data-m=\"ram\">–</span>", null,
                "<span class=\"bar\"><span data-bar=\"ram\"></span></span><span class=\"mono\" data-m=\"ramDetail\"></span>", false)
                + "</div>";

        String main = """
            <section class="card chart-card">
              <div class="card-head">
                <h2>%s</h2>
                <div class="card-meta mono" data-readout="players"></div>
              </div>
              <svg class="chart chart-main" data-chart="players" role="img" aria-label="%s"></svg>
            </section>
            """.formatted(esc(ctx.t("Spieler online", "Players online")), esc(ctx.t("Verlauf der Spieler online", "Players online over time")));

        String small = "<div class=\"charts-small\">"
                + smallChart("tps", "TPS", ctx.t("Verlauf TPS", "TPS over time"))
                + smallChart("cpu", "CPU", ctx.t("Verlauf CPU-Last", "CPU load over time"))
                + smallChart("ram", ctx.t("RAM belegt", "RAM used"), ctx.t("Verlauf RAM", "RAM over time"))
                + "</div>";

        String noData = "<p class=\"empty\" data-no-metrics hidden>" + esc(ctx.t(
                "Noch keine Messwerte. Das Plugin sendet sie an /api/server/metrics.",
                "No metrics yet. The plugin sends them to /api/server/metrics.")) + "</p>";

        Map<String, Object> seed = new LinkedHashMap<>();
        seed.put("serverKey", sk);
        seed.put("latest", latest);
        seed.put("points", List.of());
        // JSON in einem Daten-Script: nur "<" muss maskiert werden, damit kein </script> entsteht
        String seedJson = Json.write(seed).replace("<", "\\u003c");

        String body = alertsHtml + "<div class=\"stats-root\" data-stats-root data-server-key=\"" + esc(sk) + "\">"
                + stats + noData + main + small
                + "<script type=\"application/json\" id=\"stats-seed\">" + seedJson + "</script></div>"
                + "<div class=\"stack stack-after\">" + healthHtml + "</div>";

        String sub = "<span class=\"mono\">" + esc(sk) + "</span> · " + esc(ctx.t("Stand", "Updated")) + " <span data-m=\"updated\">–</span>"
                + " · RX <span class=\"mono\" data-m=\"rx\">–</span> / TX <span class=\"mono\" data-m=\"tx\">–</span> kbps";
        return page(ctx, "stats", ctx.t("Server-Statistik", "Server stats"), sub, picker, body);
    }

    private static String smallChart(String key, String title, String aria) {
        return """
            <section class="card chart-card">
              <div class="card-head"><h2>%s</h2><div class="card-meta mono" data-readout="%s"></div></div>
              <svg class="chart chart-small" data-chart="%s" role="img" aria-label="%s"></svg>
            </section>
            """.formatted(esc(title), key, key, esc(aria));
    }

    // ---------------------------------------------------------------- Spielerdetail

    public static String playerNotFound(PageCtx ctx) {
        String body = card(null, null, empty(ctx.t("Diesen Spieler gibt es nicht", "This player does not exist"))
                + "<p><a class=\"btn\" href=\"/admin/players\">" + AdminIcons.back() + "<span>" + esc(ctx.t("Zur Spielerliste", "Back to players")) + "</span></a></p>");
        return page(ctx, "players", ctx.t("Spieler nicht gefunden", "Player not found"), "", "", body);
    }

    /** Alles, was die Spielerseite über den Bann hinaus zeigt. */
    public record Extras(
            List<ModerationRepository.Alt> alts,
            List<ModerationRepository.Evasion> evasion,
            ModerationRepository.Mute mute,
            List<ModerationRepository.TimelineEntry> timeline,
            List<ModerationRepository.NameEntry> names,
            List<ModerationRepository.Template> templates,
            String analyticsHtml
    ) {}

    public static String playerDetail(PageCtx ctx, PlayerView p, BanView ban, Extras x) {
        Lang l = ctx.lang();

        // Java-Spieler kommen mit ihrer UUID, Bedrock-Spieler (auch über Geyser) mit ihrer XUID
        boolean java = PlayerIds.isJava(p.xuid());
        String copy = java ? ctx.t("UUID kopieren", "Copy UUID") : ctx.t("XUID kopieren", "Copy XUID");
        String sub = """
            <span class="tag">%s</span>
            <span class="mono">%s</span>
            <button class="icon-btn" type="button" data-copy="%s" title="%s" aria-label="%s">%s</button>
            """.formatted(java ? "Java Edition" : "Bedrock Edition", esc(p.xuid()), esc(p.xuid()), esc(copy), esc(copy), AdminIcons.copy());

        String status = p.online()
                ? "<span class=\"status status-lg\">" + dot("on") + "<span>" + esc(ctx.t("Online auf ", "Online on ")) + "<b>" + esc(p.onlineServerKey()) + "</b></span></span>"
                : "<span class=\"status status-lg\">" + dot("off") + "<span class=\"muted\">Offline</span></span>";
        if (ban != null) status += "<span class=\"tag tag-danger\">" + esc(ctx.t("Gebannt", "Banned")) + "</span>";
        if (x.mute() != null) status += "<span class=\"tag tag-warn\">" + esc(ctx.t("Stummgeschaltet", "Muted")) + "</span>";

        StringBuilder left = new StringBuilder();

        if (!x.evasion().isEmpty()) {
            StringBuilder items = new StringBuilder();
            for (var e : x.evasion()) {
                items.append("<li>").append(esc("IP".equals(e.via()) ? ctx.t("Gleiche IP wie ", "Same IP as ") : ctx.t("Gleiches Gerät wie ", "Same device as ")))
                        .append("<a href=\"/admin/player?xuid=").append(esc(urlEncode(e.bannedXuid()))).append("\">")
                        .append(esc(e.bannedName() == null ? e.bannedXuid() : e.bannedName())).append("</a>")
                        .append(" <span class=\"muted mono\">#").append(e.banId()).append("</span></li>");
            }
            left.append(card(ctx.t("Mögliche Bann-Umgehung", "Possible ban evasion"), null,
                    "<ul class=\"plain\">" + items + "</ul>", "card-alert"));
        }

        long bans = x.timeline().stream().filter(e -> "BAN".equals(e.kind())).count();
        long warns = x.timeline().stream().filter(e -> "WARN".equals(e.kind())).count();
        long kicks = x.timeline().stream().filter(e -> "KICK".equals(e.kind())).count();
        String record = "<div><dt>" + esc(ctx.t("Akte", "Record")) + "</dt><dd>"
                + esc(bans + " " + ctx.t(bans == 1 ? "Bann" : "Bans", bans == 1 ? "ban" : "bans") + " · "
                + warns + " " + ctx.t(warns == 1 ? "Verwarnung" : "Verwarnungen", warns == 1 ? "warning" : "warnings") + " · "
                + kicks + " " + ctx.t(kicks == 1 ? "Kick" : "Kicks", kicks == 1 ? "kick" : "kicks")) + "</dd></div>";
        String formerNames = x.names().size() > 1
                ? "<div><dt>" + esc(ctx.t("Frühere Namen", "Former names")) + "</dt><dd>"
                + esc(String.join(", ", x.names().stream().skip(1).map(ModerationRepository.NameEntry::name).toList())) + "</dd></div>"
                : "";
        left.append(card(ctx.t("Überblick", "Overview"), null, """
            <dl class="facts">
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>Kills</dt><dd>%s</dd></div>
              <div><dt>Deaths</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
              %s
              %s
            </dl>
            """.formatted(
                esc(ctx.t("Spielzeit", "Playtime")), esc(formatSeconds(p.playtimeSeconds())),
                esc(num(l, p.kills())),
                esc(num(l, p.deaths())),
                esc(ctx.t("Zuletzt gesehen", "Last seen")), time(p.lastSeenIso(), true),
                esc(ctx.t("Status geändert", "Status changed")), time(p.onlineUpdatedIso(), true),
                record, formerNames)));
        left.append(x.analyticsHtml());

        if (ban != null) {
            String expires = ban.expiresAtIso() == null ? esc(ctx.t("Permanent", "Permanent")) : time(ban.expiresAtIso(), false);
            left.append(card(ctx.t("Aktiver Bann", "Active ban"), "<span class=\"mono\">#" + ban.banId() + "</span>", """
                <p class="ban-reason">%s</p>
                <dl class="facts">
                  <div><dt>%s</dt><dd>%s</dd></div>
                  <div><dt>%s</dt><dd>%s</dd></div>
                  <div><dt>%s</dt><dd>%s</dd></div>
                </dl>
                """.formatted(
                    esc(ban.reason()),
                    esc(ctx.t("Erstellt", "Created")), time(ban.createdAtIso(), false),
                    esc(ctx.t("Läuft ab", "Expires")), expires,
                    esc(ctx.t("Von", "By")), esc(ban.actor())
            ), "card-alert"));
        }

        left.append(card(ctx.t("Zeitleiste", "Timeline"), esc(ctx.t("Bans, Verwarnungen, Mutes, Kicks, Notizen, Namen", "Bans, warnings, mutes, kicks, notes, names")),
                timeline(ctx, x.timeline())));

        if (ctx.can("players.alts")) {
            StringBuilder rows = new StringBuilder();
            for (var a : x.alts()) {
                rows.append("<tr><td><a class=\"who\" href=\"/admin/player?xuid=").append(esc(urlEncode(a.xuid()))).append("\"><span class=\"who-name\">")
                        .append(esc(a.name() == null ? a.xuid() : a.name())).append("</span><span class=\"who-id mono\">").append(esc(a.xuid())).append("</span></a></td><td>")
                        .append(a.sameIp() ? "<span class=\"tag\">IP</span> " : "")
                        .append(a.sameDevice() ? "<span class=\"tag\">" + esc(ctx.t("Gerät", "Device")) + "</span>" : "")
                        .append("</td><td data-sort=\"").append(esc(a.lastSeenIso())).append("\">").append(time(a.lastSeenIso(), true)).append("</td><td>")
                        .append(a.banned() ? "<span class=\"tag tag-danger\">" + esc(ctx.t("Gebannt", "Banned")) + "</span>" : "").append("</td></tr>");
            }
            left.append(table(l, ctx.t("Zweitaccounts", "Alt accounts"), null, null, rows.toString(),
                    ctx.t("Keine anderen Accounts mit derselben IP oder demselben Gerät", "No other accounts with the same IP or device"),
                    ctx.t("Account", "Account"), ctx.t("Gemeinsam", "Shared"), ctx.t("Zuletzt gesehen", "Last seen"), "Status"));
        }

        // Eine Aktionsfläche mit Reitern statt fünf gestapelter Formulare
        List<String[]> tabs = new java.util.ArrayList<>();
        tabs.add(new String[]{"ban", ctx.t("Bann", "Ban"), banForm(ctx, p.xuid(), ban != null, x)});
        if (ctx.can("players.moderate")) {
            tabs.add(new String[]{"warn", ctx.t("Warnen", "Warn"), warnForm(ctx, p.xuid())});
            tabs.add(new String[]{"mute", ctx.t("Stumm", "Mute"), muteForm(ctx, p.xuid(), x.mute())});
            tabs.add(new String[]{"note", ctx.t("Notiz", "Note"), """
                <form class="stack" method="post" action="/admin/player/note">
                  <input type="hidden" name="xuid" value="%s">
                  %s
                  <button class="btn" type="submit">%s</button>
                </form>
                """.formatted(esc(p.xuid()),
                    field(ctx.t("Notiz für das Team", "Note for the team"), "<textarea class=\"input\" name=\"note\" rows=\"4\" maxlength=\"512\" required></textarea>",
                            ctx.t("Nur im Panel sichtbar", "Only visible in the panel")),
                    esc(ctx.t("Notiz speichern", "Save note")))});
        }
        if (ctx.can("server.commands")) tabs.add(new String[]{"live", "Live", liveActions(ctx, p)});

        String skin = "<img class=\"skin\" src=\"/admin/player/skin?xuid=" + esc(urlEncode(p.xuid()))
                + "\" alt=\"" + esc(ctx.t("Skin von ", "Skin of ") + p.name()) + "\" loading=\"lazy\" decoding=\"async\">";
        String right = card("Skin", "<span class=\"muted\">mc-api.io</span>", skin) + actionPanel(ctx, tabs);
        String body = "<div class=\"split\"><div class=\"split-main\">" + left + "</div><div class=\"split-side\">" + right + "</div></div>";
        String backBtn = "<a class=\"btn btn-ghost\" href=\"/admin/players\">" + AdminIcons.back() + "<span>" + esc(ctx.t("Alle Spieler", "All players")) + "</span></a>";
        return page(ctx, "players", p.name(), "<span class=\"sub-line\">" + sub + "</span><span class=\"sub-line\">" + status + "</span>", backBtn, body);
    }

    private static String timeline(PageCtx ctx, List<ModerationRepository.TimelineEntry> entries) {
        if (entries.isEmpty()) return empty(ctx.t("Noch keine Einträge", "No entries yet"));
        StringBuilder sb = new StringBuilder("<ol class=\"timeline\">");
        for (var e : entries) {
            String tone = switch (e.kind()) {
                case "BAN", "ENFORCED", "KICK" -> "danger";
                case "WARN", "MUTE" -> "warn";
                case "UNBAN", "UNMUTE" -> "ok";
                default -> "quiet";
            };
            String title = switch (e.kind()) {
                case "BAN" -> ctx.t("Gebannt", "Banned") + (e.extra() == null ? " · " + ctx.t("permanent", "permanent") : "");
                case "ENFORCED" -> ctx.t("Bann vom Server durchgesetzt", "Ban enforced by server");
                case "UNBAN" -> ctx.t("Bann aufgehoben", "Ban revoked");
                case "WARN" -> ctx.t("Verwarnt", "Warned");
                case "MUTE" -> ctx.t("Stummgeschaltet", "Muted") + (e.extra() == null ? " · " + ctx.t("bis auf Weiteres", "until further notice") : "");
                case "UNMUTE" -> ctx.t("Stummschaltung aufgehoben", "Unmuted");
                case "KICK" -> ctx.t("Gekickt", "Kicked");
                case "MESSAGE" -> ctx.t("Nachricht erhalten", "Received a message");
                case "NOTE" -> ctx.t("Notiz", "Note");
                case "NAME" -> ctx.t("Name geändert zu ", "Name changed to ") + e.text();
                default -> e.kind();
            };
            String until = e.extra() != null && ("BAN".equals(e.kind()) || "MUTE".equals(e.kind()))
                    ? " <span class=\"muted\">" + esc(ctx.t("bis ", "until ")) + time(e.extra(), false) + "</span>" : "";
            String text = "NAME".equals(e.kind()) || e.text() == null || e.text().isBlank() ? "" : "<p class=\"tl-text\">" + esc(e.text()) + "</p>";
            sb.append("<li class=\"tl tl-").append(tone).append("\"><div class=\"tl-head\"><span class=\"tl-title\">").append(esc(title)).append(until)
                    .append("</span><span class=\"tl-meta\">").append(e.actor() == null ? "" : esc(e.actor()) + " · ").append(time(e.atIso(), false))
                    .append("</span></div>").append(text).append("</li>");
        }
        return sb.append("</ol>").toString();
    }

    private static String banForm(PageCtx ctx, String xuid, boolean hasActiveBan, Extras x) {
        if (hasActiveBan) {
            if (!ctx.can("bans.unban")) return empty(ctx.t("Dir fehlt das Recht, Bans aufzuheben", "You may not revoke bans"));
            return """
                <form class="stack" method="post" action="/admin/player/unban" data-confirm="%s">
                  <input type="hidden" name="xuid" value="%s">
                  <p class="muted">%s</p>
                  <button class="btn btn-primary" type="submit">%s</button>
                </form>
                """.formatted(
                    esc(ctx.t("Bann wirklich aufheben?", "Really revoke this ban?")),
                    esc(xuid),
                    esc(ctx.t("Der Spieler kann danach sofort wieder beitreten.", "The player can join again right away.")),
                    esc(ctx.t("Bann aufheben", "Revoke ban")));
        }
        if (!ctx.can("bans.ban")) return empty(ctx.t("Dir fehlt das Recht zu bannen", "You may not ban players"));

        StringBuilder opts = new StringBuilder("<option value=\"\">" + esc(ctx.t("Ohne Vorlage", "No template")) + "</option>");
        for (var t : x.templates()) {
            opts.append("<option value=\"").append(t.id()).append("\">").append(esc(t.name())).append("</option>");
        }
        String templateField = x.templates().isEmpty() ? "" : field(ctx.t("Vorlage", "Template"),
                "<select class=\"input\" name=\"templateId\" data-template-select>" + opts + "</select>",
                ctx.t("Grund und Dauer kommen aus der Vorlage und steigen bei Wiederholung", "Reason and duration come from the template and escalate on repeat"));

        long unbannedAlts = x.alts().stream().filter(a -> !a.banned()).count();
        String altBox = !ctx.can("players.alts") ? "" : """
            <label class="check"><input type="checkbox" name="withIdentifiers" value="1"><span>%s</span></label>
            %s
            """.formatted(
                esc(ctx.t("IP und Gerät mitbannen", "Also ban IP and device")),
                unbannedAlts == 0 ? "" : "<label class=\"check\"><input type=\"checkbox\" name=\"withAlts\" value=\"1\"><span>"
                        + esc(ctx.t(unbannedAlts + " Zweitaccount(s) mitbannen", "Also ban " + unbannedAlts + " alt account(s)")) + "</span></label>");

        return """
            <form class="stack" method="post" action="/admin/player/ban" data-confirm="%s">
              <input type="hidden" name="xuid" value="%s">
              %s
              %s
              <div class="stack" data-manual-duration>
                %s
                <div class="chips" role="group" aria-label="%s">
                  <button type="button" class="chip" data-hours="1">1 h</button>
                  <button type="button" class="chip" data-hours="24">24 h</button>
                  <button type="button" class="chip" data-hours="168">7 d</button>
                  <button type="button" class="chip" data-hours="720">30 d</button>
                  <button type="button" class="chip" data-hours="">%s</button>
                </div>
              </div>
              %s
              <button class="btn btn-danger" type="submit">%s</button>
            </form>
            """.formatted(
                esc(ctx.t("Spieler wirklich bannen?", "Really ban this player?")),
                esc(xuid),
                templateField,
                field(ctx.t("Grund", "Reason"), "<input class=\"input\" name=\"reason\" maxlength=\"255\" data-reason-input required>",
                        x.templates().isEmpty() ? null : ctx.t("Mit Vorlage optional, wird angehängt", "Optional with a template, gets appended")),
                field(ctx.t("Dauer in Stunden", "Duration in hours"),
                        "<input class=\"input\" type=\"number\" name=\"hours\" min=\"1\" max=\"87600\" inputmode=\"numeric\" data-hours-input>",
                        ctx.t("Leer lassen für permanent", "Leave empty for permanent")),
                esc(ctx.t("Schnellauswahl Dauer", "Duration presets")),
                esc(ctx.t("Permanent", "Permanent")),
                altBox,
                esc(ctx.t("Bannen", "Ban player")));
    }

    private static String warnForm(PageCtx ctx, String xuid) {
        return """
            <form class="stack" method="post" action="/admin/player/warn">
              <input type="hidden" name="xuid" value="%s">
              %s
              <button class="btn" type="submit">%s</button>
            </form>
            """.formatted(esc(xuid),
                field(ctx.t("Verwarnung", "Warning"), "<input class=\"input\" name=\"reason\" maxlength=\"255\" required>",
                        ctx.t("Der Spieler sieht sie im Spiel, wenn er online ist", "The player sees it in game if online")),
                esc(ctx.t("Verwarnen", "Warn")));
    }

    private static String muteForm(PageCtx ctx, String xuid, ModerationRepository.Mute mute) {
        String muteForm;
        if (mute != null) {
            muteForm = """
                <form class="stack" method="post" action="/admin/player/unmute">
                  <input type="hidden" name="xuid" value="%s">
                  <p>%s <span class="muted">%s</span></p>
                  <button class="btn" type="submit">%s</button>
                </form>
                """.formatted(esc(xuid), esc(mute.reason()),
                    mute.expiresIso() == null ? esc(ctx.t("bis auf Weiteres", "until further notice")) : esc(ctx.t("bis ", "until ")) + time(mute.expiresIso(), false),
                    esc(ctx.t("Stummschaltung aufheben", "Unmute")));
        } else {
            muteForm = """
                <form class="stack" method="post" action="/admin/player/mute">
                  <input type="hidden" name="xuid" value="%s">
                  %s
                  %s
                  <div class="chips" role="group" aria-label="%s">
                    <button type="button" class="chip" data-hours="30">30 min</button>
                    <button type="button" class="chip" data-hours="60">1 h</button>
                    <button type="button" class="chip" data-hours="1440">1 d</button>
                    <button type="button" class="chip" data-hours="">%s</button>
                  </div>
                  <button class="btn" type="submit">%s</button>
                </form>
                """.formatted(esc(xuid),
                    field(ctx.t("Grund", "Reason"), "<input class=\"input\" name=\"reason\" maxlength=\"255\" required>", null),
                    field(ctx.t("Dauer in Minuten", "Duration in minutes"),
                            "<input class=\"input\" type=\"number\" name=\"minutes\" min=\"1\" max=\"525600\" inputmode=\"numeric\" data-hours-input>",
                            ctx.t("Leer lassen für bis auf Weiteres", "Leave empty for until further notice")),
                    esc(ctx.t("Schnellauswahl Dauer", "Duration presets")),
                    esc(ctx.t("Unbegrenzt", "Unlimited")),
                    esc(ctx.t("Stummschalten", "Mute")));
        }
        return muteForm;
    }

    /** Reiterleiste; ohne JavaScript stehen alle Formulare untereinander. */
    private static String actionPanel(PageCtx ctx, List<String[]> tabs) {
        StringBuilder bar = new StringBuilder();
        StringBuilder panels = new StringBuilder();
        boolean first = true;
        for (String[] t : tabs) {
            bar.append("<button type=\"button\" role=\"tab\" class=\"tab").append(first ? " on" : "").append("\" id=\"tab-").append(t[0])
                    .append("\" aria-controls=\"panel-").append(t[0]).append("\" aria-selected=\"").append(first).append("\">").append(esc(t[1])).append("</button>");
            panels.append("<div class=\"tab-panel\" role=\"tabpanel\" id=\"panel-").append(t[0]).append("\" aria-labelledby=\"tab-").append(t[0])
                    .append("\" data-tab-panel>").append(t[2]).append("</div>");
            first = false;
        }
        return "<section class=\"card action-panel\" data-tabs><div class=\"card-head\"><h2>" + esc(ctx.t("Aktionen", "Actions"))
                + "</h2></div><div class=\"tabs\" role=\"tablist\" aria-label=\"" + esc(ctx.t("Aktionen", "Actions")) + "\">" + bar + "</div>"
                + panels + "</section>";
    }

    private static String liveActions(PageCtx ctx, PlayerView p) {
        if (!p.online() || p.onlineServerKey() == null || p.onlineServerKey().isBlank()) {
            return empty(ctx.t("Kick und Direktnachricht gehen nur, solange der Spieler online ist",
                    "Kick and direct message only work while the player is online"));
        }
        return """
            <form class="stack" method="post" action="/admin/player/message">
              <input type="hidden" name="xuid" value="%s">
              <input type="hidden" name="serverKey" value="%s">
              %s
              <button class="btn" type="submit">%s<span>%s</span></button>
            </form>
            <hr>
            <form class="stack" method="post" action="/admin/player/kick" data-confirm="%s">
              <input type="hidden" name="xuid" value="%s">
              <input type="hidden" name="serverKey" value="%s">
              %s
              <button class="btn btn-danger" type="submit">%s</button>
            </form>
            """.formatted(
                esc(p.xuid()), esc(p.onlineServerKey()),
                field(ctx.t("Nachricht", "Message"), "<textarea class=\"input\" name=\"message\" rows=\"3\" maxlength=\"256\" required></textarea>", null),
                AdminIcons.send(), esc(ctx.t("Nachricht senden", "Send message")),
                esc(ctx.t("Spieler wirklich kicken?", "Really kick this player?")),
                esc(p.xuid()), esc(p.onlineServerKey()),
                field(ctx.t("Kick-Grund", "Kick reason"), "<input class=\"input\" name=\"reason\" maxlength=\"255\" required>", null),
                esc(ctx.t("Kicken", "Kick")));
    }
}
