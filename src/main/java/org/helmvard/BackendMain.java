package org.helmvard;

import org.helmvard.repo.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Application entrypoint.
 *
 * Boot:
 * - ensure external config exists (create template if missing)
 * - load external config
 * - connect DB and migrate schema (Flyway)
 * - ensure root exists
 * - start HTTP server
 * - start console commands (/stop, stop, exit, quit, resetroot <pw>)
 * - or, with "admin resetroot|reset2fa <user>", run one maintenance command and exit
 */
public final class BackendMain {

    private BackendMain() {}

    public static void main(String[] args) throws Exception {
        // "admin <befehl> …": Wartung ohne laufende Konsole, z. B. aus start.sh im Docker-Container
        if (args.length >= 2 && "admin".equals(args[0])) {
            System.exit(adminCommand(args));
            return;
        }
        Path cfgPath = configPath(args.length >= 1 ? args[0] : null);

        AppConfig.ensureConfigFileExists(cfgPath);
        System.out.println("[Helmvard] Using config: " + cfgPath.toAbsolutePath());

        AppConfig cfg = AppConfig.load(cfgPath);

        Db db = new Db(cfg.db());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown(null, db), "hv-shutdown"));
        db.migrate();

        ServerAuth serverAuth = new ServerAuth(cfg.serverAuth(), db);
        ServersRepository serversRepo = new ServersRepository(db, serverAuth);

        SecretBox box = SecretBox.fromBase64(cfg.admin().dataKey());
        if (!box.enabled()) {
            System.out.println("[Helmvard] WARNING: no dataKey set, 2FA secrets are stored unencrypted (set HV_DATA_KEY).");
        }
        UsersRepository usersRepo = new UsersRepository(db, box);
        // Leere Datenbank ohne vorgegebenes Root-Passwort: Einrichtung im Browser über einen geheimen Einmal-Link
        String setupToken = null;
        if (cfg.admin().rootPasswordHash().isBlank() && !usersRepo.hasUsers()) {
            String preset = System.getenv("HV_SETUP_TOKEN");
            setupToken = preset != null && preset.length() >= 16 ? preset.trim() : UsersRepository.generatePassword().replace("-", "");
            System.out.println("[Helmvard] ==========================================================");
            System.out.println("[Helmvard] Setup pending. Open the setup assistant in your browser:");
            System.out.println("[Helmvard]   http://<host>:" + cfg.web().port() + "/setup?token=" + setupToken);
            System.out.println("[Helmvard] ==========================================================");
        } else {
            usersRepo.ensureRootExists(cfg.admin().rootPasswordHash());
        }
        int sealed = usersRepo.sealLegacyTotpSecrets();
        if (sealed > 0) System.out.println("[Helmvard] Encrypted 2FA secrets of " + sealed + " user(s).");

        MetricsRepository metricsRepo = new MetricsRepository(db);
        StatsRepository statsRepo = new StatsRepository(db);
        PresenceRepository presenceRepo = new PresenceRepository(db);

        BansRepository bansRepo = new BansRepository(db, 500);
        CommandsRepository commandsRepo = new CommandsRepository(db);

        Discord.configure(cfg.features().discordWebhookUrl());
        AuditRepository audit = new AuditRepository(db);
        ModerationRepository moderation = new ModerationRepository(db, commandsRepo, audit);

        AdminAuth adminAuth = new AdminAuth(db, box, cfg.admin().require2fa());
        AdminRepository adminRepo = new AdminRepository(
                db,
                cfg.admin().serverName(),
                cfg.admin().broadcastPrefix(),
                usersRepo,
                metricsRepo,
                moderation
        );
        OperationsRepository ops = new OperationsRepository(db, adminRepo, audit);

        HttpApiServer http = new HttpApiServer(
                cfg,
                db,
                serverAuth,
                adminAuth,
                statsRepo,
                bansRepo,
                metricsRepo,
                presenceRepo,
                commandsRepo,
                serversRepo,
                adminRepo,
                moderation,
                ops,
                usersRepo
        );

        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown(http, db), "hv-shutdown-2"));
        http.setSetupToken(setupToken);

        http.start();
        startConsoleThread(http, db, usersRepo);

        Thread.currentThread().join();
    }

    /** Ohne Argument: helmvard.yml, eine vorhandene backend.yml (vor der Umbenennung) wird weiter genutzt. */
    private static Path configPath(String arg) {
        if (arg != null && !arg.isBlank()) return Path.of(arg.trim());
        return Files.exists(Path.of("backend.yml")) && !Files.exists(Path.of("helmvard.yml")) ? Path.of("backend.yml") : Path.of("helmvard.yml");
    }

    /**
     * Wartungsbefehle: {@code admin resetroot [config]} (neues Passwort aus HV_NEW_PASSWORD) und
     * {@code admin reset2fa <user> [config]}. Das Passwort steht bewusst nicht in den Argumenten (Prozessliste).
     */
    private static int adminCommand(String[] args) {
        String cmd = args[1];
        boolean needsUser = "reset2fa".equals(cmd);
        String user = needsUser && args.length >= 3 ? args[2] : null;
        Path cfgPath = configPath(args.length > (needsUser ? 3 : 2) ? args[needsUser ? 3 : 2] : null);
        try {
            AppConfig.ensureConfigFileExists(cfgPath);
            AppConfig cfg = AppConfig.load(cfgPath);
            Db db = new Db(cfg.db());
            try {
                db.migrate();
                UsersRepository users = new UsersRepository(db, SecretBox.fromBase64(cfg.admin().dataKey()));
                switch (cmd) {
                    case "resetroot" -> {
                        String pw = System.getenv("HV_NEW_PASSWORD");
                        if (pw == null || pw.isBlank()) {
                            System.err.println("Set HV_NEW_PASSWORD to the new root password.");
                            return 2;
                        }
                        PasswordUtil.checkNewPassword("root", pw); // vor dem Anlegen prüfen, sonst entstünde root mit schwachem Passwort
                        users.ensureRootExists(PasswordUtil.hashPbkdf2(pw));
                        users.resetPasswordRaw("root", pw);
                        System.out.println("Root password updated.");
                    }
                    case "reset2fa" -> {
                        if (user == null || user.isBlank()) {
                            System.err.println("Usage: admin reset2fa <user>");
                            return 2;
                        }
                        users.disableTotp(user);
                        System.out.println("2FA turned off for " + user + ". It is set up again at next sign-in.");
                    }
                    default -> {
                        System.err.println("Unknown admin command: " + cmd + " (resetroot, reset2fa)");
                        return 2;
                    }
                }
                return 0;
            } finally {
                db.close();
            }
        } catch (IllegalArgumentException e) {
            System.err.println("Failed: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            System.err.println("Failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return 1;
        }
    }

    private static void shutdown(HttpApiServer http, Db db) {
        try { if (http != null) http.stop(); } catch (Exception ignored) {}
        try { if (db != null) db.close(); } catch (Exception ignored) {}
    }

    private static void startConsoleThread(HttpApiServer http, Db db, UsersRepository usersRepo) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                System.out.println("[Helmvard] Commands: /stop | stop | exit | quit | resetroot <newPassword> | reset2fa <user>");

                String line;
                while ((line = br.readLine()) != null) {
                    String cmdLine = line.trim();
                    if (cmdLine.isEmpty()) continue;

                    if (equalsAnyIgnoreCase(cmdLine, "/stop", "stop", "exit", "quit")) {
                        System.out.println("[Helmvard] Stopping...");
                        shutdown(http, db);
                        System.out.println("[Helmvard] Bye.");
                        System.exit(0);
                        return;
                    }

                    if (cmdLine.regionMatches(true, 0, "resetroot ", 0, "resetroot ".length())) {
                        String newPass = cmdLine.substring("resetroot ".length()).trim();
                        if (newPass.isBlank()) {
                            System.out.println("[Helmvard] Usage: resetroot <newPassword>");
                            continue;
                        }
                        try {
                            usersRepo.resetPasswordRaw("root", newPass);
                            System.out.println("[Helmvard] Root password updated.");
                        } catch (Exception e) {
                            System.out.println("[Helmvard] resetroot failed: " + e.getClass().getSimpleName());
                        }
                        continue;
                    }

                    if (cmdLine.regionMatches(true, 0, "reset2fa ", 0, "reset2fa ".length())) {
                        String user = cmdLine.substring("reset2fa ".length()).trim();
                        try {
                            usersRepo.disableTotp(user);
                            System.out.println("[Helmvard] 2FA turned off for " + user + ".");
                        } catch (Exception e) {
                            System.out.println("[Helmvard] reset2fa failed: " + e.getMessage());
                        }
                        continue;
                    }

                    System.out.println("[Helmvard] Unknown command: " + cmdLine);
                }
            } catch (Exception e) {
                System.out.println("[Helmvard] Console input disabled: " + e.getClass().getSimpleName());
            }
        }, "hv-console");

        t.setDaemon(true);
        t.start();
    }

    private static boolean equalsAnyIgnoreCase(String s, String... any) {
        for (String a : any) if (a != null && a.equalsIgnoreCase(s)) return true;
        return false;
    }
}