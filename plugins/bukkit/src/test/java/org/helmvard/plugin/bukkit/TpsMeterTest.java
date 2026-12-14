package org.helmvard.plugin.bukkit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TpsMeterTest {

    private static final long MS = 1_000_000L;

    @Test
    void noValueBeforeTwoSamples() {
        var m = new TpsMeter();
        assertNull(m.tps());
        m.sample(0);
        assertNull(m.tps());
    }

    @Test
    void twentyTicksIn1250msIs16Tps() {
        var m = new TpsMeter();
        m.sample(0);
        m.sample(1250 * MS);
        assertEquals(16.0, m.tps(), 1e-9);
    }

    @Test
    void neverAbove20() {
        var m = new TpsMeter();
        m.sample(0);
        m.sample(900 * MS);
        assertEquals(20.0, m.tps(), 1e-9);
    }

    @Test
    void averagesOverLastMinuteOnly() {
        var m = new TpsMeter();
        long t = 0;
        m.sample(t);
        t += 2000 * MS;          // ein alter Hänger: 10 TPS
        m.sample(t);
        for (int i = 0; i < 60; i++) {
            t += 1000 * MS;      // danach eine volle Minute gesund
            m.sample(t);
        }
        assertEquals(20.0, m.tps(), 1e-9);
    }
}
