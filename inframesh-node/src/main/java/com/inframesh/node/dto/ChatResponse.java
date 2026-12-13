package com.inframesh.node.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.inframesh.node.enums.FinishReason;

import java.util.List;

/**
 * Result of a non-streaming chat invocation. The response is always from the
 * assistant; {@code toolCalls} is populated when the model requests one or
 * more tool invocations instead of, or alongside, {@code message}.
 */
public record ChatResponse(
        String message,
        List<ToolCall> toolCalls,
        // An unknown value (a newer Worker) reads as null - "no finish reason" - instead of failing the whole reply (wire-protocol.md §7, since 0.1.15).
        @JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
        FinishReason finishReason,
        Usage usage
) {

    public ChatResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public ChatResponse(String message, Usage usage) {
        this(message, List.of(), null, usage);
    }
}
