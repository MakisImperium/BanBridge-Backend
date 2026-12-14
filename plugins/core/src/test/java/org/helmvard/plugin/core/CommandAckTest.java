package org.helmvard.plugin.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** Panel-Befehle gegen einen echten HTTP-Stub: Cursor und SHUTDOWN erst nach erfolgreichem ACK. */
class CommandAckTest {

    @TempDir Path dir;
    HttpServer server;
    final List<String> polledSince = new CopyOnWriteArrayList<>();
    final List<String> acks = new CopyOnWriteArrayList<>();
    final AtomicBoolean ackTwoFails = new AtomicBoolean(true);

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void cursorAndShutdownWaitForSuccessfulAck() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/server/commands/poll", ex -> {
            String q = ex.getRequestURI().getQuery();
            polledSince.add(q.substring(q.indexOf("sinceId=") + 8));
            byte[] body = """
                {"commands":[
                  {"id":1,"cmdType":"BROADCAST","payloadJson":"{\\"message\\":\\"hallo\\"}"},
                  {"id":2,"cmdType":"SHUTDOWN","payloadJson":"{}"}]}""".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/api/server/commands/ack", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean two = req.contains("\"id\":2") || req.contains("\"commandId\":2");
            acks.add(two ? "2" : "1");
            int status = two && ackTwoFails.get() ? 400 : 200;
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();

        Files.writeString(dir.resolve("config.yml"), """
            api:
              baseUrl: "http://127.0.0.1:%d"
              serverKey: "lobby"
              serverToken: "t"
            sync:
              httpMaxAttempts: 1
            """.formatted(server.getAddress().getPort()));

        var platform = new HelmvardCoreTest.FakePlatform(dir);
        platform.online.add(new PlayerRef("123", "Steve", null, null, null, null));
        var core = new HelmvardCore(platform);
        core.start();

        core.pollCommands();
        waitFor(() -> acks.contains("2"));
        assertTrue(platform.messages.contains("123:hallo"), "Befehl 1 ausgeführt");
        assertEquals(0, platform.shutdowns.get(), "kein SHUTDOWN ohne erfolgreiches ACK");

        ackTwoFails.set(false);
        waitFor(() -> { core.pollCommands(); return polledSince.size() >= 2; });
        assertEquals("1", polledSince.get(1), "Cursor steht nach fehlgeschlagenem ACK auf dem letzten bestätigten Befehl");
        waitFor(() -> platform.shutdowns.get() == 1);
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        // großzügig: auf GitHub-Runnern brauchte der erste Abruf schon ~10 s, lokal < 1 s
        long until = System.currentTimeMillis() + 30_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > until) fail("timeout");
            Thread.sleep(25);
        }
    }
}
