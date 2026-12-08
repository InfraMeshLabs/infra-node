package com.inframesh.node.service;

import com.inframesh.node.collector.GpuHealthCollector;
import com.inframesh.node.collector.SystemHealthCollector;
import com.inframesh.node.dto.NodeHealthResponse;
import com.inframesh.node.dto.NodeHealthResponse.RuntimeInfo;
import com.inframesh.node.dto.NodeHealthResponse.SystemInfo;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.NodeStatus;
import com.inframesh.node.monitor.ActiveRequestCounter;

import java.util.List;
import java.util.Set;

public class NodeHealthService {

    private final SystemHealthCollector systemHealthCollector;
    private final GpuHealthCollector gpuHealthCollector;
    private final ActiveRequestCounter activeRequestCounter;
    private final List<String> capabilities;

    public NodeHealthService(SystemHealthCollector systemHealthCollector, GpuHealthCollector gpuHealthCollector, ActiveRequestCounter activeRequestCounter) {
        this(systemHealthCollector, gpuHealthCollector, activeRequestCounter, Set.of());
    }

    /** @param capabilities reported as {@code NodeHealthResponse.capabilities} (sorted names), with {@code NodeHealthResponse.CAPABILITY_REVISION} */
    public NodeHealthService(SystemHealthCollector systemHealthCollector, GpuHealthCollector gpuHealthCollector, ActiveRequestCounter activeRequestCounter,
                             Set<NodeCapability> capabilities) {
        this.systemHealthCollector = systemHealthCollector;
        this.gpuHealthCollector = gpuHealthCollector;
        this.activeRequestCounter = activeRequestCounter;
        this.capabilities = capabilities.stream().sorted().map(Enum::name).toList();
    }

    public NodeHealthResponse getHealth() {
        return new NodeHealthResponse(
                NodeStatus.UP,
                new SystemInfo(
                        systemHealthCollector.getCpuInfo(),
                        systemHealthCollector.getMemoryInfo(),
                        gpuHealthCollector.getGpuInfo()
                ),
                new RuntimeInfo(
                        activeRequestCounter.get()
                ),
                capabilities,
                NodeHealthResponse.CAPABILITY_REVISION
        );
    }
}
