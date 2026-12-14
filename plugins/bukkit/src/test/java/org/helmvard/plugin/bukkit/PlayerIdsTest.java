package org.helmvard.plugin.bukkit;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlayerIdsTest {

    private static final UUID JAVA = UUID.fromString("069A79F4-44E9-4726-A5BE-E5B0A8BD5D8B");

    @Test
    void idForJavaPlayerWithoutFloodgate() {
        assertEquals("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", PlayerIds.id(JAVA, null));
    }

    @Test
    void javaPlayerOnFloodgateServerKeepsUuid() {
        assertEquals("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", PlayerIds.id(JAVA, uuid -> null));
    }

    @Test
    void bedrockPlayerViaFloodgateGetsXuid() {
        assertEquals("2535412345678901", PlayerIds.id(JAVA, uuid -> "2535412345678901"));
    }

    @Test
    void blankXuidFallsBackToUuid() {
        assertEquals("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", PlayerIds.id(JAVA, uuid -> " "));
    }

    @Test
    void floodgateUuidRevealsXuidWithoutFloodgateApi() {
        // Floodgate baut die UUID als new UUID(0, xuid)
        assertEquals("2535412345678901", PlayerIds.id(new UUID(0, 2535412345678901L), null));
    }
}
