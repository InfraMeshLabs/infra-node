package com.inframesh.node.dto;

import com.inframesh.node.enums.NodeStatus;

import java.util.List;

/**
 * @param capabilities names of the {@link com.inframesh.node.enums.NodeCapability} values the node declares
 *                     ({@code infra.node.capabilities}); empty when it declares none. Absent on nodes predating
 *                     this field. Read it with {@link com.inframesh.node.enums.NodeCapability#parse} - names the
 *                     reader does not know are dropped, and anything absent means "not supported".
 */
public record NodeHealthResponse(
        NodeStatus status,
        SystemInfo system,
        RuntimeInfo runtime,
        List<String> capabilities
) {

    public NodeHealthResponse(NodeStatus status, SystemInfo system, RuntimeInfo runtime) {
        this(status, system, runtime, List.of());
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
