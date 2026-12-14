package org.helmvard.plugin.api;

public record CommandAckRequest(
        String serverKey,
        long id
) {}