package org.helmvard.plugin.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/** Gewünschter Zustand aus dem Panel: kommt als Antwort auf das Inventar und per Befehl APPLY_CONTROLS. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ControlsResponse(List<String> disabledPlugins, List<String> blockedCommands) {}
