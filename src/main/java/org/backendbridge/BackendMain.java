package org.backendbridge;

import org.backendbridge.repo.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
 */
public final class BackendMain {

    private BackendMain() {}

    public static void main(String[] args) throws Exception {
        Path cfgPath = (args.length >= 1 && args[0] != null && !args[0].isBlank())
                ? Path.of(args[0].trim())
                : Path.of("backend.yml");

        AppConfig.ensureConfigFileExists(cfgPath);
        System.out.println("[BackendBridgeService] Using config: " + cfgPath.toAbsolutePath());

        AppConfig cfg = AppConfig.load(cfgPath);

        Db db = new Db(cfg.db());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown(null, db), "bb-shutdown"));
        db.migrate();

        ServerAuth serverAuth = new ServerAuth(cfg.serverAuth(), db);
        ServersRepository serversRepo = new ServersRepository(db, serverAuth);

        SecretBox box = SecretBox.fromBase64(cfg.admin().dataKey());
        if (!box.enabled()) {
            System.out.println("[BackendBridgeService] WARNING: no dataKey set, 2FA secrets are stored unencrypted (set BB_DATA_KEY).");
        }
        UsersRepository usersRepo = new UsersRepository(db, box);
        usersRepo.ensureRootExists(cfg.admin().rootPasswordHash());
        int sealed = usersRepo.sealLegacyTotpSecrets();
        if (sealed > 0) System.out.println("[BackendBridgeService] Encrypted 2FA secrets of " + sealed + " user(s).");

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

        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown(http, db), "bb-shutdown-2"));

        http.start();
        startConsoleThread(http, db, usersRepo);

        Thread.currentThread().join();
    }

    private static void shutdown(HttpApiServer http, Db db) {
        try { if (http != null) http.stop(); } catch (Exception ignored) {}
        try { if (db != null) db.close(); } catch (Exception ignored) {}
    }

    private static void startConsoleThread(HttpApiServer http, Db db, UsersRepository usersRepo) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                System.out.println("[BackendBridgeService] Commands: /stop | stop | exit | quit | resetroot <newPassword> | reset2fa <user>");

                String line;
                while ((line = br.readLine()) != null) {
                    String cmdLine = line.trim();
                    if (cmdLine.isEmpty()) continue;

                    if (equalsAnyIgnoreCase(cmdLine, "/stop", "stop", "exit", "quit")) {
                        System.out.println("[BackendBridgeService] Stopping...");
                        shutdown(http, db);
                        System.out.println("[BackendBridgeService] Bye.");
                        System.exit(0);
                        return;
                    }

                    if (cmdLine.regionMatches(true, 0, "resetroot ", 0, "resetroot ".length())) {
                        String newPass = cmdLine.substring("resetroot ".length()).trim();
                        if (newPass.isBlank()) {
                            System.out.println("[BackendBridgeService] Usage: resetroot <newPassword>");
                            continue;
                        }
                        try {
                            usersRepo.resetPasswordRaw("root", newPass);
                            System.out.println("[BackendBridgeService] Root password updated.");
                        } catch (Exception e) {
                            System.out.println("[BackendBridgeService] resetroot failed: " + e.getClass().getSimpleName());
                        }
                        continue;
                    }

                    if (cmdLine.regionMatches(true, 0, "reset2fa ", 0, "reset2fa ".length())) {
                        String user = cmdLine.substring("reset2fa ".length()).trim();
                        try {
                            usersRepo.disableTotp(user);
                            System.out.println("[BackendBridgeService] 2FA turned off for " + user + ".");
                        } catch (Exception e) {
                            System.out.println("[BackendBridgeService] reset2fa failed: " + e.getMessage());
                        }
                        continue;
                    }

                    System.out.println("[BackendBridgeService] Unknown command: " + cmdLine);
                }
            } catch (Exception e) {
                System.out.println("[BackendBridgeService] Console input disabled: " + e.getClass().getSimpleName());
            }
        }, "bb-console");

        t.setDaemon(true);
        t.start();
    }

    private static boolean equalsAnyIgnoreCase(String s, String... any) {
        for (String a : any) if (a != null && a.equalsIgnoreCase(s)) return true;
        return false;
    }
}