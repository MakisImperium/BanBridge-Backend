package org.helmvard.plugin.core;

import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Für Plattformen ohne java.util.logging (Nukkit, PNX, Geyser): leitet an deren Logger weiter. */
public final class Logs {

    private Logs() {}

    public static Logger bridge(String name, Consumer<String> info, Consumer<String> warn) {
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.setLevel(Level.INFO);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) {
                if (r.getLevel().intValue() >= Level.WARNING.intValue()) warn.accept(r.getMessage());
                else info.accept(r.getMessage());
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        return log;
    }
}
