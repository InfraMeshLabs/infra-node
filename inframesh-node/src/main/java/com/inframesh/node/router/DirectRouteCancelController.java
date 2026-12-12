package com.inframesh.node.router;

import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.dto.router.DirectRouteCancelResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/v1/route/cancel} with {@link NodeEndpoints#ROUTE_CALL_ID_HEADER}: the cancel signal for one DIRECT route call.
 * Behind the node API key like every {@code /api} path. A missing or malformed call id is {@code 400}; otherwise {@code 200} and
 * {@link DirectRouteCancelResponse}. Idempotent.
 */
@RestController
public class DirectRouteCancelController {

    private static final Logger log = LoggerFactory.getLogger(DirectRouteCancelController.class);

    private final DirectRouteRegistry registry;

    public DirectRouteCancelController(DirectRouteRegistry registry) {
        this.registry = registry;
    }

    @PostMapping(NodeEndpoints.ROUTE_CANCEL)
    public ResponseEntity<DirectRouteCancelResponse> cancel(@RequestHeader(value = NodeEndpoints.ROUTE_CALL_ID_HEADER, required = false) String header) {
        String callId = NodeEndpoints.parseRouteCallId(header);
        if (callId == null) {
            return ResponseEntity.badRequest().build();
        }
        DirectRouteCancelResponse.Status status = registry.cancel(callId);
        log.info("DIRECT route cancel, callId={}, status={}", callId, status);
        return ResponseEntity.ok(new DirectRouteCancelResponse(status));
    }
}
