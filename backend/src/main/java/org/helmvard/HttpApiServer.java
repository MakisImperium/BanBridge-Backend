package org.helmvard;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.helmvard.adminui.AdminPagesAuth;
import org.helmvard.adminui.Lang;
import org.helmvard.adminui.Layout;
import org.helmvard.adminui.PageCtx;
import org.helmvard.adminui.AdminPagesAnalytics;
import org.helmvard.adminui.AdminPagesOps;
import org.helmvard.adminui.AdminUiUtil;
import org.helmvard.adminui.AdminPagesSetup;
import org.helmvard.adminui.AdminPagesChat;
import org.helmvard.adminui.AdminPagesServer;
import org.helmvard.adminui.AdminPagesTeam;
import org.helmvard.repo.AdminRepository;
import org.helmvard.repo.ChatRepository;
import org.helmvard.repo.AuditRepository;
import org.helmvard.repo.ServerControlRepository;
import org.helmvard.repo.SettingsRepository;
import org.helmvard.repo.AnalyticsRepository;
import org.helmvard.repo.ModerationRepository;
import org.helmvard.repo.OperationsRepository;
import org.helmvard.repo.UsersRepository;
import org.helmvard.repo.BansRepository;
import org.helmvard.repo.CommandsRepository;
import org.helmvard.repo.MetricsRepository;
import org.helmvard.repo.PresenceRepository;
import org.helmvard.repo.ServersRepository;
import org.helmvard.repo.StatsRepository;

import static org.helmvard.adminui.AdminUiUtil.t;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * HTTP-Server für Spielserver-API ({@code /api/server/*}) und Admin-Oberfläche ({@code /admin/*}).
 *
 * <p>Jede Anfrage läuft in einem eigenen virtuellen Thread. Offene SSE-Verbindungen blockieren
 * damit keine anderen Anfragen mehr.</p>
 */
public final class HttpApiServer {

    private static final String LANG_COOKIE = "hv_lang";
    private static final String COOKIE_CONSENT_COOKIE = "hv_cookie_consent";
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    private static final Duration PRESENCE_STALE_AFTER = Duration.ofSeconds(90);
    private static final Duration PRESENCE_SWEEP_EVERY = Duration.ofSeconds(30);
    private static final Duration METRICS_KEEP = Duration.ofDays(30);

    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

    private final AppConfig cfg;
    private final Db db;

    private final ServerAuth serverAuth;
    private final AdminAuth adminAuth;

    private final StatsRepository statsRepo;
    private final BansRepository bansRepo;
    private final MetricsRepository metricsRepo;
    private final PresenceRepository presenceRepo;
    private final CommandsRepository commandsRepo;
    private final ServersRepository serversRepo;
    private final AdminRepository adminRepo;
    private final ModerationRepository moderation;
    private final OperationsRepository ops;
    private final UsersRepository users;
    private final SkinFetcher skins = new SkinFetcher();
    private final AnalyticsRepository analytics;
    private final ServerControlRepository serverControl;
    private final java.time.ZoneId zone;
    private final ChatRepository chat;
    /** Gesetzt, solange die Einrichtung offen ist (leere Datenbank); danach null. */
    private volatile String setupToken;

    // Falsche Server-Tokens: 30 je IP in 15 Minuten, danach 429 (bremst Raten und Fehlkonfigurationen)
    private final LoginThrottle serverTokenThrottle = new LoginThrottle(30, Duration.ofMinutes(15), java.time.Clock.systemUTC());

    private HttpServer server;
    private ScheduledExecutorService sweeper;

    public HttpApiServer(
            AppConfig cfg,
            Db db,
            ServerAuth serverAuth,
            AdminAuth adminAuth,
            StatsRepository statsRepo,
            BansRepository bansRepo,
            MetricsRepository metricsRepo,
            PresenceRepository presenceRepo,
            CommandsRepository commandsRepo,
            ServersRepository serversRepo,
            AdminRepository adminRepo,
            ModerationRepository moderation,
            OperationsRepository ops,
            UsersRepository users
    ) {
        this.moderation = moderation;
        this.ops = ops;
        this.users = users;
        this.analytics = new AnalyticsRepository(db, java.time.ZoneId.of(cfg.features().timeZone()));
        this.serverControl = new ServerControlRepository(db, commandsRepo, new AuditRepository(db));
        this.zone = java.time.ZoneId.of(cfg.features().timeZone());
        this.chat = new ChatRepository(db);
        this.cfg = cfg;
        this.db = db;
        this.serverAuth = serverAuth;
        this.adminAuth = adminAuth;
        this.statsRepo = statsRepo;
        this.bansRepo = bansRepo;
        this.metricsRepo = metricsRepo;
        this.presenceRepo = presenceRepo;
        this.commandsRepo = commandsRepo;
        this.serversRepo = serversRepo;
        this.adminRepo = adminRepo;
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(cfg.web().bind(), cfg.web().port()), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        registerServerApi();
        registerAdmin();
        registerChat();
        registerSetup();
        registerModeration();

        route("/", ex -> {
            requireMethod(ex, "GET");
            redirect(ex, "/admin/players");
        });

        server.start();
        startSweeper();

        System.out.println("[Helmvard] Listening on http://" + cfg.web().bind() + ":" + cfg.web().port());
        System.out.println("[Helmvard] Server auth enabled: " + serverAuth.isEnabled());
    }

    /** Tatsächlicher Port (wichtig, wenn mit Port 0 gestartet wurde). */
    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        if (sweeper != null) {
            sweeper.shutdownNow();
            sweeper = null;
        }
        if (server != null) {
            server.stop(1);
            server = null;
        }
    }

    private void startSweeper() {
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "hv-sweeper");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleAtFixedRate(() -> {
            try {
                presenceRepo.markStaleOffline(PRESENCE_STALE_AFTER);
            } catch (Throwable e) {
                System.err.println("[Helmvard] Presence sweep failed: " + e.getMessage());
            }
        }, PRESENCE_SWEEP_EVERY.toSeconds(), PRESENCE_SWEEP_EVERY.toSeconds(), TimeUnit.SECONDS);
        sweeper.scheduleAtFixedRate(() -> {
            try {
                ops.checkAlerts();
                ops.runDue();
            } catch (Throwable e) {
                System.err.println("[Helmvard] Alerts/broadcasts failed: " + e.getMessage());
            }
        }, 20, 30, TimeUnit.SECONDS);
        sweeper.scheduleAtFixedRate(() -> {
            adminAuth.sweep();
            try {
                ops.purgeIdentifiers(cfg.features().ipRetentionDays());
            } catch (Throwable e) {
                System.err.println("[Helmvard] Identifier purge failed: " + e.getMessage());
            }
            try {
                metricsRepo.pruneOlderThan(METRICS_KEEP);
            } catch (Throwable e) {
                System.err.println("[Helmvard] Metrics prune failed: " + e.getMessage());
            }
            try {
                serverControl.pruneUsage();
            } catch (Throwable e) {
                System.err.println("[Helmvard] Usage prune failed: " + e.getMessage());
            }
            try {
                analytics.pruneSessions();
            } catch (Throwable e) {
                System.err.println("[Helmvard] Session prune failed: " + e.getMessage());
            }
        }, 1, 60, TimeUnit.MINUTES);
    }

    // ================================================================ Spielserver-API

    private void registerServerApi() {
        route("/api/server/health", ex -> {
            requireMethod(ex, "GET");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.put("serverTime", Instant.now().toString());
            out.put("dbOk", db.ping());
            sendJson(ex, 200, Json.write(out));
        });

        route("/api/server/stats/batch", ex -> {
            requireMethod(ex, "POST");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            JsonNode root = readJson(ex);
            if (root == null) return;
            JsonNode players = root.get("players");
            if (players == null || !players.isArray()) {
                sendError(ex, 400, "bad_request", "players array missing");
                return;
            }
            // Welten- und Befehlsnutzung kommen seit dem Helmvard-Plugin mit; ältere Plugins schicken nur players
            boolean usage = root.has("worlds") || root.has("commands");
            String serverKey = null;
            if (usage) {
                serverKey = requireServerKey(ex, p, root.path("serverKey").asString(null));
                if (serverKey == null) return;
            }
            statsRepo.persistStatsPlayersArray(players);
            if (usage) serverControl.addUsage(serverKey, java.time.LocalDate.now(zone), root.get("worlds"), root.get("commands"));
            sendEmpty(ex, 200);
        });

        /*
         * Inventar: Plugins und Befehle des Servers. Antwort ist der gewünschte Zustand aus dem Panel,
         * den das Plugin anwendet (deaktivierte Plugins, gesperrte Befehle).
         */
        route("/api/server/inventory", ex -> {
            requireMethod(ex, "POST");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            JsonNode root = readJson(ex);
            if (root == null) return;
            String serverKey = requireServerKey(ex, p, root.path("serverKey").asString(null));
            if (serverKey == null) return;
            if (!root.path("plugins").isArray()) {
                sendError(ex, 400, "bad_request", "plugins array missing");
                return;
            }
            touchServerSeen(serverKey);
            serverControl.storeInventory(serverKey, root);
            sendJson(ex, 200, serverControl.controlsJson(serverKey));
        });

        route("/api/server/bans/changes", ex -> {
            requireMethod(ex, "GET");
            if (serverPrincipal(ex) == null) return;
            String since = queryParam(ex, "since");
            sendJson(ex, 200, bansRepo.fetchBanChangesJson(since == null || since.isBlank() ? Instant.EPOCH.toString() : since));
        });

        route("/api/server/metrics", ex -> {
            requireMethod(ex, "POST");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            JsonNode root = readJson(ex);
            if (root == null) return;
            String serverKey = requireServerKey(ex, p, root.path("serverKey").asString(null));
            if (serverKey == null) return;
            touchServerSeen(serverKey);
            metricsRepo.ingest(serverKey, root);
            sendEmpty(ex, 200);
        });

        route("/api/server/presence", ex -> {
            requireMethod(ex, "POST");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            JsonNode root = readJson(ex);
            if (root == null) return;
            String serverKey = requireServerKey(ex, p, root.path("serverKey").asString(null));
            if (serverKey == null) return;
            JsonNode players = root.get("players");
            if (players == null || !players.isArray()) {
                sendError(ex, 400, "bad_request", "players array missing");
                return;
            }
            touchServerSeen(serverKey);
            presenceRepo.upsertPresence(serverKey, root);
            sendEmpty(ex, 200);
        });

        route("/api/server/bans/report", ex -> {
            requireMethod(ex, "POST");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            JsonNode root = readJson(ex);
            if (root == null) return;
            JsonNode ban = root.get("ban");
            if (ban == null || ban.isNull()) {
                sendError(ex, 400, "bad_request", "ban missing");
                return;
            }
            String serverKey = requireServerKey(ex, p, root.path("serverKey").asString(null));
            if (serverKey == null) return;
            touchServerSeen(serverKey);
            bansRepo.reportServerBan(serverKey, ban);
            sendEmpty(ex, 200);
        });

        route("/api/server/commands/poll", ex -> {
            requireMethod(ex, "GET");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            String serverKey = requireServerKey(ex, p, queryParam(ex, "serverKey"));
            if (serverKey == null) return;
            touchServerSeen(serverKey);
            long sinceId = parseLong(queryParam(ex, "sinceId"), 0L);
            sendJson(ex, 200, commandsRepo.pollOpenCommandsJson(serverKey, sinceId, 50));
        });

        route("/api/server/commands/ack", ex -> {
            requireMethod(ex, "POST");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            JsonNode root = readJson(ex);
            if (root == null) return;
            long id = root.path("id").asLong(0);
            if (id <= 0) {
                sendError(ex, 400, "bad_request", "id missing");
                return;
            }
            String serverKey = requireServerKey(ex, p, root.path("serverKey").asString(null));
            if (serverKey == null) return;
            touchServerSeen(serverKey);
            commandsRepo.ackCommand(serverKey, id);
            sendEmpty(ex, 200);
        });

        route("/api/server/mutes/active", ex -> {
            requireMethod(ex, "GET");
            if (serverPrincipal(ex) == null) return;
            sendJson(ex, 200, moderation.activeMutesJson());
        });

        /*
         * Push-Kanal für Spielserver (Server-Sent Events). Ereignisse:
         *   commands  neue Befehle liegen bereit -> /api/server/commands/poll aufrufen
         *   bans      Bans haben sich geändert   -> /api/server/bans/changes aufrufen
         *   mutes     Mutes haben sich geändert  -> /api/server/mutes/active aufrufen
         * Polling bleibt als Rückfallebene gültig.
         */
        route("/api/server/events", ex -> {
            requireMethod(ex, "GET");
            ServerAuth.Principal p = serverPrincipal(ex);
            if (p == null) return;
            String serverKey = requireServerKey(ex, p, queryParam(ex, "serverKey"));
            if (serverKey == null) return;
            touchServerSeen(serverKey);
            streamSse(ex, LiveBus.subscribeServer(serverKey), () -> touchServerSeen(serverKey));
        });
    }

    /** Liefert den angemeldeten Server oder schickt 401. */
    private ServerAuth.Principal serverPrincipal(HttpExchange ex) throws IOException {
        String ip = AdminAuth.clientIp(ex);
        if (serverTokenThrottle.isBlocked(ip)) {
            sendError(ex, 429, "too_many_requests", "too many invalid tokens, try again later");
            return null;
        }
        ServerAuth.Principal p = serverAuth.authenticate(ex);
        if (p == null) {
            serverTokenThrottle.recordFailure(ip);
            sendError(ex, 401, "unauthorized", null);
        }
        return p;
    }

    /** Prüft, dass ein Server-Token nur im eigenen Namen handelt. Liefert den Schlüssel oder schickt 400/403. */
    private static String requireServerKey(HttpExchange ex, ServerAuth.Principal p, String serverKey) throws IOException {
        if (serverKey == null || serverKey.isBlank()) {
            sendError(ex, 400, "bad_request", "serverKey missing");
            return null;
        }
        if (!p.mayActAs(serverKey)) {
            sendError(ex, 403, "forbidden", "token is not valid for this serverKey");
            return null;
        }
        return serverKey.trim();
    }

    private JsonNode readJson(HttpExchange ex) throws IOException {
        byte[] body = readBody(ex);
        if (body == null) return null;
        try {
            return Json.OM.readTree(body);
        } catch (JacksonException e) {
            sendError(ex, 400, "bad_request", "invalid_json");
            return null;
        }
    }

    // ================================================================ Einrichtung

    public void setSetupToken(String token) {
        this.setupToken = token;
    }

    private boolean setupTokenMatches(String given) {
        String t = setupToken;
        return t != null && given != null
                && java.security.MessageDigest.isEqual(t.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private void registerSetup() {
        route("/setup", ex -> {
            Lang lang = requestLang(ex);
            if (setupToken == null) {
                redirect(ex, "/admin/login");
                return;
            }
            if (isMethod(ex, "GET")) {
                if (!setupTokenMatches(queryParam(ex, "token"))) {
                    sendHtml(ex, 403, AdminPagesSetup.pending(lang, true));
                    return;
                }
                var st = adminRepo.settings();
                sendHtml(ex, 200, AdminPagesSetup.wizard(lang, setupToken, null, st.get(SettingsRepository.SERVER_NAME), st.get(SettingsRepository.BROADCAST_PREFIX)));
                return;
            }
            requireMethod(ex, "POST");
            if (!sameOrigin(ex)) {
                sendText(ex, 403, "text/plain; charset=utf-8", "cross-site request blocked");
                return;
            }
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            if (!setupTokenMatches(form.get("token"))) {
                sendHtml(ex, 403, AdminPagesSetup.pending(lang, true));
                return;
            }
            String name = form.getOrDefault("serverName", "").strip();
            String prefix = form.getOrDefault("broadcastPrefix", "");
            synchronized (this) {
                if (setupToken == null) {
                    redirect(ex, "/admin/login");
                    return;
                }
                try {
                    if (name.isEmpty() || name.length() > 64) throw new IllegalArgumentException(AdminUiUtil.t(lang, "Netzwerkname: 1 bis 64 Zeichen", "Network name: 1 to 64 characters"));
                    String rootPw = form.getOrDefault("rootPassword", "");
                    if (!rootPw.equals(form.get("rootPassword2"))) throw new IllegalArgumentException(AdminUiUtil.t(lang, "Die root-Passwörter stimmen nicht überein", "The root passwords do not match"));
                    PasswordUtil.checkNewPassword("root", rootPw);
                    String user = form.getOrDefault("username", "").strip();
                    String pw = form.getOrDefault("password", "");
                    if (!user.isEmpty()) {
                        if (!user.matches("[A-Za-z0-9._\\-]{3,64}")) throw new IllegalArgumentException(AdminUiUtil.t(lang, "Benutzername: 3 bis 64 Zeichen", "Username: 3 to 64 characters"));
                        if (!pw.equals(form.get("password2"))) throw new IllegalArgumentException(AdminUiUtil.t(lang, "Deine Passwörter stimmen nicht überein", "Your passwords do not match"));
                        PasswordUtil.checkNewPassword(user, pw);
                    }
                    String key = form.getOrDefault("serverKey", "").strip().toLowerCase(java.util.Locale.ROOT);
                    if (!key.isEmpty() && !key.matches("[a-z0-9][a-z0-9_\\-]{1,63}")) throw new IllegalArgumentException(AdminUiUtil.t(lang, "Server-Schlüssel ungültig", "Invalid server key"));

                    users.ensureRootExists(PasswordUtil.hashPbkdf2(rootPw));
                    if (!user.isEmpty()) {
                        users.createUserRaw(user, pw, users.adminRoleId());
                        users.updateProfile(user, form.get("displayName"), null);
                    }
                    adminRepo.settings().set(SettingsRepository.SERVER_NAME, name, "setup");
                    adminRepo.settings().set(SettingsRepository.BROADCAST_PREFIX, prefix, "setup");
                    String token = key.isEmpty() ? null : serversRepo.create(key);
                    adminRepo.audit("setup", "setup.complete", "serverName=" + name + (user.isEmpty() ? "" : ", admin=" + user) + (key.isEmpty() ? "" : ", serverKey=" + key));
                    setupToken = null;
                    String proto = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
                    String host = ex.getRequestHeaders().getFirst("Host");
                    String base = ("https".equalsIgnoreCase(proto) ? "https://" : "http://") + (host == null ? "<host>:" + cfg.web().port() : host);
                    sendHtml(ex, 200, AdminPagesSetup.done(lang, base, key.isEmpty() ? null : key, token));
                } catch (IllegalArgumentException e) {
                    sendHtml(ex, 400, AdminPagesSetup.wizard(lang, setupToken, e.getMessage(), name.isEmpty() ? adminRepo.serverName() : name, prefix));
                }
            }
        });
    }

    // ================================================================ Teamchat (Ende-zu-Ende verschlüsselt)

    /** JSON-POST für den Chat: Herkunft prüfen (CSRF), Login und chat.use; liefert den Body oder null. */
    private JsonNode chatPost(HttpExchange ex) throws Exception {
        requireMethod(ex, "POST");
        if (!sameOrigin(ex)) {
            sendError(ex, 403, "forbidden", "cross-site request blocked");
            return null;
        }
        if (!requireAdminApi(ex, "chat.use")) return null;
        return readJson(ex);
    }

    @FunctionalInterface
    private interface JsonAction {
        Object run() throws Exception;
    }

    /** Antwortet mit dem Ergebnis als JSON; fachliche Fehler als 400 mit lesbarer Meldung. */
    private static void json(HttpExchange ex, JsonAction action) throws IOException {
        try {
            Object out = action.run();
            sendJson(ex, 200, Json.write(out == null ? Map.of("ok", true) : out));
        } catch (IllegalStateException e) {
            sendError(ex, 409, "conflict", e.getMessage());
        } catch (IllegalArgumentException e) {
            sendError(ex, 400, "bad_request", e.getMessage());
        } catch (Exception e) {
            System.err.println("[Helmvard] Chat request failed: " + e);
            sendError(ex, 500, "error", null);
        }
    }

    private static List<String> strings(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) for (JsonNode n : arr) if (n.isString()) out.add(n.asString());
        return out;
    }

    private static List<ChatRepository.Wrap> wraps(JsonNode arr, int version) {
        List<ChatRepository.Wrap> out = new ArrayList<>();
        if (arr != null) {
            for (JsonNode w : arr) {
                out.add(new ChatRepository.Wrap(w.path("recipient").asString(""), w.path("recipientFp").asString(""),
                        version > 0 ? version : w.path("version").asInt(0), w.path("wrapped").asString("")));
            }
        }
        return out;
    }

    private void registerChat() {
        route("/admin/chat", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "chat.use")) return;
            PageCtx ctx = ctx(ex);
            sendHtml(ex, 200, AdminPagesChat.page(ctx, users.member(ctx.username())));
        });

        route("/admin/api/chat/state", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, "chat.use")) return;
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("me", me);
                out.put("identity", chat.identity(me));
                out.put("canCreate", adminAuth.hasPermission(ex, "chat.channels"));
                out.put("people", chat.directory());
                out.put("channels", chat.channels(me));
                return out;
            });
        });

        route("/admin/api/chat/identity", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> {
                chat.setIdentity(me, b.path("publicKey").asString(null), b.path("wrappedPrivate").asString(null),
                        b.path("iv").asString(null), b.path("salt").asString(null), b.path("iterations").asInt(0));
                adminRepo.audit(me, "chat.identity.set", "username=" + me);
                return null;
            });
        });

        route("/admin/api/chat/channels", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            if (!adminAuth.hasPermission(ex, "chat.channels")) {
                sendError(ex, 403, "forbidden", null);
                return;
            }
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> Map.of("id", chat.createChannel(me, b.path("name").asString(null), b.path("topic").asString(null), strings(b.get("members")))));
        });

        route("/admin/api/chat/members", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            String me = adminAuth.loggedInUsername(ex);
            boolean all = adminAuth.hasPermission(ex, "chat.channels");
            json(ex, () -> {
                chat.updateMembers(me, b.path("channelId").asLong(0), strings(b.get("add")), strings(b.get("remove")), all);
                return null;
            });
        });

        route("/admin/api/chat/dm", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> Map.of("id", chat.directChannel(me, b.path("username").asString(null))));
        });

        route("/admin/api/chat/keys", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, "chat.use")) return;
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> chat.keys(me, parseLong(queryParam(ex, "channelId"), 0)));
        });

        route("/admin/api/chat/keys/init", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            String me = adminAuth.loggedInUsername(ex);
            int version = b.path("version").asInt(0);
            json(ex, () -> {
                if (!chat.initKey(me, b.path("channelId").asLong(0), version, wraps(b.get("wraps"), version))) {
                    throw new IllegalStateException("already initialised");
                }
                return null;
            });
        });

        route("/admin/api/chat/keys/share", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> {
                chat.share(me, b.path("channelId").asLong(0), wraps(b.get("wraps"), 0));
                return null;
            });
        });

        route("/admin/api/chat/messages", ex -> {
            String me;
            if ("GET".equals(ex.getRequestMethod())) {
                if (!requireAdminApi(ex, "chat.use")) return;
                me = adminAuth.loggedInUsername(ex);
                json(ex, () -> chat.messages(me, parseLong(queryParam(ex, "channelId"), 0), parseLong(queryParam(ex, "after"), 0),
                        parseLong(queryParam(ex, "before"), 0), (int) parseLong(queryParam(ex, "limit"), 50)));
                return;
            }
            JsonNode b = chatPost(ex);
            if (b == null) return;
            me = adminAuth.loggedInUsername(ex);
            json(ex, () -> Map.of("id", chat.send(me, b.path("channelId").asLong(0), b.path("keyVersion").asInt(0),
                    b.path("iv").asString(null), b.path("ciphertext").asString(null))));
        });

        route("/admin/api/chat/read", ex -> {
            JsonNode b = chatPost(ex);
            if (b == null) return;
            String me = adminAuth.loggedInUsername(ex);
            json(ex, () -> {
                chat.markRead(me, b.path("channelId").asLong(0), b.path("lastId").asLong(0));
                return null;
            });
        });
    }

    // ================================================================ Admin-Oberfläche

    private void registerAdmin() {
        route("/admin/assets/", ex -> {
            requireMethod(ex, "GET");
            String name = ex.getRequestURI().getPath().substring("/admin/assets/".length());
            byte[] bytes = Layout.asset(name);
            if (bytes == null) {
                sendText(ex, 404, "text/plain; charset=utf-8", "not found");
                return;
            }
            ex.getResponseHeaders().set("Cache-Control", queryParam(ex, "v") != null
                    ? "public, max-age=31536000, immutable" : "no-cache");
            String type = name.endsWith(".css") ? "text/css; charset=utf-8"
                    : name.endsWith(".woff2") ? "font/woff2"
                    : name.endsWith(".svg") ? "image/svg+xml" : "text/javascript; charset=utf-8";
            sendBytes(ex, 200, type, bytes);
        });

        route("/admin/lang", ex -> {
            requireMethod(ex, "GET");
            Lang lang = Lang.fromStringOrNull(queryParam(ex, "set"));
            if (lang != null) AdminAuth.setCookie(ex, LANG_COOKIE, lang.cookieValue(), false, 365 * 24 * 3600);
            redirect(ex, safeBack(queryParam(ex, "back")));
        });

        route("/admin/cookies", ex -> {
            if (!adminPost(ex, null, false)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            String normalized = "accepted".equalsIgnoreCase(form.get("decision")) ? "accepted" : "declined";
            AdminAuth.setCookie(ex, COOKIE_CONSENT_COOKIE, normalized, false, 365 * 24 * 3600);
            redirect(ex, safeBack(form.get("back")));
        });

        route("/admin/login", ex -> {
            Lang lang = requestLang(ex);
            if (setupToken != null) {
                sendHtml(ex, 200, AdminPagesSetup.pending(lang, false));
                return;
            }
            if (isMethod(ex, "GET")) {
                if (adminAuth.isLoggedIn(ex)) {
                    redirect(ex, "/admin/players");
                    return;
                }
                sendHtml(ex, 200, adminRepo.renderLoginHtml(lang, queryParam(ex, "err")));
                return;
            }
            if (!adminPost(ex, null, false)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;

            switch (adminAuth.login(ex, form.get("username"), form.get("password"))) {
                case OK -> redirect(ex, "/admin/players");
                case NEEDS_CODE -> redirect(ex, "/admin/login/2fa");
                case THROTTLED -> redirect(ex, "/admin/login?err=throttled");
                default -> redirect(ex, "/admin/login?err=bad_credentials");
            }
        });

        route("/admin/login/2fa", ex -> {
            Lang lang = requestLang(ex);
            if (isMethod(ex, "GET")) {
                if (!adminAuth.hasPendingCode(ex)) {
                    redirect(ex, "/admin/login");
                    return;
                }
                sendHtml(ex, 200, AdminPagesOps.loginCode(adminRepo.serverName(), lang, false));
                return;
            }
            if (!adminPost(ex, null, false)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            switch (adminAuth.verifyCode(ex, form.get("code"))) {
                case OK -> redirect(ex, "/admin/players");
                case BAD_CREDENTIALS -> {
                    if (adminAuth.hasPendingCode(ex)) sendHtml(ex, 400, AdminPagesOps.loginCode(adminRepo.serverName(), lang, true));
                    else redirect(ex, "/admin/login?err=throttled");
                }
                default -> redirect(ex, "/admin/login");
            }
        });

        route("/admin/logout", ex -> {
            if (!adminPost(ex, null, false)) return;
            adminAuth.logout(ex);
            redirect(ex, "/admin/login");
        });

        route("/admin/account", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex)) return;
            sendHtml(ex, 200, adminRepo.renderAccountHtml(ctx(ex), null));
        });

        route("/admin/account/password", ex -> {
            if (!adminPost(ex, null, true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String newPassword = form.get("newPassword");
            if (newPassword == null || newPassword.isBlank() || !Objects.equals(newPassword, form.get("newPassword2"))) {
                sendHtml(ex, 400, adminRepo.renderAccountHtml(ctx, ctx.t("Die neuen Passwörter stimmen nicht überein", "The new passwords do not match")));
                return;
            }
            try {
                adminRepo.changeOwnPassword(ctx.username(), form.get("currentPassword"), newPassword);
                redirectToast(ex, "/admin/account", "success", ctx.t("Passwort geändert", "Password changed"));
            } catch (IllegalArgumentException e) {
                sendHtml(ex, 400, adminRepo.renderAccountHtml(ctx, e.getMessage()));
            }
        });

        route("/admin/players", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "players.view")) return;
            sendHtml(ex, 200, adminRepo.renderPlayersHtml(ctx(ex)));
        });

        route("/admin/players/broadcast", ex -> {
            if (!adminPost(ex, "server.commands", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/players", ctx.t("Broadcast gesendet", "Broadcast sent"),
                    () -> adminRepo.broadcastMessage(ctx.username(), form.get("serverKey"), form.get("message")));
        });

        route("/admin/player/ban", ex -> {
            if (!adminPost(ex, "bans.ban", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String xuid = form.get("xuid");
            Integer hours = null;
            String h = form.get("hours");
            if (h != null && !h.isBlank()) hours = (int) Math.max(1, Math.min(parseLong(h, 0), 87_600));
            Integer finalHours = hours;
            String tpl = form.get("templateId");
            Long templateId = tpl == null || tpl.isBlank() ? null : parseLong(tpl, -1);
            // IP/Gerät und Zweitaccounts nur mit dem Recht, sie zu sehen
            boolean alts = ctx.can("players.alts");
            boolean withIds = alts && "1".equals(form.get("withIdentifiers"));
            boolean withAlts = alts && "1".equals(form.get("withAlts"));
            act(ex, playerPath(xuid), ctx.t("Spieler gebannt", "Player banned"),
                    () -> adminRepo.banPlayerByXuid(ctx.username(), xuid, form.get("reason"), finalHours, templateId, withIds, withAlts));
        });

        route("/admin/player/unban", ex -> {
            if (!adminPost(ex, "bans.unban", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String xuid = form.get("xuid");
            act(ex, playerPath(xuid), ctx.t("Bann aufgehoben", "Ban revoked"),
                    () -> adminRepo.unbanPlayerByXuid(ctx.username(), xuid));
        });

        route("/admin/player/kick", ex -> {
            if (!adminPost(ex, "server.commands", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String xuid = form.get("xuid");
            act(ex, playerPath(xuid), ctx.t("Kick an den Server geschickt", "Kick sent to the server"),
                    () -> adminRepo.kickPlayer(ctx.username(), form.get("serverKey"), xuid, form.get("reason")));
        });

        route("/admin/player/message", ex -> {
            if (!adminPost(ex, "server.commands", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String xuid = form.get("xuid");
            act(ex, playerPath(xuid), ctx.t("Nachricht an den Server geschickt", "Message sent to the server"),
                    () -> adminRepo.messagePlayer(ctx.username(), form.get("serverKey"), xuid, form.get("message")));
        });

        route("/admin/player", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "players.view")) return;
            String xuid = queryParam(ex, "xuid");
            if (xuid == null || xuid.isBlank()) {
                redirect(ex, "/admin/players");
                return;
            }
            PageCtx ctx = ctx(ex);
            String cards = ctx.can("analytics.view") ? AdminPagesAnalytics.playerCards(ctx, analytics.player(xuid)) : "";
            sendHtml(ex, 200, adminRepo.renderPlayerDetailHtml(ctx, xuid, cards));
        });

        route("/admin/player/skin", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "players.view")) return;
            byte[] png = skins.fullBody(queryParam(ex, "xuid"));
            if (png == null) {
                sendText(ex, 404, "text/plain; charset=utf-8", "not found");
                return;
            }
            ex.getResponseHeaders().set("Cache-Control", "private, max-age=86400");
            sendBytes(ex, 200, "image/png", png);
        });

        route("/admin/bans", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "bans.view")) return;
            sendHtml(ex, 200, adminRepo.renderBansHtml(ctx(ex)));
        });

        route("/admin/users", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "users.manage")) return;
            sendHtml(ex, 200, adminRepo.renderUsersHtml(ctx(ex)));
        });

        route("/admin/users/create", ex -> {
            if (!adminPost(ex, "users.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String username = form.getOrDefault("username", "").trim();
            if (!username.matches("[A-Za-z0-9._\\-]{3,64}")) {
                redirectToast(ex, "/admin/users", "error", ctx.t("Benutzername: 3 bis 64 Zeichen aus Buchstaben, Ziffern, Punkt, Strich",
                        "Username: 3 to 64 letters, digits, dots or dashes"));
                return;
            }
            String typed = form.get("password");
            boolean generated = typed == null || typed.isBlank();
            String password = generated ? UsersRepository.generatePassword() : typed;
            try {
                adminRepo.createUser(ctx.username(), username, password, parseLong(form.get("roleId"), 0));
                users.updateProfile(username, form.get("displayName"), null);
                if (generated) users.setMustChangePassword(username, true);
            } catch (IllegalArgumentException e) {
                redirectToast(ex, "/admin/users", "error", e.getMessage());
                return;
            }
            if (generated) sendHtml(ex, 200, AdminPagesTeam.users(ctx, users.team(), users.listRoles(), username, password));
            else redirectToast(ex, "/admin/users", "success", ctx.t("Benutzer angelegt", "User created"));
        });

        route("/admin/users/edit", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "users.manage")) return;
            UsersRepository.TeamMember m = users.member(queryParam(ex, "u"));
            if (m == null || m.isProtected()) {
                redirect(ex, "/admin/users");
                return;
            }
            sendHtml(ex, 200, AdminPagesTeam.editUser(ctx(ex), m, users.listRoles(), null));
        });

        route("/admin/users/update", ex -> userAction(ex, (ctx, m, form) -> {
            users.updateProfile(m.username(), form.get("displayName"), m.bio());
            long roleId = parseLong(form.get("roleId"), m.roleId());
            if (roleId != m.roleId()) adminRepo.setUserRole(ctx.username(), m.username(), roleId);
            adminRepo.audit(ctx.username(), "users.update", "username=" + m.username());
            return ctx.t("Gespeichert", "Saved");
        }));

        route("/admin/users/role/set", ex -> userAction(ex, (ctx, m, form) -> {
            adminRepo.setUserRole(ctx.username(), m.username(), parseLong(form.get("roleId"), 0));
            return ctx.t("Rolle geändert", "Role changed");
        }));

        route("/admin/users/reset", ex -> {
            if (!adminPost(ex, "users.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String username = form.getOrDefault("username", "").trim();
            String typed = form.get("password");
            boolean generated = typed == null || typed.isBlank();
            String password = generated ? UsersRepository.generatePassword() : typed;
            try {
                adminRepo.resetPassword(ctx.username(), username, password);
                if (generated) users.setMustChangePassword(username, true);
                adminAuth.revokeAllSessions(username);
            } catch (IllegalArgumentException e) {
                redirectToast(ex, "/admin/users", "error", e.getMessage());
                return;
            }
            UsersRepository.TeamMember m = users.member(username);
            if (generated && m != null) sendHtml(ex, 200, AdminPagesTeam.editUser(ctx, m, users.listRoles(), password));
            else redirectToast(ex, "/admin/users", "success", ctx.t("Passwort zurückgesetzt, Benutzer abgemeldet", "Password reset, user signed out"));
        });

        route("/admin/users/reset2fa", ex -> userAction(ex, (ctx, m, form) -> {
            users.disableTotp(m.username());
            adminAuth.revokeAllSessions(m.username());
            adminRepo.audit(ctx.username(), "users.2fa.reset", "username=" + m.username());
            return ctx.t("2FA zurückgesetzt, Benutzer abgemeldet", "2FA reset, user signed out");
        }));

        route("/admin/users/signout", ex -> userAction(ex, (ctx, m, form) -> {
            adminAuth.revokeAllSessions(m.username());
            adminRepo.audit(ctx.username(), "users.signout", "username=" + m.username());
            return ctx.t("Überall abgemeldet", "Signed out everywhere");
        }));

        route("/admin/users/disable", ex -> userAction(ex, (ctx, m, form) -> {
            users.setDisabled(m.username(), true);
            adminAuth.revokeAllSessions(m.username());
            adminRepo.audit(ctx.username(), "users.disable", "username=" + m.username());
            return ctx.t("Konto gesperrt", "Account disabled");
        }));

        route("/admin/users/enable", ex -> userAction(ex, (ctx, m, form) -> {
            users.setDisabled(m.username(), false);
            adminRepo.audit(ctx.username(), "users.enable", "username=" + m.username());
            return ctx.t("Konto entsperrt", "Account enabled");
        }));

        // ---------------------------------------------------------------- Team, Profile, Einstellungen

        route("/admin/team", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, null)) return;
            PageCtx ctx = ctx(ex);
            String moderation = "";
            if (ctx.can("team.view")) {
                long d = parseLong(queryParam(ex, "days"), 30L);
                moderation = AdminPagesAnalytics.teamSection(ctx, analytics.team(d == 7 || d == 90 ? (int) d : 30));
            }
            sendHtml(ex, 200, AdminPagesTeam.directory(ctx, users.team(), moderation));
        });

        route("/admin/profile", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, null)) return;
            PageCtx ctx = ctx(ex);
            UsersRepository.TeamMember m = users.member(queryParam(ex, "u"));
            if (m == null) {
                redirectToast(ex, "/admin/team", "error", ctx.t("Dieses Teammitglied gibt es nicht", "This team member does not exist"));
                return;
            }
            String activity = ctx.can("team.view") ? AdminPagesAnalytics.memberModeration(ctx, analytics.team(30), m.username()) : "";
            sendHtml(ex, 200, AdminPagesTeam.profile(ctx, m, m.username().equals(ctx.username()), activity));
        });

        route("/admin/avatar", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, null)) return;
            byte[] png = users.avatar(queryParam(ex, "u"));
            if (png == null) {
                sendText(ex, 404, "text/plain; charset=utf-8", "not found");
                return;
            }
            // Version steht in der URL, daher darf der Browser lange zwischenspeichern
            ex.getResponseHeaders().set("Cache-Control", "private, max-age=31536000, immutable");
            sendBytes(ex, 200, "image/png", png);
        });

        route("/admin/account/avatar", ex -> {
            if (!adminPost(ex, null, true)) return;
            PageCtx ctx = ctx(ex);
            try {
                users.setAvatar(ctx.username(), Avatars.normalize(readBody(ex, Avatars.MAX_UPLOAD_BYTES)));
                sendJson(ex, 200, "{\"ok\":true}");
            } catch (BodyTooLarge e) {
                sendError(ex, 413, "too_large", ctx.t("Das Bild ist größer als 5 MB", "The picture is larger than 5 MB"));
            } catch (IllegalArgumentException e) {
                sendError(ex, 400, "bad_image", ctx.t("Das ist kein unterstütztes Bild (PNG, JPG, GIF bis 4096 Pixel)",
                        "This is not a supported picture (PNG, JPG, GIF up to 4096 pixels)"));
            }
        });

        route("/admin/account/avatar/remove", ex -> {
            if (!adminPost(ex, null, true)) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/account", ctx.t("Profilbild entfernt", "Picture removed"), () -> users.setAvatar(ctx.username(), null));
        });

        route("/admin/account/profile", ex -> {
            if (!adminPost(ex, null, true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/account", ctx.t("Profil gespeichert", "Profile saved"),
                    () -> users.updateProfile(ctx.username(), form.get("displayName"), form.get("bio")));
        });

        route("/admin/onboarded", ex -> {
            if (!adminPost(ex, null, true)) return;
            users.markOnboarded(adminAuth.loggedInUsername(ex));
            sendEmpty(ex, 204);
        });

        route("/admin/settings", ex -> {
            if ("GET".equals(ex.getRequestMethod())) {
                if (!requireAdmin(ex) || !requirePerm(ex, "settings.manage")) return;
                var st = adminRepo.settings();
                sendHtml(ex, 200, AdminPagesTeam.settings(ctx(ex), st.get(SettingsRepository.SERVER_NAME), st.get(SettingsRepository.BROADCAST_PREFIX)));
                return;
            }
            if (!adminPost(ex, "settings.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/settings", ctx.t("Einstellungen gespeichert", "Settings saved"), () -> {
                String name = form.getOrDefault("serverName", "").strip();
                String prefix = form.getOrDefault("broadcastPrefix", "");
                if (name.isEmpty() || name.length() > 64) throw new IllegalArgumentException(ctx.t("Netzwerkname: 1 bis 64 Zeichen", "Network name: 1 to 64 characters"));
                if (prefix.length() > 128) throw new IllegalArgumentException(ctx.t("Präfix: höchstens 128 Zeichen", "Prefix: at most 128 characters"));
                adminRepo.settings().set(SettingsRepository.SERVER_NAME, name, ctx.username());
                adminRepo.settings().set(SettingsRepository.BROADCAST_PREFIX, prefix, ctx.username());
                adminRepo.audit(ctx.username(), "settings.update", "serverName=" + name + ", broadcastPrefix=" + prefix);
            });
        });

        route("/admin/roles", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "roles.manage")) return;
            sendHtml(ex, 200, adminRepo.renderRolesHtml(ctx(ex)));
        });

        route("/admin/roles/create", ex -> {
            if (!adminPost(ex, "roles.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/roles", ctx.t("Rolle angelegt", "Role created"),
                    () -> adminRepo.createRole(ctx.username(), form.get("roleKey"), form.get("displayName")));
        });

        route("/admin/roles/perms/set", ex -> {
            if (!adminPost(ex, "roles.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            String enabled = form.get("enabled");
            try {
                adminRepo.setRolePermission(adminAuth.loggedInUsername(ex), parseLong(form.get("roleId"), 0), form.get("permKey"),
                        "1".equals(enabled) || "true".equalsIgnoreCase(enabled) || "on".equalsIgnoreCase(enabled));
                sendEmpty(ex, 204);
            } catch (IllegalArgumentException e) {
                sendError(ex, 400, "bad_request", e.getMessage());
            }
        });

        route("/admin/servers", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "servers.manage")) return;
            sendHtml(ex, 200, renderServers(ctx(ex), null, null));
        });

        route("/admin/servers/command", ex -> {
            if (!adminPost(ex, "server.commands", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String cmd = form.get("cmd");
            act(ex, "/admin/servers", "SHUTDOWN".equals(cmd) ? ctx.t("Neustart an den Server geschickt", "Restart sent to the server")
                            : ctx.t("Server lädt die Bans neu", "Server reloads its bans"),
                    () -> adminRepo.serverCommand(ctx.username(), form.get("serverKey"), cmd));
        });

        route("/admin/servers/detail", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "servers.view")) return;
            String key = queryParam(ex, "key");
            if (key == null || key.isBlank() || !analytics.serverKeys().contains(key)) {
                redirect(ex, "/admin/servers");
                return;
            }
            sendHtml(ex, 200, AdminPagesServer.detail(ctx(ex), key, serverControl.inventory(key), serverControl.controls(key)));
        });

        route("/admin/servers/plugin", ex -> {
            if (!adminPost(ex, "servers.plugins", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String key = form.getOrDefault("serverKey", "");
            boolean disable = "disable".equals(form.get("action"));
            act(ex, "/admin/servers/detail?key=" + URLEncoder.encode(key, StandardCharsets.UTF_8),
                    disable ? ctx.t("Plugin wird deaktiviert", "Plugin is being disabled") : ctx.t("Plugin wird aktiviert", "Plugin is being enabled"),
                    () -> serverControl.setPluginDisabled(ctx.username(), key, form.get("plugin"), disable));
        });

        route("/admin/servers/command-block", ex -> {
            if (!adminPost(ex, "servers.plugins", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String key = form.getOrDefault("serverKey", "");
            boolean block = !"unblock".equals(form.get("action"));
            act(ex, "/admin/servers/detail?key=" + URLEncoder.encode(key, StandardCharsets.UTF_8),
                    block ? ctx.t("Befehl gesperrt", "Command blocked") : ctx.t("Befehl freigegeben", "Command unblocked"),
                    () -> serverControl.setCommandBlocked(ctx.username(), key, form.get("command"), block));
        });

        route("/admin/servers/create", ex -> serverTokenAction(ex, "create"));
        route("/admin/servers/rotate", ex -> serverTokenAction(ex, "rotate"));
        route("/admin/servers/revoke", ex -> serverTokenAction(ex, "revoke"));

        route("/admin/stats", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "stats.view")) return;
            PageCtx ctx = ctx(ex);
            sendHtml(ex, 200, adminRepo.renderServerStatsHtml(ctx, queryParam(ex, "serverKey"), AdminPagesOps.alertsCard(ctx, ops.openAlerts()),
                    sk -> {
                        try {
                            return AdminPagesAnalytics.healthCard(ctx, analytics.health(sk));
                        } catch (Exception e) {
                            System.err.println("[Helmvard] Health analysis failed: " + e.getMessage());
                            return "";
                        }
                    }));
        });

        route("/admin/analytics", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "analytics.view")) return;
            sendHtml(ex, 200, AdminPagesAnalytics.analytics(ctx(ex), analytics.overview(queryParam(ex, "server"))));
        });

        route("/admin/audit", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "audit.view")) return;
            sendHtml(ex, 200, adminRepo.renderAuditHtml(ctx(ex), queryParam(ex, "actor"), queryParam(ex, "action"),
                    queryParam(ex, "q"), parseIntOrNull(queryParam(ex, "limit"))));
        });

        route("/admin/api/live/players", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, "players.view")) return;
            sendJson(ex, 200, adminRepo.playersLiveJson(ctx(ex)));
        });

        route("/admin/api/live/bans", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, "bans.view")) return;
            sendJson(ex, 200, adminRepo.bansLiveJson(requestLang(ex)));
        });

        route("/admin/api/live/audit", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, "audit.view")) return;
            sendJson(ex, 200, adminRepo.auditLiveJson(queryParam(ex, "actor"), queryParam(ex, "action"),
                    queryParam(ex, "q"), parseIntOrNull(queryParam(ex, "limit"))));
        });

        route("/admin/api/live/stats/history", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, "stats.view")) return;
            sendJson(ex, 200, adminRepo.statsHistoryJson(queryParam(ex, "serverKey"), (int) parseLong(queryParam(ex, "limit"), 600)));
        });

        route("/admin/api/live/stream", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdminApi(ex, null)) return;
            streamSse(ex, LiveBus.subscribe(), () -> {});
        });
    }

    private void registerModeration() {
        for (String action : new String[]{"warn", "mute", "unmute", "note"}) {
            route("/admin/player/" + action, ex -> {
                if (!adminPost(ex, "players.moderate", true)) return;
                Map<String, String> form = readForm(ex);
                if (form == null) return;
                PageCtx ctx = ctx(ex);
                String xuid = form.get("xuid");
                switch (action) {
                    case "warn" -> act(ex, playerPath(xuid), ctx.t("Verwarnung gespeichert", "Warning saved"),
                            () -> moderation.warn(ctx.username(), xuid, form.get("reason")));
                    case "mute" -> {
                        String m = form.get("minutes");
                        Integer minutes = m == null || m.isBlank() ? null : (int) Math.max(1, Math.min(parseLong(m, 0), 525_600));
                        act(ex, playerPath(xuid), ctx.t("Spieler stummgeschaltet", "Player muted"),
                                () -> moderation.mute(ctx.username(), xuid, form.get("reason"), minutes));
                    }
                    case "unmute" -> act(ex, playerPath(xuid), ctx.t("Stummschaltung aufgehoben", "Unmuted"),
                            () -> moderation.unmute(ctx.username(), xuid));
                    default -> act(ex, playerPath(xuid), ctx.t("Notiz gespeichert", "Note saved"),
                            () -> moderation.note(ctx.username(), xuid, form.get("note")));
                }
            });
        }

        route("/admin/bans/templates/create", ex -> {
            if (!adminPost(ex, "bans.templates", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/bans", ctx.t("Vorlage angelegt", "Template created"),
                    () -> moderation.createTemplate(ctx.username(), form.get("name"), form.get("reason"), form.get("durations")));
        });

        route("/admin/bans/templates/delete", ex -> {
            if (!adminPost(ex, "bans.templates", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/bans", ctx.t("Vorlage gelöscht", "Template deleted"),
                    () -> moderation.deleteTemplate(ctx.username(), parseLong(form.get("id"), 0)));
        });

        route("/admin/broadcasts", ex -> {
            requireMethod(ex, "GET");
            if (!requireAdmin(ex) || !requirePerm(ex, "broadcasts.manage")) return;
            sendHtml(ex, 200, AdminPagesOps.broadcasts(ctx(ex), ops.scheduled(), adminRepo.loadServerKeys()));
        });

        route("/admin/broadcasts/create", ex -> {
            if (!adminPost(ex, "broadcasts.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            String iv = form.get("interval");
            Integer interval = iv == null || iv.isBlank() ? null : (int) parseLong(iv, 0);
            act(ex, "/admin/broadcasts", ctx.t("Ankündigung geplant", "Announcement scheduled"),
                    () -> ops.schedule(ctx.username(), form.get("target"), form.get("message"), parseStart(form), interval));
        });

        route("/admin/broadcasts/delete", ex -> {
            if (!adminPost(ex, "broadcasts.manage", true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            act(ex, "/admin/broadcasts", ctx.t("Ankündigung gelöscht", "Announcement deleted"),
                    () -> ops.unschedule(ctx.username(), parseLong(form.get("id"), 0)));
        });

        route("/admin/account/2fa/start", ex -> {
            if (!adminPost(ex, null, true)) return;
            readForm(ex);
            PageCtx ctx = ctx(ex);
            users.startTotp(ctx.username());
            sendHtml(ex, 200, adminRepo.renderAccountHtml(ctx, null, true));
        });

        route("/admin/account/2fa/confirm", ex -> {
            if (!adminPost(ex, null, true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            if (!Totp.verify(users.totpPending(ctx.username()), form.get("code"), Instant.now().getEpochSecond())) {
                sendHtml(ex, 400, adminRepo.renderAccountHtml(ctx, ctx.t("Der Code stimmt nicht, bitte erneut versuchen", "The code is wrong, please try again"), true));
                return;
            }
            users.confirmTotp(ctx.username());
            adminRepo.audit(ctx.username(), "account.2fa.enable", null);
            redirectToast(ex, "/admin/account", "success", ctx.t("2FA ist aktiv", "2FA is on"));
        });

        route("/admin/account/2fa/disable", ex -> {
            if (!adminPost(ex, null, true)) return;
            Map<String, String> form = readForm(ex);
            if (form == null) return;
            PageCtx ctx = ctx(ex);
            if (adminAuth.twoFactorRequired()) {
                sendHtml(ex, 400, adminRepo.renderAccountHtml(ctx, ctx.t("2FA ist Pflicht und kann nicht abgeschaltet werden", "2FA is mandatory and cannot be turned off")));
                return;
            }
            if (!Totp.verify(users.totpSecret(ctx.username()), form.get("code"), Instant.now().getEpochSecond())) {
                sendHtml(ex, 400, adminRepo.renderAccountHtml(ctx, ctx.t("Der Code stimmt nicht", "The code is wrong")));
                return;
            }
            users.disableTotp(ctx.username());
            adminRepo.audit(ctx.username(), "account.2fa.disable", null);
            redirectToast(ex, "/admin/account", "success", ctx.t("2FA ist aus", "2FA is off"));
        });
    }

    /** Startzeit aus dem Formular: ISO vom Browser (Ortszeit umgerechnet), sonst das Feld als UTC. */
    private static Instant parseStart(Map<String, String> form) {
        try {
            String iso = form.get("startIso");
            if (iso != null && !iso.isBlank()) return Instant.parse(iso);
            String local = form.get("start");
            return local == null || local.isBlank() ? null : java.time.LocalDateTime.parse(local).toInstant(java.time.ZoneOffset.UTC);
        } catch (Exception e) {
            throw new IllegalArgumentException("start time invalid");
        }
    }

    private void serverTokenAction(HttpExchange ex, String action) throws Exception {
        if (!adminPost(ex, "servers.manage", true)) return;
        Map<String, String> form = readForm(ex);
        if (form == null) return;
        PageCtx ctx = ctx(ex);
        String key = form.get("serverKey");
        try {
            switch (action) {
                case "create" -> {
                    String token = serversRepo.create(key);
                    adminRepo.audit(ctx.username(), "servers.create", "serverKey=" + key);
                    sendHtml(ex, 200, renderServers(ctx, key.trim().toLowerCase(), token));
                }
                case "rotate" -> {
                    String token = serversRepo.rotate(key);
                    adminRepo.audit(ctx.username(), "servers.token.rotate", "serverKey=" + key);
                    sendHtml(ex, 200, renderServers(ctx, key, token));
                }
                default -> {
                    serversRepo.revoke(key);
                    adminRepo.audit(ctx.username(), "servers.token.revoke", "serverKey=" + key);
                    redirectToast(ex, "/admin/servers", "success", ctx.t("Token gesperrt", "Token revoked"));
                }
            }
        } catch (IllegalArgumentException e) {
            redirectToast(ex, "/admin/servers", "error", e.getMessage());
        }
    }

    private String renderServers(PageCtx ctx, String newTokenFor, String newToken) throws Exception {
        var servers = serversRepo.list();
        Map<String, Integer> push = new HashMap<>();
        for (var s : servers) push.put(s.serverKey(), LiveBus.serverConnections(s.serverKey()));
        boolean shared = serverAuth.isEnabled() && cfg.serverAuth().token() != null
                && !cfg.serverAuth().token().isBlank() && !cfg.serverAuth().token().startsWith("<");
        return AdminPagesAuth.servers(ctx, servers, push, newTokenFor, newToken, shared, AdminPagesOps.alertsCard(ctx, ops.openAlerts()));
    }

    /** Führt eine Admin-Aktion aus und leitet mit Erfolgs- oder Fehlermeldung zurück. */
    @FunctionalInterface
    private interface UserAction {
        String run(PageCtx ctx, UsersRepository.TeamMember target, Map<String, String> form) throws Exception;
    }

    /** POST auf einen Benutzer (users.manage): root und geschützte Konten sind ausgenommen, zurück zur Bearbeiten-Seite. */
    private void userAction(HttpExchange ex, UserAction action) throws Exception {
        if (!adminPost(ex, "users.manage", true)) return;
        Map<String, String> form = readForm(ex);
        if (form == null) return;
        PageCtx ctx = ctx(ex);
        UsersRepository.TeamMember m = users.member(form.get("username"));
        if (m == null || m.isProtected()) {
            redirectToast(ex, "/admin/users", "error", ctx.t("Dieses Konto lässt sich hier nicht ändern", "This account cannot be changed here"));
            return;
        }
        String back = "/admin/users/edit?u=" + URLEncoder.encode(m.username(), StandardCharsets.UTF_8);
        try {
            redirectToast(ex, back, "success", action.run(ctx, m, form));
        } catch (IllegalArgumentException e) {
            redirectToast(ex, back, "error", e.getMessage());
        }
    }

    private void act(HttpExchange ex, String back, String successMsg, ExchangeHandler action) throws IOException {
        try {
            action.run();
            redirectToast(ex, back, "success", successMsg);
        } catch (IllegalArgumentException e) {
            redirectToast(ex, back, "error", e.getMessage());
        } catch (Exception e) {
            System.err.println("[Helmvard] Admin action failed: " + e);
            redirectToast(ex, back, "error", ctx(ex).t("Aktion fehlgeschlagen, Details im Server-Log", "Action failed, see server log"));
        }
    }

    private PageCtx ctx(HttpExchange ex) {
        var perms = adminAuth.permissions(ex);
        Map<String, Integer> badges = new HashMap<>();
        try {
            if (perms.contains("servers.manage")) badges.put("servers", ops.openAlerts().size());
            String u = adminAuth.loggedInUsername(ex);
            if (u != null && perms.contains("chat.use")) badges.put("chat", (int) Math.min(999, chat.unreadTotal(u)));
        } catch (Exception e) {
            System.err.println("[Helmvard] Badge counts failed: " + e.getMessage());
        }
        String user = adminAuth.loggedInUsername(ex);
        boolean tour = false;
        try {
            tour = user != null && !adminAuth.needsPasswordChange(ex) && !adminAuth.needsTwoFactorSetup(ex) && !users.onboarded(user);
        } catch (Exception e) {
            System.err.println("[Helmvard] Onboarding check failed: " + e.getMessage());
        }
        return new PageCtx(adminRepo.serverName(), requestLang(ex), user, perms, badges, adminAuth.avatarVersion(ex), tour);
    }

    private static String playerPath(String xuid) {
        return "/admin/player?xuid=" + URLEncoder.encode(xuid == null ? "" : xuid, StandardCharsets.UTF_8);
    }

    private boolean requireAdmin(HttpExchange ex) throws IOException {
        if (setupToken != null) {
            redirect(ex, "/admin/login");
            return false;
        }
        if (adminAuth.isLoggedIn(ex)) return true;
        redirect(ex, "/admin/login");
        return false;
    }

    private boolean requirePerm(HttpExchange ex, String permKey) throws Exception {
        if (adminAuth.needsPasswordChange(ex)) {
            redirectToast(ex, "/admin/account", "error", ctx(ex).t("Lege zuerst ein eigenes Passwort fest", "Set your own password first"));
            return false;
        }
        if (adminAuth.needsTwoFactorSetup(ex)) {
            redirectToast(ex, "/admin/account", "error", ctx(ex).t("Richte zuerst 2FA ein", "Set up 2FA first"));
            return false;
        }
        if (permKey == null || adminAuth.hasPermission(ex, permKey)) return true; // null: jedes Teammitglied
        // Ohne Recht auf die Spielerliste würde eine Weiterleitung dorthin im Kreis laufen
        if (!adminAuth.hasPermission(ex, "players.view")) {
            sendHtml(ex, 403, adminRepo.renderAccountHtml(ctx(ex), ctx(ex).t("Dafür fehlt dir das Recht", "You lack the permission for this")));
            return false;
        }
        redirectToast(ex, "/admin/players", "error", ctx(ex).t("Dafür fehlt dir das Recht", "You lack the permission for this"));
        return false;
    }

    /** Für JSON- und SSE-Endpunkte: 401/403 statt Weiterleitung. */
    private boolean requireAdminApi(HttpExchange ex, String permKey) throws IOException {
        if (!adminAuth.isLoggedIn(ex)) {
            sendError(ex, 401, "unauthorized", null);
            return false;
        }
        if (adminAuth.needsPasswordChange(ex) || adminAuth.needsTwoFactorSetup(ex) || (permKey != null && !adminAuth.hasPermission(ex, permKey))) {
            sendError(ex, 403, "forbidden", null);
            return false;
        }
        return true;
    }

    /**
     * Gemeinsame Prüfung für Formular-POSTs: Methode, Herkunft (gegen CSRF), Login und Recht.
     *
     * @param permKey     benötigtes Recht oder null
     * @param needsLogin  false für Login, Logout und Cookie-Entscheidung
     */
    private boolean adminPost(HttpExchange ex, String permKey, boolean needsLogin) throws Exception {
        requireMethod(ex, "POST");
        if (!sameOrigin(ex)) {
            sendText(ex, 403, "text/plain; charset=utf-8", "cross-site request blocked");
            return false;
        }
        if (!needsLogin) return true;
        if (!requireAdmin(ex)) return false;
        return permKey == null || requirePerm(ex, permKey);
    }

    /**
     * Blockt Formular-POSTs von fremden Seiten. Browser schicken {@code Sec-Fetch-Site} bzw. {@code Origin} mit;
     * fehlen beide (alte Clients, curl), entscheidet das SameSite-Cookie.
     */
    static boolean sameOrigin(HttpExchange ex) {
        String site = ex.getRequestHeaders().getFirst("Sec-Fetch-Site");
        if (site != null) return site.equals("same-origin") || site.equals("none");
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) return true;
        String host = ex.getRequestHeaders().getFirst("Host");
        try {
            URI o = URI.create(origin);
            String originHost = o.getPort() == -1 ? o.getHost() : o.getHost() + ":" + o.getPort();
            return host != null && host.equalsIgnoreCase(originHost);
        } catch (Exception e) {
            return false;
        }
    }

    // ================================================================ Infrastruktur

    @FunctionalInterface
    private interface ExchangeHandler {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface Route {
        void handle(HttpExchange ex) throws Exception;
    }

    private void route(String path, Route r) {
        server.createContext(path, ex -> handleSafely(ex, () -> r.handle(ex)));
    }

    private static void handleSafely(HttpExchange ex, ExchangeHandler h) {
        var headers = ex.getResponseHeaders();
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "same-origin");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Content-Security-Policy", CSP);
        try {
            h.run();
        } catch (MethodNotAllowed e) {
            safeText(ex, 405, "method not allowed");
        } catch (BodyTooLarge e) {
            safeText(ex, 413, "request body too large");
        } catch (IOException clientDisconnected) {
            // Client hat die Verbindung geschlossen
        } catch (Exception e) {
            // Details nur ins Log, nie an den Client
            System.err.println("[Helmvard] " + ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " failed: " + e);
            safeText(ex, 500, "internal error");
        } finally {
            ex.close();
        }
    }

    private static void safeText(HttpExchange ex, int status, String text) {
        try {
            sendText(ex, status, "text/plain; charset=utf-8", text);
        } catch (Exception ignored) {
            // Antwort war schon unterwegs
        }
    }

    /** Hält eine SSE-Verbindung offen, bis der Client trennt. {@code onKeepAlive} läuft alle 15 s. */
    private static void streamSse(HttpExchange ex, LiveBus.Subscriber sub, Runnable onKeepAlive) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache, no-store, must-revalidate");
        ex.getResponseHeaders().set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream os = ex.getResponseBody()) {
            writeSse(os, "hello", "{\"ok\":true}");
            while (true) {
                LiveBus.SseEvent ev = sub.poll(15_000);
                if (ev == null) {
                    os.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    onKeepAlive.run();
                    continue;
                }
                writeSse(os, ev.event(), ev.dataJson());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            LiveBus.unsubscribe(sub);
        }
    }

    private static void writeSse(OutputStream os, String event, String jsonOneLine) throws IOException {
        String data = (jsonOneLine == null ? "{}" : jsonOneLine).replace('\n', ' ').replace('\r', ' ');
        os.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static boolean isMethod(HttpExchange ex, String method) {
        return method.equalsIgnoreCase(ex.getRequestMethod());
    }

    private static void requireMethod(HttpExchange ex, String method) throws MethodNotAllowed {
        if (!isMethod(ex, method)) throw new MethodNotAllowed();
    }

    private static final class MethodNotAllowed extends Exception {}

    private static final class BodyTooLarge extends IOException {}

    private static Lang requestLang(HttpExchange ex) {
        return Lang.fromCookieOrDefault(AdminAuth.cookie(ex, LANG_COOKIE));
    }

    private void touchServerSeen(String serverKey) {
        if (serverKey == null || serverKey.isBlank()) return;
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE servers SET last_seen_at=CURRENT_TIMESTAMP(3) WHERE server_key=?")) {
            ps.setString(1, serverKey.trim());
            ps.executeUpdate();
        } catch (Exception e) {
            System.err.println("[Helmvard] touchServerSeen failed: " + e.getMessage());
        }
    }

    /** Liest den Body bis 1 MB; größere Anfragen werden mit 413 abgelehnt. */
    private static byte[] readBody(HttpExchange ex) throws IOException {
        return readBody(ex, MAX_BODY_BYTES);
    }

    private static byte[] readBody(HttpExchange ex, int limit) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > limit) throw new BodyTooLarge();
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static Map<String, String> readForm(HttpExchange ex) throws IOException {
        return parseForm(new String(readBody(ex), StandardCharsets.UTF_8));
    }

    static Map<String, String> parseForm(String urlEncoded) {
        Map<String, String> out = new HashMap<>();
        if (urlEncoded == null || urlEncoded.isBlank()) return out;
        for (String part : urlEncoded.split("&")) {
            int idx = part.indexOf('=');
            String k = idx < 0 ? part : part.substring(0, idx);
            String v = idx < 0 ? "" : part.substring(idx + 1);
            out.putIfAbsent(urlDecode(k), urlDecode(v));
        }
        return out;
    }

    private static String queryParam(HttpExchange ex, String key) {
        String q = ex.getRequestURI().getRawQuery();
        return q == null ? null : parseForm(q).get(key);
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return s;
        }
    }

    /** Nur lokale Pfade, sonst ließe sich über "back" auf fremde Seiten umleiten. */
    static String safeBack(String back) {
        // Browser entfernen Tab/Zeilenumbruch und lesen Backslash wie "/": "/<TAB>/evil" würde sonst zu "//evil"
        if (back == null || !back.startsWith("/") || back.startsWith("//")
                || back.indexOf('\\') >= 0 || back.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) return "/admin/players";
        return back;
    }

    private static long parseLong(String s, long def) {
        try {
            return s == null ? def : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static Integer parseIntOrNull(String s) {
        try {
            return (s == null || s.isBlank()) ? null : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void redirect(HttpExchange ex, String location) throws IOException {
        ex.getResponseHeaders().set("Location", location);
        ex.sendResponseHeaders(302, -1);
    }

    /** Weiterleitung mit Meldung; die Seite zeigt sie als Toast und entfernt sie aus der URL. */
    private static void redirectToast(HttpExchange ex, String path, String type, String msg) throws IOException {
        String sep = path.contains("?") ? "&" : "?";
        redirect(ex, path + sep + "toastType=" + type + "&toast=" + URLEncoder.encode(msg == null ? "" : msg, StandardCharsets.UTF_8));
    }

    private static void sendEmpty(HttpExchange ex, int status) throws IOException {
        ex.sendResponseHeaders(status, -1);
    }

    private static void sendError(HttpExchange ex, int status, String error, String details) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", error);
        if (details != null) out.put("details", details);
        sendJson(ex, status, Json.write(out));
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        sendText(ex, status, "application/json; charset=utf-8", json);
    }

    private static void sendHtml(HttpExchange ex, int status, String html) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        sendText(ex, status, "text/html; charset=utf-8", html);
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String text) throws IOException {
        sendBytes(ex, status, contentType, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange ex, int status, String contentType, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length == 0) return;
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
