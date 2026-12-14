package org.helmvard.repo;

import org.helmvard.Db;
import org.helmvard.adminui.AdminUiUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Auswertungen für die Seiten "Analysen" und "Team", die Spielerseite und die Ursachenanalyse der Server-Statistik.
 *
 * <p>SQL holt Rohdaten, die Rechnungen sind statische Funktionen ohne Datenbank (getestet in {@code UnitTests}).
 * Tagesgrenzen und Heatmap gelten in der konfigurierten Zeitzone.</p>
 */
public final class AnalyticsRepository {

    /** Sitzungen bleiben gut ein Jahr, damit Vergleiche über Monate möglich sind. */
    public static final int SESSION_KEEP_DAYS = 400;

    private static final String ACTIVE_BAN = "b.revoked_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > CURRENT_TIMESTAMP(3))";

    private final Db db;
    private final ZoneId zone;

    public AnalyticsRepository(Db db, ZoneId zone) {
        this.db = db;
        this.zone = zone;
    }

    // ================================================================ Typen

    public record Span(String xuid, Instant start, Instant end) {}

    public record Kpis(long online, long active24h, long active7d, long active30d, long new7d, long sessions7d, long avgSessionSeconds) {}

    public record Day(LocalDate date, int active, int fresh) {}

    /** Wiederkehr in Prozent der Spieler, die alt genug dafür sind; null = Kohorte noch zu jung. */
    public record Cohort(LocalDate weekStart, int size, Double d1, Double d7, Double d30) {}

    public record Regular(String xuid, String name, long playtimeSeconds, String lastSeenIso) {}

    public record Overview(Kpis kpis, List<Day> days, double[][] heatmap, List<Cohort> cohorts, List<Regular> churn,
                           List<RiskRow> risky, String trackingSinceIso, List<String> serverKeys, String serverKey, Popularity popularity) {}

    /** Ein Balken der Beliebtheit: {@code value} ist die Größe, {@code detail} eine Zusatzzahl (z. B. Spieler). */
    public record Share(String label, String sub, long value, long detail) {}

    public record Popularity(List<Share> servers, List<Share> worlds, List<Share> commands) {}

    public record RiskInput(long bans, long warns90, long mutes90, long kicks90, long alts, long altsBanned, long evasions,
                            long kills, long deaths, Instant firstSeen) {}

    public record Reason(int points, String de, String en) {}

    public record Risk(int score, List<Reason> reasons) {
        /** high ab 60, mid ab 30, sonst low. */
        public String level() {
            return score >= 60 ? "high" : score >= 30 ? "mid" : "low";
        }
    }

    public record RiskRow(String xuid, String name, String lastSeenIso, Risk risk) {}

    public record SessionRow(String serverKey, String startedIso, String endedIso, long seconds, boolean open) {}

    public record PlayerActivity(Risk risk, double[][] heatmap, List<SessionRow> sessions, long sessions30d,
                                 long avgSessionSeconds, String favoriteServer) {}

    public record MetricPoint(Instant at, Integer players, Double tps, Double cpu, Integer ramUsedMb, Integer ramMaxMb) {}

    public record Bin(int lo, int hi, double avgTps, int samples) {}

    /** cause: ram, cpu, players oder unknown. */
    public record Dip(Instant start, Instant end, double minTps, double avgPlayers, Double maxCpu, Double maxRamPct, String cause) {}

    /** threshold: ab dieser Spielerzahl liegt die TPS im Schnitt unter 18; null = kein solcher Punkt. */
    public record Health(List<Bin> bins, Integer threshold, Double correlation, List<Dip> dips, int samples, boolean lowEvenWhenEmpty) {}

    /** overturned: eigene Bans aus dem Zeitraum, die inzwischen aufgehoben sind. */
    public record ModRow(String user, long bans, long mutes, long warns, long kicks, long notes, long overturned) {
        public long punishments() {
            return bans + mutes + warns + kicks;
        }
    }

    public record ReasonCount(String reason, long count) {}

    public record Team(int days, List<ModRow> rows, long bans, long revokedBans, long permanentBans,
                       long punishedPlayers, long repeatPlayers, List<ReasonCount> topReasons) {}

    // ================================================================ Analysen-Seite

    public Overview overview(String serverKeyOrNull) throws Exception {
        List<String> keys = serverKeys();
        String sk = (serverKeyOrNull != null && keys.contains(serverKeyOrNull)) ? serverKeyOrNull : null;

        Instant now = Instant.now();
        LocalDate today = LocalDate.now(zone);
        LocalDate firstDay = today.minusDays(29);
        Instant from30 = firstDay.atStartOfDay(zone).toInstant();
        Instant from28 = now.minus(Duration.ofDays(28));

        List<Span> spans = spans(sk, null, from30, now);
        int[] active = dailyActive(spans, zone, firstDay, 30);
        int[] fresh = dailyCounts(firstSeenSince(from30), zone, firstDay, 30);
        List<Day> days = new ArrayList<>(30);
        for (int i = 0; i < 30; i++) days.add(new Day(firstDay.plusDays(i), active[i], fresh[i]));

        List<Span> heatSpans = spans.stream().filter(s -> s.end().isAfter(from28)).toList();
        double[][] heat = heatmap(heatSpans, zone, from28, now);

        LocalDate cohortStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(7);
        List<Cohort> cohorts = cohorts(firstAndLastSeenSince(cohortStart.atStartOfDay(zone).toInstant()), zone, now, cohortStart, 8);

        return new Overview(kpis(sk), days, heat, cohorts, churnRegulars(), riskyPlayers(), trackingSince(), keys, sk, popularity(30));
    }

    private Kpis kpis(String sk) throws Exception {
        try (Connection c = db.getConnection()) {
            long online, a1, a7, a30, n7;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COALESCE(SUM(online=1),0), " +
                            "COALESCE(SUM(last_seen_at > CURRENT_TIMESTAMP(3) - INTERVAL 1 DAY),0), " +
                            "COALESCE(SUM(last_seen_at > CURRENT_TIMESTAMP(3) - INTERVAL 7 DAY),0), " +
                            "COALESCE(SUM(last_seen_at > CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY),0), " +
                            "COALESCE(SUM(first_seen_at > CURRENT_TIMESTAMP(3) - INTERVAL 7 DAY),0) FROM players");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                online = rs.getLong(1);
                a1 = rs.getLong(2);
                a7 = rs.getLong(3);
                a30 = rs.getLong(4);
                n7 = rs.getLong(5);
            }
            String sql = "SELECT COUNT(*), COALESCE(AVG(TIMESTAMPDIFF(SECOND, started_at, COALESCE(ended_at, last_seen_at))),0) " +
                    "FROM player_sessions WHERE started_at > CURRENT_TIMESTAMP(3) - INTERVAL 7 DAY" + (sk == null ? "" : " AND server_key=?");
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                if (sk != null) ps.setString(1, sk);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return new Kpis(online, a1, a7, a30, n7, rs.getLong(1), Math.round(rs.getDouble(2)));
                }
            }
        }
    }

    public List<String> serverKeys() throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT server_key FROM servers ORDER BY server_key");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private String trackingSince() throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT MIN(started_at) FROM player_sessions");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? AdminUiUtil.toIsoNullable(rs.getTimestamp(1)) : null;
        }
    }

    private List<Span> spans(String serverKey, String xuid, Instant from, Instant to) throws Exception {
        StringBuilder sql = new StringBuilder(
                "SELECT xuid, started_at, COALESCE(ended_at, last_seen_at) FROM player_sessions WHERE last_seen_at >= ? AND started_at < ?");
        if (serverKey != null) sql.append(" AND server_key=?");
        if (xuid != null) sql.append(" AND xuid=?");
        sql.append(" LIMIT 300000");
        List<Span> out = new ArrayList<>();
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int i = 1;
            ps.setTimestamp(i++, Timestamp.from(from));
            ps.setTimestamp(i++, Timestamp.from(to));
            if (serverKey != null) ps.setString(i++, serverKey);
            if (xuid != null) ps.setString(i, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Span(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant()));
            }
        }
        return out;
    }

    private List<Instant> firstSeenSince(Instant from) throws Exception {
        List<Instant> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT first_seen_at FROM players WHERE first_seen_at >= ? LIMIT 500000")) {
            ps.setTimestamp(1, Timestamp.from(from));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getTimestamp(1).toInstant());
            }
        }
        return out;
    }

    private List<Instant[]> firstAndLastSeenSince(Instant from) throws Exception {
        List<Instant[]> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT first_seen_at, COALESCE(last_seen_at, first_seen_at) FROM players WHERE first_seen_at >= ? LIMIT 500000")) {
            ps.setTimestamp(1, Timestamp.from(from));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Instant[]{rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant()});
            }
        }
        return out;
    }

    /** Stammspieler (mindestens 5 h gespielt), die seit 14 bis 60 Tagen nicht mehr da waren und nicht gebannt sind. */
    private List<Regular> churnRegulars() throws Exception {
        List<Regular> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT p.xuid, p.last_name, s.playtime_seconds, p.last_seen_at FROM players p " +
                             "JOIN player_stats s ON s.xuid = p.xuid " +
                             "WHERE s.playtime_seconds >= 18000 " +
                             "AND p.last_seen_at < CURRENT_TIMESTAMP(3) - INTERVAL 14 DAY " +
                             "AND p.last_seen_at > CURRENT_TIMESTAMP(3) - INTERVAL 60 DAY " +
                             "AND NOT EXISTS (SELECT 1 FROM bans b WHERE b.xuid = p.xuid AND " + ACTIVE_BAN + ") " +
                             "ORDER BY s.playtime_seconds DESC LIMIT 200");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Regular(rs.getString(1), rs.getString(2), rs.getLong(3), AdminUiUtil.toIsoNullable(rs.getTimestamp(4))));
            }
        }
        return out;
    }

    // ================================================================ Beliebtheit

    /** Was in den letzten {@code days} Tagen beliebt war: Server nach Spielzeit, Welten nach Zeit, Befehle nach Nutzung. */
    public Popularity popularity(int days) throws Exception {
        List<Share> servers = new ArrayList<>(), worlds = new ArrayList<>(), cmds = new ArrayList<>();
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT server_key, SUM(TIMESTAMPDIFF(SECOND, started_at, COALESCE(ended_at, last_seen_at))), COUNT(DISTINCT xuid) " +
                            "FROM player_sessions WHERE started_at > CURRENT_TIMESTAMP(3) - INTERVAL ? DAY GROUP BY server_key ORDER BY 2 DESC LIMIT 20")) {
                ps.setInt(1, days);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) servers.add(new Share(rs.getString(1), null, rs.getLong(2), rs.getLong(3)));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT world, server_key, SUM(seconds) FROM usage_worlds WHERE day > CURRENT_DATE - INTERVAL ? DAY " +
                            "GROUP BY server_key, world ORDER BY 3 DESC LIMIT 12")) {
                ps.setInt(1, days);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) worlds.add(new Share(rs.getString(1), rs.getString(2), rs.getLong(3), 0));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT command, SUM(uses), COUNT(DISTINCT server_key) FROM usage_commands WHERE day > CURRENT_DATE - INTERVAL ? DAY " +
                            "GROUP BY command ORDER BY 2 DESC LIMIT 15")) {
                ps.setInt(1, days);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) cmds.add(new Share(rs.getString(1), null, rs.getLong(2), rs.getLong(3)));
                }
            }
        }
        return new Popularity(servers, worlds, cmds);
    }

    // ================================================================ Risiko

    private static final String RISK_SQL =
            "SELECT p.xuid, p.last_name, p.first_seen_at, p.last_seen_at, " +
                    "(SELECT COUNT(*) FROM bans b WHERE b.xuid = p.xuid), " +
                    "(SELECT COUNT(*) FROM player_actions a WHERE a.xuid = p.xuid AND a.action_type = 'WARN' AND a.created_at > CURRENT_TIMESTAMP(3) - INTERVAL 90 DAY), " +
                    "(SELECT COUNT(*) FROM player_actions a WHERE a.xuid = p.xuid AND a.action_type = 'MUTE' AND a.created_at > CURRENT_TIMESTAMP(3) - INTERVAL 90 DAY), " +
                    "(SELECT COUNT(*) FROM player_actions a WHERE a.xuid = p.xuid AND a.action_type = 'KICK' AND a.created_at > CURRENT_TIMESTAMP(3) - INTERVAL 90 DAY), " +
                    "(SELECT COUNT(*) FROM players o WHERE o.xuid <> p.xuid AND ((p.last_ip IS NOT NULL AND o.last_ip = p.last_ip) OR (p.last_hwid IS NOT NULL AND o.last_hwid = p.last_hwid))), " +
                    "(SELECT COUNT(*) FROM players o WHERE o.xuid <> p.xuid AND ((p.last_ip IS NOT NULL AND o.last_ip = p.last_ip) OR (p.last_hwid IS NOT NULL AND o.last_hwid = p.last_hwid)) " +
                    "   AND EXISTS (SELECT 1 FROM bans b WHERE b.xuid = o.xuid AND " + ACTIVE_BAN + ")), " +
                    "(SELECT COUNT(DISTINCT b.ban_id) FROM ban_targets t JOIN bans b ON b.ban_id = t.ban_id WHERE b.xuid <> p.xuid AND " + ACTIVE_BAN +
                    "   AND ((t.target_type = 'IP' AND t.target_value = p.last_ip) OR (t.target_type = 'HWID' AND t.target_value = p.last_hwid))), " +
                    "COALESCE(s.kills, 0), COALESCE(s.deaths, 0) " +
                    "FROM players p LEFT JOIN player_stats s ON s.xuid = p.xuid ";

    private static RiskRow riskRow(ResultSet rs, Instant now) throws Exception {
        RiskInput in = new RiskInput(rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9), rs.getLong(10),
                rs.getLong(11), rs.getLong(12), rs.getLong(13), rs.getTimestamp(3).toInstant());
        return new RiskRow(rs.getString(1), rs.getString(2), AdminUiUtil.toIsoNullable(rs.getTimestamp(4)), risk(in, now));
    }

    /** Die auffälligsten nicht gebannten Spieler der letzten 7 Tage (ab Risiko 30). */
    private List<RiskRow> riskyPlayers() throws Exception {
        List<RiskRow> out = new ArrayList<>();
        Instant now = Instant.now();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(RISK_SQL +
                     "WHERE p.last_seen_at > CURRENT_TIMESTAMP(3) - INTERVAL 7 DAY " +
                     "AND NOT EXISTS (SELECT 1 FROM bans b WHERE b.xuid = p.xuid AND " + ACTIVE_BAN + ") " +
                     "ORDER BY p.last_seen_at DESC LIMIT 3000");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                RiskRow r = riskRow(rs, now);
                if (r.risk().score() >= 30) out.add(r);
            }
        }
        out.sort(Comparator.comparingInt((RiskRow r) -> r.risk().score()).reversed());
        return out.size() > 25 ? out.subList(0, 25) : out;
    }

    public static Risk risk(RiskInput in, Instant now) {
        List<Reason> r = new ArrayList<>();
        if (in.evasions() > 0) {
            r.add(new Reason(40, "Nutzt IP oder Gerät eines gebannten Accounts", "Uses the IP or device of a banned account"));
        } else if (in.altsBanned() > 0) {
            r.add(new Reason(25, in.altsBanned() + " gebannte(r) Zweitaccount(s)", in.altsBanned() + " banned alt account(s)"));
        }
        if (in.bans() > 0) {
            r.add(new Reason((int) Math.min(40, 20 * in.bans()), in.bans() + " frühere(r) Bann(s)", in.bans() + " previous ban(s)"));
        }
        long pun = in.warns90() * 8 + in.mutes90() * 12 + in.kicks90() * 6;
        if (pun > 0) {
            List<String> de = new ArrayList<>(), en = new ArrayList<>();
            if (in.warns90() > 0) { de.add(in.warns90() + " Verwarnung(en)"); en.add(in.warns90() + " warning(s)"); }
            if (in.mutes90() > 0) { de.add(in.mutes90() + " Mute(s)"); en.add(in.mutes90() + " mute(s)"); }
            if (in.kicks90() > 0) { de.add(in.kicks90() + " Kick(s)"); en.add(in.kicks90() + " kick(s)"); }
            r.add(new Reason((int) Math.min(30, pun), "In 90 Tagen: " + String.join(", ", de), "Last 90 days: " + String.join(", ", en)));
        }
        long others = Math.max(0, in.alts() - in.altsBanned());
        if (others > 0) {
            r.add(new Reason((int) Math.min(9, 3 * others), others + " weitere(r) Account(s) mit gleicher IP oder gleichem Gerät",
                    others + " other account(s) with the same IP or device"));
        }
        if (in.kills() >= 30 && in.kills() >= 4.0 * Math.max(1, in.deaths())) {
            double kd = in.kills() / (double) Math.max(1, in.deaths());
            r.add(new Reason(15,
                    String.format(Locale.GERMANY, "Auffällige K/D: %.1f bei %d Kills", kd, in.kills()),
                    String.format(Locale.ENGLISH, "Unusual K/D: %.1f with %d kills", kd, in.kills())));
        }
        long ageDays = Duration.between(in.firstSeen(), now).toDays();
        if (ageDays < 3) {
            r.add(new Reason(10, "Neues Konto (" + ageDays + " Tage)", "New account (" + ageDays + " days)"));
        }
        int score = (int) Math.min(100, r.stream().mapToInt(Reason::points).sum());
        r.sort(Comparator.comparingInt(Reason::points).reversed());
        return new Risk(score, r);
    }

    // ================================================================ Spielerseite

    public PlayerActivity player(String xuid) throws Exception {
        Instant now = Instant.now();
        Risk risk = null;
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(RISK_SQL + "WHERE p.xuid = ?")) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) risk = riskRow(rs, now).risk();
            }
        }
        if (risk == null) return null;

        Instant from90 = now.minus(Duration.ofDays(90));
        double[][] heat = heatmap(spans(null, xuid, from90, now), zone, from90, now);

        List<SessionRow> sessions = new ArrayList<>();
        long count30 = 0, avg30 = 0;
        String favorite = null;
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT server_key, started_at, COALESCE(ended_at, last_seen_at), ended_at IS NULL FROM player_sessions " +
                            "WHERE xuid = ? ORDER BY started_at DESC LIMIT 10")) {
                ps.setString(1, xuid);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Instant a = rs.getTimestamp(2).toInstant(), b = rs.getTimestamp(3).toInstant();
                        sessions.add(new SessionRow(rs.getString(1), a.toString(), b.toString(),
                                Math.max(0, Duration.between(a, b).toSeconds()), rs.getBoolean(4)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*), COALESCE(AVG(TIMESTAMPDIFF(SECOND, started_at, COALESCE(ended_at, last_seen_at))),0) " +
                            "FROM player_sessions WHERE xuid = ? AND started_at > CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY")) {
                ps.setString(1, xuid);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    count30 = rs.getLong(1);
                    avg30 = Math.round(rs.getDouble(2));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT server_key FROM player_sessions WHERE xuid = ? AND started_at > CURRENT_TIMESTAMP(3) - INTERVAL 90 DAY " +
                            "GROUP BY server_key ORDER BY SUM(TIMESTAMPDIFF(SECOND, started_at, COALESCE(ended_at, last_seen_at))) DESC LIMIT 1")) {
                ps.setString(1, xuid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) favorite = rs.getString(1);
                }
            }
        }
        return new PlayerActivity(risk, heat, sessions, count30, avg30, favorite);
    }

    // ================================================================ Team

    public Team team(int days) throws Exception {
        Timestamp since = Timestamp.from(Instant.now().minus(Duration.ofDays(days)));
        Map<String, long[]> acc = new LinkedHashMap<>(); // bans, mutes, warns, kicks, notes, overturned
        long bans = 0, revoked = 0, permanent = 0;

        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COALESCE(actor_username, ''), COUNT(*), SUM(revoked_at IS NOT NULL), SUM(expires_at IS NULL) " +
                            "FROM bans WHERE created_at > ? GROUP BY 1")) {
                ps.setTimestamp(1, since);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long[] a = acc.computeIfAbsent(rs.getString(1), k -> new long[6]);
                        a[0] += rs.getLong(2);
                        a[5] += rs.getLong(3);
                        bans += rs.getLong(2);
                        revoked += rs.getLong(3);
                        permanent += rs.getLong(4);
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COALESCE(actor_username, ''), action_type, COUNT(*) FROM player_actions " +
                            "WHERE created_at > ? AND action_type IN ('MUTE','WARN','KICK','NOTE') GROUP BY 1, 2")) {
                ps.setTimestamp(1, since);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int idx = switch (rs.getString(2)) {
                            case "MUTE" -> 1;
                            case "WARN" -> 2;
                            case "KICK" -> 3;
                            default -> 4;
                        };
                        acc.computeIfAbsent(rs.getString(1), k -> new long[6])[idx] += rs.getLong(3);
                    }
                }
            }

            long punished = 0, repeat = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM (SELECT xuid FROM bans WHERE created_at > ? " +
                            "UNION ALL SELECT xuid FROM player_actions WHERE action_type IN ('WARN','MUTE','KICK') AND created_at > ?) t GROUP BY xuid")) {
                ps.setTimestamp(1, since);
                ps.setTimestamp(2, since);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        punished++;
                        if (rs.getLong(1) >= 2) repeat++;
                    }
                }
            }

            List<ReasonCount> reasons = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT reason, COUNT(*) FROM bans WHERE created_at > ? AND reason IS NOT NULL AND reason <> '' " +
                            "GROUP BY reason ORDER BY 2 DESC LIMIT 6")) {
                ps.setTimestamp(1, since);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) reasons.add(new ReasonCount(rs.getString(1), rs.getLong(2)));
                }
            }

            List<ModRow> rows = new ArrayList<>();
            for (var e : acc.entrySet()) {
                long[] a = e.getValue();
                rows.add(new ModRow(e.getKey(), a[0], a[1], a[2], a[3], a[4], a[5]));
            }
            rows.sort(Comparator.comparingLong(ModRow::punishments).reversed());
            return new Team(days, rows, bans, revoked, permanent, punished, repeat, reasons);
        }
    }

    // ================================================================ Server-Gesundheit

    public Health health(String serverKey) throws Exception {
        List<MetricPoint> pts = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT created_at, players_online, tps, cpu_load, ram_used_mb, ram_max_mb FROM server_metrics " +
                             "WHERE server_key = ? AND created_at > CURRENT_TIMESTAMP(3) - INTERVAL 7 DAY ORDER BY created_at LIMIT 200000")) {
            ps.setString(1, serverKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pts.add(new MetricPoint(rs.getTimestamp(1).toInstant(), (Integer) rs.getObject(2, Integer.class),
                            (Double) rs.getObject(3, Double.class), (Double) rs.getObject(4, Double.class),
                            (Integer) rs.getObject(5, Integer.class), (Integer) rs.getObject(6, Integer.class)));
                }
            }
        }
        return health(pts);
    }

    public static Health health(List<MetricPoint> pts) {
        List<MetricPoint> valid = pts.stream().filter(p -> p.players() != null && p.tps() != null).toList();
        if (valid.isEmpty()) return new Health(List.of(), null, null, List.of(), 0, false);

        int maxP = valid.stream().mapToInt(MetricPoint::players).max().orElse(0);
        int width = Math.max(1, (int) Math.ceil((maxP + 1) / 8.0));
        Map<Integer, double[]> sums = new HashMap<>(); // tpsSumme, Anzahl
        for (MetricPoint p : valid) {
            double[] s = sums.computeIfAbsent(p.players() / width, k -> new double[2]);
            s[0] += p.tps();
            s[1]++;
        }
        List<Bin> bins = new ArrayList<>();
        sums.keySet().stream().sorted().forEach(i -> {
            double[] s = sums.get(i);
            if (s[1] >= 3) bins.add(new Bin(i * width, i * width + width - 1, s[0] / s[1], (int) s[1]));
        });

        Integer threshold = null;
        boolean lowEvenWhenEmpty = false;
        for (int i = 0; i < bins.size(); i++) {
            if (bins.get(i).avgTps() < 18) {
                // schon die kleinste gemessene Spielerzahl laggt: dann liegt es nicht an den Spielern
                if (i == 0) lowEvenWhenEmpty = true;
                else threshold = bins.get(i).lo();
                break;
            }
        }

        Double corr = pearson(valid.stream().mapToDouble(MetricPoint::players).toArray(), valid.stream().mapToDouble(MetricPoint::tps).toArray());

        List<Dip> dips = new ArrayList<>();
        List<MetricPoint> run = new ArrayList<>();
        for (MetricPoint p : valid) {
            if (p.tps() < 15) {
                if (!run.isEmpty() && Duration.between(run.getLast().at(), p.at()).toSeconds() > 120) {
                    addDip(dips, run, threshold);
                    run.clear();
                }
                run.add(p);
            } else if (!run.isEmpty() && Duration.between(run.getLast().at(), p.at()).toSeconds() > 120) {
                addDip(dips, run, threshold);
                run.clear();
            }
        }
        addDip(dips, run, threshold);
        List<Dip> recent = new ArrayList<>(dips.reversed());
        return new Health(bins, threshold, corr, recent.size() > 10 ? recent.subList(0, 10) : recent, valid.size(), lowEvenWhenEmpty);
    }

    private static void addDip(List<Dip> out, List<MetricPoint> run, Integer threshold) {
        if (run.size() < 2) return; // einzelne Ausreißer sind Rauschen
        double min = run.stream().mapToDouble(MetricPoint::tps).min().orElse(0);
        double avgP = run.stream().mapToInt(MetricPoint::players).average().orElse(0);
        Double cpu = run.stream().filter(p -> p.cpu() != null).mapToDouble(MetricPoint::cpu).boxed().max(Double::compare).orElse(null);
        Double ram = run.stream().filter(p -> p.ramUsedMb() != null && p.ramMaxMb() != null && p.ramMaxMb() > 0)
                .map(p -> 100.0 * p.ramUsedMb() / p.ramMaxMb()).max(Double::compare).orElse(null);
        String cause = ram != null && ram >= 90 ? "ram"
                : cpu != null && cpu >= 0.9 ? "cpu"
                : threshold != null && avgP >= threshold ? "players"
                : "unknown";
        out.add(new Dip(run.getFirst().at(), run.getLast().at(), min, avgP, cpu, ram, cause));
    }

    static Double pearson(double[] x, double[] y) {
        int n = x.length;
        if (n < 10) return null;
        double mx = 0, my = 0;
        for (int i = 0; i < n; i++) {
            mx += x[i];
            my += y[i];
        }
        mx /= n;
        my /= n;
        double sxy = 0, sxx = 0, syy = 0;
        for (int i = 0; i < n; i++) {
            sxy += (x[i] - mx) * (y[i] - my);
            sxx += (x[i] - mx) * (x[i] - mx);
            syy += (y[i] - my) * (y[i] - my);
        }
        return (sxx == 0 || syy == 0) ? null : sxy / Math.sqrt(sxx * syy);
    }

    // ================================================================ Rechenfunktionen

    /**
     * Durchschnittlich gleichzeitig aktive Spieler je Wochentag (0 = Montag) und Stunde.
     * Ein Spieler zählt in jeder angefangenen Stunde, in der er online war, einmal.
     */
    public static double[][] heatmap(List<Span> spans, ZoneId zone, Instant from, Instant to) {
        Map<Long, Set<String>> perHour = new HashMap<>();
        for (Span s : spans) {
            Instant a = s.start().isBefore(from) ? from : s.start();
            Instant b = s.end().isAfter(to) ? to : s.end();
            if (b.isBefore(a)) continue;
            ZonedDateTime h = a.atZone(zone).truncatedTo(ChronoUnit.HOURS);
            do {
                perHour.computeIfAbsent(h.toEpochSecond(), k -> new HashSet<>()).add(s.xuid());
                h = h.plusHours(1);
            } while (h.toInstant().isBefore(b));
        }
        double weeks = Math.max(1.0, Duration.between(from, to).toHours() / (24.0 * 7));
        double[][] out = new double[7][24];
        for (var e : perHour.entrySet()) {
            ZonedDateTime z = Instant.ofEpochSecond(e.getKey()).atZone(zone);
            out[z.getDayOfWeek().getValue() - 1][z.getHour()] += e.getValue().size();
        }
        for (double[] row : out) for (int i = 0; i < 24; i++) row[i] /= weeks;
        return out;
    }

    /** Verschiedene Spieler pro Tag, ab {@code first} für {@code days} Tage. */
    public static int[] dailyActive(List<Span> spans, ZoneId zone, LocalDate first, int days) {
        List<Set<String>> sets = new ArrayList<>(days);
        for (int i = 0; i < days; i++) sets.add(new HashSet<>());
        LocalDate last = first.plusDays(days - 1L);
        for (Span s : spans) {
            LocalDate a = s.start().atZone(zone).toLocalDate(), b = s.end().atZone(zone).toLocalDate();
            if (a.isBefore(first)) a = first;
            if (b.isAfter(last)) b = last;
            for (LocalDate d = a; !d.isAfter(b); d = d.plusDays(1)) sets.get((int) ChronoUnit.DAYS.between(first, d)).add(s.xuid());
        }
        return sets.stream().mapToInt(Set::size).toArray();
    }

    /** Zeitpunkte pro Tag gezählt (z. B. Erstbesuche). */
    public static int[] dailyCounts(List<Instant> times, ZoneId zone, LocalDate first, int days) {
        int[] out = new int[days];
        for (Instant t : times) {
            long i = ChronoUnit.DAYS.between(first, t.atZone(zone).toLocalDate());
            if (i >= 0 && i < days) out[(int) i]++;
        }
        return out;
    }

    /**
     * Wochen-Kohorten nach Erstbesuch. "Nach N Tagen wieder da" heißt: zuletzt gesehen mindestens N Tage nach dem Erstbesuch.
     * Gezählt werden nur Spieler, deren Erstbesuch mindestens N Tage her ist.
     */
    public static List<Cohort> cohorts(List<Instant[]> firstLast, ZoneId zone, Instant now, LocalDate firstWeek, int weeks) {
        int[] size = new int[weeks];
        int[][] eligible = new int[weeks][3], back = new int[weeks][3];
        int[] marks = {1, 7, 30};
        for (Instant[] fl : firstLast) {
            LocalDate d = fl[0].atZone(zone).toLocalDate();
            long w = ChronoUnit.WEEKS.between(firstWeek, d);
            if (d.isBefore(firstWeek) || w >= weeks) continue;
            int i = (int) w;
            size[i]++;
            for (int k = 0; k < 3; k++) {
                Instant mark = fl[0].plus(Duration.ofDays(marks[k]));
                if (now.isBefore(mark)) continue;
                eligible[i][k]++;
                if (!fl[1].isBefore(mark)) back[i][k]++;
            }
        }
        List<Cohort> out = new ArrayList<>(weeks);
        for (int i = weeks - 1; i >= 0; i--) {
            Double[] pct = new Double[3];
            for (int k = 0; k < 3; k++) pct[k] = eligible[i][k] == 0 ? null : 100.0 * back[i][k] / eligible[i][k];
            out.add(new Cohort(firstWeek.plusWeeks(i), size[i], pct[0], pct[1], pct[2]));
        }
        return out;
    }

    // ================================================================ Aufräumen

    public void pruneSessions() throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM player_sessions WHERE last_seen_at < CURRENT_TIMESTAMP(3) - INTERVAL " + SESSION_KEEP_DAYS + " DAY LIMIT 50000")) {
            ps.executeUpdate();
        }
    }
}
