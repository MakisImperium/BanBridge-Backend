package org.helmvard.plugin.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LogsTest {

    @Test
    void bridgeRoutesByLevel() {
        List<String> info = new ArrayList<>(), warn = new ArrayList<>();
        var log = Logs.bridge("t", info::add, warn::add);
        log.info("a");
        log.warning("b");
        log.severe("c");
        assertEquals(List.of("a"), info);
        assertEquals(List.of("b", "c"), warn);
    }
}
