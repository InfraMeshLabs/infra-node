package com.inframesh.node.dto.router;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.inframesh.node.enums.ExecutionLocation;

/**
 * One AI a Worker can use to serve a request.
 * <p>
 * {@code executionLocation} may be {@code null} for candidates registered
 * before this field existed; Router must treat an unknown location as unsafe
 * for private requests (fail-closed).
 */
public record ModelInfo(
        String provider,
        String modelName,
        // An unknown value reads as null, which already means "unknown - not local" (unsafe for private data) - wire-protocol.md §7, since 0.1.15.
        @JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
        ExecutionLocation executionLocation
) {
}
