package com.inframesh.node.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.inframesh.node.enums.NodeStatus;

import java.util.List;

/**
 * @param capabilities names of the {@link com.inframesh.node.enums.NodeCapability} values the node declares
 *                     ({@code infra.node.capabilities}); empty when it declares none. Absent on nodes predating
 *                     this field. Read it with {@link com.inframesh.node.enums.NodeCapability#parse} - names the
 *                     reader does not know are dropped, and anything absent means "not supported".
 * @param capabilityRevision which capability contract {@code capabilities} follows - a contract number, not an SDK or endpoint
 *                     version. {@link #CAPABILITY_REVISION} (reported by SDK {@code 0.1.10} and later): the tool capabilities
 *                     ({@code TOOL_CALLING}, {@code TOOL_CHOICE_*}) are part of the declaration, so a missing one means the node
 *                     does not support it. Absent / null (an older node, or health built for a runtime without this SDK): the
 *                     node could not say whether it supports tools. Any other value: unknown - never read as
 *                     {@link #CAPABILITY_REVISION}. See {@link #declaresToolCapabilities()}.
 */
public record NodeHealthResponse(
        // An unknown value reads as null: not UP - the receiver treats the node as unavailable (wire-protocol.md §7, since 0.1.15).
        @JsonFormat(with = JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
        NodeStatus status,
        SystemInfo system,
        RuntimeInfo runtime,
        List<String> capabilities,
        Integer capabilityRevision
) {

    /** The capability contract this SDK reports in its own health ({@code NodeHealthService}). */
    public static final int CAPABILITY_REVISION = 2;

    public NodeHealthResponse(NodeStatus status, SystemInfo system, RuntimeInfo runtime) {
        this(status, system, runtime, List.of());
    }

    /** Without a capability revision (as before {@code 0.1.10}): tool support unknown. */
    public NodeHealthResponse(NodeStatus status, SystemInfo system, RuntimeInfo runtime, List<String> capabilities) {
        this(status, system, runtime, capabilities, null);
    }

    /**
     * Whether {@code capabilities} is a complete declaration of the tool capabilities ({@link #CAPABILITY_REVISION} exactly):
     * then a tool capability it lacks is explicitly unsupported. False for an absent or unknown revision - tool support unknown.
     */
    public boolean declaresToolCapabilities() {
        return capabilityRevision != null && capabilityRevision == CAPABILITY_REVISION;
    }

    public record SystemInfo(
            CpuInfo cpu,
            MemoryInfo memory,
            List<GpuInfo> gpus
    ) {
    }

    public record RuntimeInfo(
            Integer activeRequests
    ) {
    }

    public record CpuInfo(
            String name,
            Double usage
    ) {
    }

    public record MemoryInfo(
            Long total,
            Long used,
            Long available
    ) {
    }

    public record GpuInfo(
            Integer index,
            String name,
            Double usage,
            Long totalMemory,
            Long usedMemory,
            Long availableMemory
    ) {
    }

}
