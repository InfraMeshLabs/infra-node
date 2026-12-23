package com.inframesh.node.worker;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.dto.worker.DirectCallStatusResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/v1/calls/{callId}} with {@link NodeEndpoints#WORKER_CALL_TOKEN_HEADER}: whether that one DIRECT call still runs here.
 * Behind the node API key like every {@code /api} path. {@code 400} without a well-formed id and token, otherwise {@code 200}. There is
 * no way to list calls.
 */
@RestController
public class DirectCallStatusController {

    private final DirectCallRegistry registry;

    public DirectCallStatusController(DirectCallRegistry registry) {
        this.registry = registry;
    }

    @GetMapping(NodeEndpoints.CALL_STATUS)
    public ResponseEntity<DirectCallStatusResponse> status(@PathVariable("callId") String id,
                                                           @RequestHeader(value = NodeEndpoints.WORKER_CALL_TOKEN_HEADER, required = false) String token) {
        String callId = NodeEndpoints.parseCallId(id);
        if (callId == null || !DirectCallRegistry.isToken(token)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(new DirectCallStatusResponse(registry.status(callId, token)));
    }
}
