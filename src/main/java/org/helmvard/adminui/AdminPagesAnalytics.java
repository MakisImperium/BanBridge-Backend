package org.helmvard.adminui;

import org.helmvard.repo.AnalyticsRepository.*;

import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import static org.helmvard.adminui.AdminUiUtil.*;
import static org.helmvard.adminui.Layout.*;

/**
 * Seiten "Analysen" und "Team" sowie die Analyse-Karten auf Spielerseite und Server-Statistik.
 *
 * <p>Diagramme entstehen hier als SVG mit Attributen und Klassen, ohne Inline-Styles und ohne Skript,
 * damit die CSP unverändert streng bleibt. Tooltips sind {@code <title>}-Elemente bzw. {@code title}-Attribute.</p>
 */
public final class AdminPagesAnalytics {

    private AdminPagesAnalytics() {}

    private static final String[] DAYS_DE = {"Mo", "Di", "Mi", "Do", "Fr", "Sa", "So"};
    private static final String[] DAYS_EN = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    // ================================================================ Analysen

    public static String analytics(PageCtx ctx, Overview o) {
        Lang l = ctx.lang();
        Kpis k = o.kpis();

        StringBuilder opts = new StringBuilder("<option value=\"\">" + esc(ctx.t("Alle Server", "All servers")) + "</option>");
        for (String key : o.serverKeys()) {
            opts.append("<option value=\"").append(esc(key)).append('"').append(key.equals(o.serverKey()) ? " selected" : "")
                    .append('>').append(esc(key)).append("</option>");
        }
        String picker = """
            <form method="get" action="/admin/analytics" class="picker" data-autosubmit>
              <select class="input" name="server" aria-label="%s">%s</select>
            </form>
            """.formatted(esc(ctx.t("Server wählen", "Choose server")), opts);

        long stickiness = k.active30d() == 0 ? 0 : Math.round(100.0 * k.active24h() / k.active30d());
        String stats = "<div class=\"stats stats-6\">"
                + stat(ctx.t("Online jetzt", "Online now"), esc(num(l, k.online())), null, null, true)
                + stat(ctx.t("Aktiv 24 h", "Active 24 h"), esc(num(l, k.active24h())), null, null, false)
                + stat(ctx.t("Aktiv 7 Tage", "Active 7 days"), esc(num(l, k.active7d())), null,
                esc(num(l, k.active30d()) + ctx.t(" in 30 Tagen", " in 30 days")), false)
                + stat(ctx.t("Neu 7 Tage", "New 7 days"), esc(num(l, k.new7d())), null, null, false)
                + stat(ctx.t("Ø Sitzung", "Avg session"), esc(formatSeconds(k.avgSessionSeconds())), null,
                esc(num(l, k.sessions7d()) + ctx.t(" Sitzungen in 7 Tagen", " sessions in 7 days")), false)
                + stat(ctx.t("Bindung", "Stickiness"), esc(stickiness + " %"), null,
                esc(ctx.t("Aktiv 24 h ÷ aktiv 30 Tage", "Active 24 h ÷ active 30 days")), false)
                + "</div>";

        String since = o.trackingSinceIso() == null
                ? "<span class=\"muted\">" + esc(ctx.t("Noch keine Sitzungen erfasst", "No sessions recorded yet")) + "</span>"
                : "<span class=\"muted\">" + esc(ctx.t("Sitzungen erfasst seit ", "Sessions recorded since ")) + "</span>" + time(o.trackingSinceIso(), false);

        String daily = card(ctx.t("Aktive und neue Spieler, 30 Tage", "Active and new players, 30 days"), since,
                dailyChart(ctx, o.days()) + "<div class=\"legend\"><span><span class=\"swatch s1\"></span>"
                        + esc(ctx.t("Aktiv", "Active")) + "</span><span><span class=\"swatch s0\"></span>"
                        + esc(ctx.t("Neu", "New")) + "</span></div>");

        String heatMeta = esc(ctx.t("Ø gleichzeitig aktive Spieler, letzte 4 Wochen", "Avg concurrent players, last 4 weeks"));
        int[] peak = peak(o.heatmap());
        if (peak != null) {
            heatMeta += " · " + esc(ctx.t("Spitze ", "Peak ") + dayName(l, peak[0]) + " " + peak[1] + ctx.t(" Uhr", ":00")
                    + " (Ø " + fmt1(l, o.heatmap()[peak[0]][peak[1]]) + ")");
        }
        String heat = card(ctx.t("Wann gespielt wird", "When people play"), heatMeta, heatmap(ctx, o.heatmap(), false));

        String popular = "<div class=\"grid-3\">" + popularity(ctx, o.popularity()) + "</div>";

        String cohorts = card(ctx.t("Wiederkehr nach Erstbesuch", "Return after first visit"),
                esc(ctx.t("Anteil, der N Tage später noch spielt", "Share still playing N days later")), cohortTable(ctx, o.cohorts()));
        String risky = card(ctx.t("Auffällige Spieler", "Players to watch"),
                esc(ctx.t("Nicht gebannt, aktiv in 7 Tagen", "Not banned, active in 7 days")), riskList(ctx, o.risky()));

        StringBuilder churnRows = new StringBuilder();
        for (Regular r : o.churn()) {
            churnRows.append("""
                <tr>
                  <td><a class="who" href="/admin/player?xuid=%s"><span class="who-name">%s</span><span class="who-id mono">%s</span></a></td>
                  <td class="num" data-sort="%d">%s</td>
                  <td data-sort="%s">%s</td>
                </tr>
                """.formatted(esc(urlEncode(r.xuid())), esc(r.name() == null ? r.xuid() : r.name()), esc(r.xuid()),
                    r.playtimeSeconds(), esc(formatSeconds(r.playtimeSeconds())), esc(r.lastSeenIso()), time(r.lastSeenIso(), true)));
        }
        String churn = table(l, ctx.t("Stammspieler, die wegbleiben", "Regulars who stopped playing"), null, null, churnRows.toString(),
                ctx.t("Keine: alle Stammspieler waren in den letzten 14 Tagen da", "None: every regular played in the last 14 days"),
                ctx.t("Spieler", "Player"), ctx.t("#Spielzeit", "#Playtime"), ctx.t("Zuletzt gesehen", "Last seen"));

        String body = stats + daily + heat + popular
                + "<div class=\"grid-2\">" + cohorts + risky + "</div>"
                + "<p class=\"muted note\">" + esc(ctx.t(
                "Stammspieler: mindestens 5 h Spielzeit, zuletzt vor 14 bis 60 Tagen da. Kennzahlen oben gelten fürs ganze Netzwerk, Diagramme für die Server-Auswahl.",
                "Regulars: at least 5 h playtime, last seen 14 to 60 days ago. Figures at the top cover the whole network, charts follow the server choice.")) + "</p>"
                + churn;
        return page(ctx, "analytics", ctx.t("Analysen", "Analytics"), "", picker, "<div class=\"stack\">" + body + "</div>");
    }

    private static String dailyChart(PageCtx ctx, List<Day> days) {
        Lang l = ctx.lang();
        // Breite etwa wie die Karte auf dem Desktop, damit die Achsenschrift nicht mitwächst
        int w = 1080, h = 220, padL = 36, padR = 4, padT = 8, padB = 22;
        int max = 1;
        for (Day d : days) max = Math.max(max, Math.max(d.active(), d.fresh()));
        int top = niceMax(max);
        double slot = (w - padL - padR) / (double) days.size();
        double plotH = h - padT - padB;
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern(l == Lang.EN ? "MMM d" : "dd.MM.", l == Lang.EN ? Locale.US : Locale.GERMANY);

        StringBuilder svg = new StringBuilder("<svg class=\"chart chart-bars\" viewBox=\"0 0 " + w + " " + h + "\" role=\"img\" aria-label=\""
                + esc(ctx.t("Aktive und neue Spieler pro Tag", "Active and new players per day")) + "\">");
        for (int i = 0; i <= 4; i++) {
            double y = padT + plotH - plotH * i / 4.0;
            svg.append("<line class=\"grid\" x1=\"").append(padL).append("\" x2=\"").append(w - padR).append("\" y1=\"").append(f1(y))
                    .append("\" y2=\"").append(f1(y)).append("\"/>")
                    .append("<text class=\"axis\" text-anchor=\"end\" x=\"").append(padL - 6).append("\" y=\"").append(f1(y + 4)).append("\">")
                    .append(top * i / 4).append("</text>");
        }
        for (int i = 0; i < days.size(); i++) {
            Day d = days.get(i);
            double x = padL + slot * i;
            double ha = plotH * d.active() / top, hn = plotH * d.fresh() / top;
            svg.append("<g class=\"day\"><title>").append(esc(d.date().format(fmt) + ": " + d.active() + ctx.t(" aktiv, ", " active, ")
                            + d.fresh() + ctx.t(" neu", " new"))).append("</title>")
                    .append("<rect class=\"hit\" x=\"").append(f1(x)).append("\" y=\"").append(padT).append("\" width=\"").append(f1(slot))
                    .append("\" height=\"").append(f1(plotH)).append("\"/>")
                    .append("<rect class=\"b-active\" x=\"").append(f1(x + slot * 0.15)).append("\" y=\"").append(f1(padT + plotH - ha))
                    .append("\" width=\"").append(f1(slot * 0.7)).append("\" height=\"").append(f1(ha)).append("\" rx=\"2\"/>")
                    .append("<rect class=\"b-new\" x=\"").append(f1(x + slot * 0.35)).append("\" y=\"").append(f1(padT + plotH - hn))
                    .append("\" width=\"").append(f1(slot * 0.3)).append("\" height=\"").append(f1(hn)).append("\" rx=\"1.5\"/></g>");
            if ((days.size() - 1 - i) % 7 == 0) { // vom heutigen Tag aus wöchentlich, damit nichts überlappt
                svg.append("<text class=\"axis\" text-anchor=\"middle\" x=\"").append(f1(x + slot / 2)).append("\" y=\"").append(h - 4).append("\">")
                        .append(esc(d.date().format(fmt))).append("</text>");
            }
        }
        return svg.append("</svg>").toString();
    }

    /** Wochentag × Stunde; {@code compact} für die Spielerseite. */
    static String heatmap(PageCtx ctx, double[][] v, boolean compact) {
        Lang l = ctx.lang();
        double max = 0;
        for (double[] row : v) for (double x : row) max = Math.max(max, x);
        if (max <= 0) return empty(ctx.t("Noch keine Sitzungen in diesem Zeitraum", "No sessions in this period yet"));

        StringBuilder g = new StringBuilder("<div class=\"heat").append(compact ? " heat-compact" : "").append("\" role=\"img\" aria-label=\"")
                .append(esc(ctx.t("Aktivität nach Wochentag und Uhrzeit", "Activity by weekday and hour"))).append("\">");
        g.append("<span></span>");
        for (int hr = 0; hr < 24; hr++) g.append("<span class=\"heat-hour\">").append(hr % 3 == 0 ? String.valueOf(hr) : "").append("</span>");
        for (int d = 0; d < 7; d++) {
            g.append("<span class=\"heat-day\">").append(esc(dayName(l, d))).append("</span>");
            for (int hr = 0; hr < 24; hr++) {
                double x = v[d][hr];
                int lv = x <= 0 ? 0 : (int) Math.max(1, Math.min(5, Math.ceil(x / max * 5)));
                String tip = dayName(l, d) + " " + hr + "–" + (hr + 1) + ctx.t(" Uhr: Ø ", ": avg ") + fmt1(l, x);
                g.append("<span class=\"heat-cell lv").append(lv).append("\" title=\"").append(esc(tip)).append("\"></span>");
            }
        }
        g.append("</div><div class=\"heat-legend\"><span>").append(esc(ctx.t("weniger", "less"))).append("</span>");
        for (int i = 0; i <= 5; i++) g.append("<span class=\"heat-cell lv").append(i).append("\"></span>");
        return g.append("<span>").append(esc(ctx.t("mehr", "more"))).append("</span></div>").toString();
    }

    private static String cohortTable(PageCtx ctx, List<Cohort> cohorts) {
        Lang l = ctx.lang();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern(l == Lang.EN ? "MMM d" : "dd.MM.", l == Lang.EN ? Locale.US : Locale.GERMANY);
        StringBuilder rows = new StringBuilder();
        for (Cohort c : cohorts) {
            rows.append("<tr><td>").append(esc(ctx.t("ab ", "from ") + c.weekStart().format(fmt))).append("</td><td class=\"num\">")
                    .append(esc(num(l, c.size()))).append("</td>")
                    .append(pctCell(c.size(), c.d1())).append(pctCell(c.size(), c.d7())).append(pctCell(c.size(), c.d30())).append("</tr>");
        }
        return """
            <div class="table-wrap"><table class="cohorts">
              <thead><tr><th scope="col">%s</th><th scope="col" class="num">%s</th><th scope="col" class="num">%s</th><th scope="col" class="num">%s</th><th scope="col" class="num">%s</th></tr></thead>
              <tbody>%s</tbody>
            </table></div>
            """.formatted(esc(ctx.t("Woche", "Week")), esc(ctx.t("Neu", "New")), esc(ctx.t("1 Tag", "1 day")),
                esc(ctx.t("7 Tage", "7 days")), esc(ctx.t("30 Tage", "30 days")), rows);
    }

    private static String pctCell(int size, Double pct) {
        if (size == 0 || pct == null) return "<td class=\"num muted\">–</td>";
        int lv = pct >= 50 ? 4 : pct >= 30 ? 3 : pct >= 15 ? 2 : pct > 0 ? 1 : 0;
        return "<td class=\"num\"><span class=\"pct lv" + lv + "\">" + Math.round(pct) + " %</span></td>";
    }

    private static String riskList(PageCtx ctx, List<RiskRow> rows) {
        if (rows.isEmpty()) return empty(ctx.t("Niemand mit erhöhtem Risiko", "Nobody with elevated risk"));
        StringBuilder ul = new StringBuilder("<ul class=\"risk-list\">");
        for (RiskRow r : rows) {
            Reason top = r.risk().reasons().isEmpty() ? null : r.risk().reasons().getFirst();
            ul.append("<li><span class=\"risk-score risk-").append(r.risk().level()).append("\">").append(r.risk().score()).append("</span>")
                    .append("<span class=\"risk-body\"><a href=\"/admin/player?xuid=").append(esc(urlEncode(r.xuid()))).append("\">")
                    .append(esc(r.name() == null ? r.xuid() : r.name())).append("</a><span class=\"muted\">")
                    .append(top == null ? "" : esc(ctx.t(top.de(), top.en()))).append("</span></span>")
                    .append(time(r.lastSeenIso(), true)).append("</li>");
        }
        return ul.append("</ul>").toString();
    }

    // ================================================================ Team

    /** Abschnitt "Moderation" unter dem Teamverzeichnis (nur mit team.view). */
    public static String teamSection(PageCtx ctx, Team t) {
        Lang l = ctx.lang();
        StringBuilder opts = new StringBuilder();
        for (int d : new int[]{7, 30, 90}) {
            opts.append("<option value=\"").append(d).append('"').append(d == t.days() ? " selected" : "").append('>')
                    .append(d).append(ctx.t(" Tage", " days")).append("</option>");
        }
        String picker = """
            <form method="get" action="/admin/team" class="picker" data-autosubmit>
              <select class="input" name="days" aria-label="%s">%s</select>
            </form>
            """.formatted(esc(ctx.t("Zeitraum", "Period")), opts);

        long punishments = t.rows().stream().mapToLong(ModRow::punishments).sum();
        long repeatPct = t.punishedPlayers() == 0 ? 0 : Math.round(100.0 * t.repeatPlayers() / t.punishedPlayers());
        String stats = "<div class=\"stats\">"
                + stat(ctx.t("Strafen", "Punishments"), esc(num(l, punishments)), null,
                esc(num(l, t.punishedPlayers()) + ctx.t(" Spieler betroffen", " players affected")), true)
                + stat(ctx.t("Wiederholungstäter", "Repeat offenders"), esc(repeatPct + " %"), null,
                esc(ctx.t("mehr als eine Strafe im Zeitraum", "more than one punishment in period")), false)
                + stat(ctx.t("Bans aufgehoben", "Bans revoked"), esc(pct(t.revokedBans(), t.bans()) + " %"), null,
                esc(num(l, t.revokedBans()) + ctx.t(" von ", " of ") + num(l, t.bans())), false)
                + stat(ctx.t("Permanente Bans", "Permanent bans"), esc(pct(t.permanentBans(), t.bans()) + " %"), null,
                esc(num(l, t.permanentBans()) + ctx.t(" von ", " of ") + num(l, t.bans())), false)
                + "</div>";

        StringBuilder rows = new StringBuilder();
        for (ModRow r : t.rows()) {
            String who = r.user().isEmpty() ? ctx.t("Spielserver / System", "Game server / system") : r.user();
            rows.append("<tr><td>").append(esc(who)).append("</td>")
                    .append(numCell(l, r.bans())).append(numCell(l, r.mutes())).append(numCell(l, r.warns())).append(numCell(l, r.kicks()))
                    .append(numCell(l, r.notes())).append(numCell(l, r.overturned()))
                    .append("<td class=\"num\" data-sort=\"").append(pct(r.overturned(), r.bans())).append("\">")
                    .append(r.bans() == 0 ? "–" : pct(r.overturned(), r.bans()) + " %").append("</td></tr>");
        }
        String table = table(l, ctx.t("Nach Teammitglied", "By team member"), null, null, rows.toString(),
                ctx.t("Im Zeitraum keine Moderation", "No moderation in this period"),
                ctx.t("Teammitglied", "Team member"), "#Bans", "#Mutes", ctx.t("#Verwarnungen", "#Warnings"), "#Kicks",
                ctx.t("#Notizen", "#Notes"), ctx.t("#Davon aufgehoben", "#Since revoked"), ctx.t("#Quote", "#Rate"));

        String reasons;
        if (t.topReasons().isEmpty()) {
            reasons = empty(ctx.t("Im Zeitraum keine Bans", "No bans in this period"));
        } else {
            long max = t.topReasons().getFirst().count();
            StringBuilder ul = new StringBuilder("<ul class=\"bar-list\">");
            for (ReasonCount rc : t.topReasons()) {
                ul.append("<li><span class=\"bar-label\">").append(esc(rc.reason())).append("</span><span class=\"num\">")
                        .append(esc(num(l, rc.count()))).append("</span>")
                        .append(meter(rc.count(), max)).append("</li>");
            }
            reasons = ul.append("</ul>").toString();
        }

        String body = stats + table + card(ctx.t("Häufigste Bann-Gründe", "Most common ban reasons"), null, reasons)
                + "<p class=\"muted note\">" + esc(ctx.t(
                "\"Davon aufgehoben\": Bans dieses Teammitglieds aus dem Zeitraum, die inzwischen wieder aufgehoben sind. Eine hohe Quote lohnt ein Gespräch, kein Urteil.",
                "\"Since revoked\": this member's bans from the period that have been lifted since. A high rate is a reason to talk, not a verdict.")) + "</p>";
        return "<section class=\"section stack\"><div class=\"section-head\"><h2>" + esc(ctx.t("Moderation", "Moderation")) + "</h2>"
                + picker + "</div>" + body + "</section>";
    }

    /** Moderationszahlen eines Teammitglieds der letzten 30 Tage, für dessen Profil. */
    public static String memberModeration(PageCtx ctx, Team t, String username) {
        Lang l = ctx.lang();
        ModRow r = t.rows().stream().filter(x -> x.user().equals(username)).findFirst().orElse(null);
        if (r == null) return card(ctx.t("Moderation, 30 Tage", "Moderation, 30 days"), null, empty(ctx.t("Keine Moderation in diesem Zeitraum", "No moderation in this period")));
        return card(ctx.t("Moderation, 30 Tage", "Moderation, 30 days"), null, """
            <dl class="facts">
              <div><dt>Bans</dt><dd>%s</dd></div>
              <div><dt>Mutes</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>Kicks</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
            </dl>
            """.formatted(esc(num(l, r.bans())), esc(num(l, r.mutes())), esc(ctx.t("Verwarnungen", "Warnings")), esc(num(l, r.warns())),
                esc(num(l, r.kicks())), esc(ctx.t("Notizen", "Notes")), esc(num(l, r.notes())),
                esc(ctx.t("Davon aufgehoben", "Since revoked")), esc(num(l, r.overturned()))));
    }

    /** Drei Karten: wo gespielt wird, beliebteste Welten, häufigste Befehle (30 Tage). */
    static String popularity(PageCtx ctx, Popularity p) {
        Lang l = ctx.lang();
        long totalSecs = p.servers().stream().mapToLong(Share::value).sum();
        StringBuilder srv = new StringBuilder();
        for (Share s : p.servers()) {
            srv.append(barItem(s.label(), true, pct(s.value(), totalSecs) + " % · " + formatSeconds(s.value()),
                    num(l, s.detail()) + ctx.t(" Spieler", " players"), s.value(), p.servers().getFirst().value()));
        }
        StringBuilder wld = new StringBuilder();
        for (Share s : p.worlds()) {
            wld.append(barItem(s.label(), false, formatSeconds(s.value()), s.sub(), s.value(), p.worlds().getFirst().value()));
        }
        StringBuilder cmd = new StringBuilder();
        for (Share s : p.commands()) {
            cmd.append(barItem("/" + s.label(), true, num(l, s.value()) + ctx.t("×", "×"),
                    s.detail() == 1 ? null : num(l, s.detail()) + ctx.t(" Server", " servers"), s.value(), p.commands().getFirst().value()));
        }
        String noData = ctx.t("Noch keine Daten. Kommt mit dem aktuellen Helmvard-Plugin.", "No data yet. Arrives with the current Helmvard plugin.");
        return card(ctx.t("Wo gespielt wird", "Where people play"), esc(ctx.t("Spielzeit, 30 Tage", "Playtime, 30 days")),
                srv.isEmpty() ? empty(ctx.t("Noch keine Sitzungen", "No sessions yet")) : "<ul class=\"bar-list\">" + srv + "</ul>")
                + card(ctx.t("Beliebteste Welten", "Most popular worlds"), esc(ctx.t("Aufenthalt, 30 Tage", "Time spent, 30 days")),
                wld.isEmpty() ? empty(noData) : "<ul class=\"bar-list\">" + wld + "</ul>")
                + card(ctx.t("Häufigste Befehle", "Most used commands"), esc(ctx.t("Aufrufe, 30 Tage", "Uses, 30 days")),
                cmd.isEmpty() ? empty(noData) : "<ul class=\"bar-list\">" + cmd + "</ul>");
    }

    private static String barItem(String label, boolean mono, String value, String sub, long v, long max) {
        return "<li><span class=\"bar-label" + (mono ? " mono" : "") + "\">" + esc(label)
                + (sub == null ? "" : " <span class=\"muted\">" + esc(sub) + "</span>") + "</span><span class=\"num\">"
                + esc(value) + "</span>" + meter(v, max) + "</li>";
    }

    private static long pct(long part, long whole) {
        return whole == 0 ? 0 : Math.round(100.0 * part / whole);
    }

    private static String numCell(Lang l, long n) {
        return "<td class=\"num\" data-sort=\"" + n + "\">" + esc(num(l, n)) + "</td>";
    }

    /** Waagerechter Balken als SVG, Breite über Attribut statt Inline-Style. */
    private static String meter(long value, long max) {
        double w = max <= 0 ? 0 : 100.0 * value / max;
        return "<svg class=\"meter\" viewBox=\"0 0 100 4\" preserveAspectRatio=\"none\" aria-hidden=\"true\"><rect class=\"meter-bg\" width=\"100\" height=\"4\"/>"
                + "<rect class=\"meter-fg\" width=\"" + f1(w) + "\" height=\"4\"/></svg>";
    }

    // ================================================================ Spielerseite

    public static String playerCards(PageCtx ctx, PlayerActivity a) {
        if (a == null) return "";
        Lang l = ctx.lang();
        Risk r = a.risk();

        String levelText = switch (r.level()) {
            case "high" -> ctx.t("Hoch", "High");
            case "mid" -> ctx.t("Mittel", "Medium");
            default -> ctx.t("Niedrig", "Low");
        };
        StringBuilder reasons = new StringBuilder();
        if (r.reasons().isEmpty()) {
            reasons.append(empty(ctx.t("Keine Auffälligkeiten", "Nothing unusual")));
        } else {
            reasons.append("<ul class=\"plain reasons\">");
            for (Reason x : r.reasons()) {
                reasons.append("<li><span class=\"mono muted\">+").append(x.points()).append("</span><span>")
                        .append(esc(ctx.t(x.de(), x.en()))).append("</span></li>");
            }
            reasons.append("</ul>");
        }
        String risk = card(ctx.t("Risiko", "Risk"), "<span class=\"tag " + ("high".equals(r.level()) ? "tag-danger" : "mid".equals(r.level()) ? "tag-warn" : "")
                + "\">" + esc(levelText) + "</span>", """
            <div class="risk-head"><span class="risk-score risk-%s risk-big">%d</span><span class="muted">%s</span></div>
            %s
            """.formatted(r.level(), r.score(), esc(ctx.t("von 100, aus Akte, Zweitaccounts und Spielwerten",
                "of 100, from record, alt accounts and game stats")), reasons), "");

        StringBuilder sessions = new StringBuilder();
        if (a.sessions().isEmpty()) {
            sessions.append(empty(ctx.t("Noch keine Sitzungen erfasst", "No sessions recorded yet")));
        } else {
            sessions.append("<ul class=\"plain sessions\">");
            for (SessionRow s : a.sessions()) {
                sessions.append("<li>").append(time(s.startedIso(), false)).append("<span class=\"mono\">").append(esc(s.serverKey())).append("</span>")
                        .append("<span class=\"num\">").append(s.open() ? "<span class=\"status\">" + dot("on") + esc(formatSeconds(s.seconds())) + "</span>"
                                : esc(formatSeconds(s.seconds()))).append("</span></li>");
            }
            sessions.append("</ul>");
        }
        String activity = card(ctx.t("Aktivität", "Activity"), esc(ctx.t("letzte 90 Tage", "last 90 days")), """
            <dl class="facts">
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd>%s</dd></div>
              <div><dt>%s</dt><dd class="mono">%s</dd></div>
            </dl>
            <div class="sub-block">%s</div>
            <div class="sub-block"><h3 class="sub-title">%s</h3>%s</div>
            """.formatted(
                esc(ctx.t("Sitzungen (30 Tage)", "Sessions (30 days)")), esc(num(l, a.sessions30d())),
                esc(ctx.t("Ø Sitzung", "Avg session")), esc(formatSeconds(a.avgSessionSeconds())),
                esc(ctx.t("Meistgespielt", "Most played")), esc(a.favoriteServer() == null ? "–" : a.favoriteServer()),
                heatmap(ctx, a.heatmap(), true),
                esc(ctx.t("Letzte Sitzungen", "Recent sessions")), sessions));
        return risk + activity;
    }

    // ================================================================ Server-Gesundheit

    public static String healthCard(PageCtx ctx, Health h) {
        Lang l = ctx.lang();
        String title = ctx.t("Ursachenanalyse", "Root cause analysis");
        String meta = esc(ctx.t("letzte 7 Tage", "last 7 days"));
        if (h.samples() < 20) {
            return card(title, meta, empty(ctx.t("Noch zu wenige Messwerte für eine Auswertung", "Not enough data for an analysis yet")));
        }

        StringBuilder insights = new StringBuilder("<ul class=\"plain insights\">");
        int maxSeen = h.bins().isEmpty() ? 0 : h.bins().getLast().hi();
        if (h.lowEvenWhenEmpty()) {
            insights.append(li(ctx.t("Die TPS liegt schon bei wenigen Spielern unter 18. Die Ursache liegt nicht an der Spielerzahl, sondern eher an Welt, Plugins oder Hardware.",
                    "TPS is below 18 even with few players. The cause is not the player count but rather the world, plugins or hardware.")));
        } else if (h.threshold() != null) {
            insights.append(li(ctx.t("Ab etwa " + h.threshold() + " Spielern fällt die TPS im Schnitt unter 18.",
                    "From about " + h.threshold() + " players, average TPS drops below 18.")));
        } else if (!h.bins().isEmpty()) {
            insights.append(li(ctx.t("Bis " + maxSeen + " Spieler hält der Server die TPS im Schnitt über 18.",
                    "Up to " + maxSeen + " players the server keeps average TPS above 18.")));
        }
        boolean anyLag = !h.dips().isEmpty() || h.bins().stream().anyMatch(b -> b.avgTps() < 18);
        if (h.correlation() != null && anyLag) {
            double r = h.correlation();
            String rs = " (r = " + fmt2(l, r) + ")";
            insights.append(li(r <= -0.5 ? ctx.t("Starker Zusammenhang zwischen Spielerzahl und Lag", "Strong link between player count and lag") + rs
                    : r <= -0.25 ? ctx.t("Mäßiger Zusammenhang zwischen Spielerzahl und Lag", "Moderate link between player count and lag") + rs
                    : ctx.t("Kaum Zusammenhang zwischen Spielerzahl und TPS: Lag hat hier meist andere Ursachen", "Little link between player count and TPS: lag mostly has other causes here") + rs));
        }
        if (h.dips().isEmpty()) {
            insights.append(li(ctx.t("Keine Einbrüche unter 15 TPS.", "No drops below 15 TPS.")));
        } else {
            long ram = h.dips().stream().filter(d -> "ram".equals(d.cause())).count();
            long cpu = h.dips().stream().filter(d -> "cpu".equals(d.cause())).count();
            long pl = h.dips().stream().filter(d -> "players".equals(d.cause())).count();
            String main = ram >= cpu && ram >= pl && ram > 0 ? ctx.t("meist RAM", "mostly RAM")
                    : cpu >= pl && cpu > 0 ? ctx.t("meist CPU", "mostly CPU")
                    : pl > 0 ? ctx.t("meist bei vielen Spielern", "mostly with many players")
                    : ctx.t("ohne klare Ursache in den Messwerten", "without a clear cause in the metrics");
            insights.append(li(ctx.t(h.dips().size() + " Einbrüche unter 15 TPS, " + main + ".",
                    h.dips().size() + " drops below 15 TPS, " + main + ".")));
        }
        insights.append("</ul>");

        StringBuilder dips = new StringBuilder();
        if (!h.dips().isEmpty()) {
            dips.append("<div class=\"table-wrap\"><table><thead><tr><th scope=\"col\">").append(esc(ctx.t("Beginn", "Start")))
                    .append("</th><th scope=\"col\" class=\"num\">").append(esc(ctx.t("Dauer", "Duration")))
                    .append("</th><th scope=\"col\" class=\"num\">").append(esc(ctx.t("Tiefste TPS", "Lowest TPS")))
                    .append("</th><th scope=\"col\" class=\"num\">").append(esc(ctx.t("Ø Spieler", "Avg players")))
                    .append("</th><th scope=\"col\" class=\"num\">CPU</th><th scope=\"col\" class=\"num\">RAM</th><th scope=\"col\">")
                    .append(esc(ctx.t("Vermutete Ursache", "Likely cause"))).append("</th></tr></thead><tbody>");
            for (Dip d : h.dips()) {
                long secs = Math.max(15, Duration.between(d.start(), d.end()).toSeconds());
                dips.append("<tr><td>").append(time(d.start().toString(), false)).append("</td><td class=\"num\">").append(esc(formatSeconds(secs)))
                        .append("</td><td class=\"num\">").append(esc(fmt1(l, d.minTps()))).append("</td><td class=\"num\">")
                        .append(esc(fmt1(l, d.avgPlayers()))).append("</td><td class=\"num\">")
                        .append(d.maxCpu() == null ? "–" : Math.round(d.maxCpu() * 100) + " %").append("</td><td class=\"num\">")
                        .append(d.maxRamPct() == null ? "–" : Math.round(d.maxRamPct()) + " %").append("</td><td>")
                        .append(esc(causeText(ctx, d.cause()))).append("</td></tr>");
            }
            dips.append("</tbody></table></div>");
        }

        String chart = h.bins().isEmpty() ? "" : "<div class=\"sub-block\"><h3 class=\"sub-title\">"
                + esc(ctx.t("Ø TPS nach Spielerzahl", "Avg TPS by player count")) + "</h3>" + binChart(ctx, h.bins()) + "</div>";
        return card(title, meta, insights + chart + (dips.isEmpty() ? "" : "<div class=\"sub-block\"><h3 class=\"sub-title\">"
                + esc(ctx.t("Einbrüche unter 15 TPS", "Drops below 15 TPS")) + "</h3>" + dips + "</div>"));
    }

    private static String binChart(PageCtx ctx, List<Bin> bins) {
        Lang l = ctx.lang();
        int w = 1080, h = 200, padL = 32, padR = 4, padT = 8, padB = 22;
        double plotH = h - padT - padB, slot = (w - padL - padR) / (double) bins.size(), bw = Math.min(slot * 0.7, 72);
        StringBuilder svg = new StringBuilder("<svg class=\"chart chart-bars\" viewBox=\"0 0 " + w + " " + h + "\" role=\"img\" aria-label=\""
                + esc(ctx.t("Durchschnittliche TPS nach Spielerzahl", "Average TPS by player count")) + "\">");
        for (int v = 0; v <= 20; v += 5) {
            double y = padT + plotH - plotH * v / 20.0;
            svg.append("<line class=\"grid\" x1=\"").append(padL).append("\" x2=\"").append(w - padR).append("\" y1=\"").append(f1(y))
                    .append("\" y2=\"").append(f1(y)).append("\"/><text class=\"axis\" text-anchor=\"end\" x=\"").append(padL - 6)
                    .append("\" y=\"").append(f1(y + 4)).append("\">").append(v).append("</text>");
        }
        for (int i = 0; i < bins.size(); i++) {
            Bin b = bins.get(i);
            double tps = Math.min(20, b.avgTps()), bh = plotH * tps / 20.0, x = padL + slot * i;
            String tone = b.avgTps() >= 18 ? "ok" : b.avgTps() >= 15 ? "warn" : "bad";
            String label = b.lo() == b.hi() ? String.valueOf(b.lo()) : b.lo() + "–" + b.hi();
            svg.append("<g><title>").append(esc(label + ctx.t(" Spieler: Ø ", " players: avg ") + fmt1(l, b.avgTps()) + " TPS (" + b.samples()
                            + ctx.t(" Messwerte)", " samples)"))).append("</title><rect class=\"tps-").append(tone).append("\" x=\"")
                    .append(f1(x + (slot - bw) / 2)).append("\" y=\"").append(f1(padT + plotH - bh)).append("\" width=\"").append(f1(bw))
                    .append("\" height=\"").append(f1(bh)).append("\" rx=\"2\"/></g><text class=\"axis\" text-anchor=\"middle\" x=\"")
                    .append(f1(x + slot / 2)).append("\" y=\"").append(h - 4).append("\">").append(esc(label)).append("</text>");
        }
        return svg.append("</svg>").toString();
    }

    private static String causeText(PageCtx ctx, String cause) {
        return switch (cause) {
            case "ram" -> ctx.t("RAM fast voll", "RAM almost full");
            case "cpu" -> ctx.t("CPU ausgelastet", "CPU saturated");
            case "players" -> ctx.t("Viele Spieler", "Many players");
            default -> ctx.t("Unklar (Welt, Redstone, Plugins)", "Unclear (world, redstone, plugins)");
        };
    }

    // ================================================================ Hilfen

    private static String li(String text) {
        return "<li>" + esc(text) + "</li>";
    }

    private static String dayName(Lang l, int d) {
        return (l == Lang.EN ? DAYS_EN : DAYS_DE)[d];
    }

    /** Wochentag und Stunde mit dem höchsten Wert, null wenn alles 0 ist. */
    static int[] peak(double[][] v) {
        int[] best = null;
        double max = 0;
        for (int d = 0; d < 7; d++) for (int h = 0; h < 24; h++) if (v[d][h] > max) {
            max = v[d][h];
            best = new int[]{d, h};
        }
        return best;
    }

    static int niceMax(int v) {
        if (v <= 4) return 4;
        double raw = v / 4.0, pow = Math.pow(10, Math.floor(Math.log10(raw)));
        for (double m : new double[]{1, 2, 2.5, 5, 10}) if (m * pow >= raw) return (int) Math.ceil(m * pow * 4);
        return (int) Math.ceil(raw) * 4;
    }

    private static String f1(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmt1(Lang l, double v) {
        return String.format(l == Lang.EN ? Locale.US : Locale.GERMANY, "%.1f", v);
    }

    private static String fmt2(Lang l, double v) {
        return String.format(l == Lang.EN ? Locale.US : Locale.GERMANY, "%.2f", v);
    }
}
