package org.backendbridge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Gemeinsamer Jackson-Mapper. JSON wird nie von Hand zusammengesetzt.
 */
public final class Json {

    private Json() {}

    public static final ObjectMapper OM = new ObjectMapper()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /** Serialisiert ein Objekt; Fehler sind hier Programmierfehler und werden unchecked geworfen. */
    public static String write(Object value) {
        try {
            return OM.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }
}
