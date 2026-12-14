package org.backendbridge;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Gemeinsamer Jackson-Mapper (Jackson 3: unveränderlich, Datumswerte als ISO-Text).
 * JSON wird nie von Hand zusammengesetzt.
 */
public final class Json {

    private Json() {}

    public static final ObjectMapper OM = JsonMapper.builder().build();

    /** Serialisiert ein Objekt; Fehler sind hier Programmierfehler und werden unchecked geworfen. */
    public static String write(Object value) {
        try {
            return OM.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }
}
