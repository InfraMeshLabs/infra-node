package com.inframesh.node.dto;

import com.inframesh.node.dto.router.RoutingHints;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.WorkerCandidate;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.DataRoutingPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** F-4 (0.1.15): {@code timeoutMillis} on WorkerRequest / RoutingRequest - wire and source / binary compatibility. */
class RequestTimeoutProtocolTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    @Test
    void absentField_readsAsNull_andOldCanonicalConstructorsStillExist() throws Exception {
        assertThat(JSON.readValue("{\"messages\":[]}", WorkerRequest.class).timeoutMillis()).isNull();
        assertThat(JSON.readValue("{\"messages\":[]}", RoutingRequest.class).timeoutMillis()).isNull();

        // The canonical signatures up to 0.1.14 (and of the first v0.1.15 tag) stay - consumers compiled against them still link.
        assertThatCode(() -> WorkerRequest.class.getConstructor(String.class, List.class, ChatOptions.class, List.class, ToolChoice.class,
                Boolean.class, UUID.class, UUID.class, ResponseFormat.class)).doesNotThrowAnyException();
        assertThatCode(() -> RoutingRequest.class.getConstructor(String.class, List.class, ChatOptions.class, RoutingHints.class, List.class,
                ToolChoice.class, List.class, UUID.class, UUID.class, DataRoutingPolicy.class, ResponseFormat.class)).doesNotThrowAnyException();
        assertThat(new WorkerRequest(null, List.of(), null, null, null, null, null, null, null).timeoutMillis()).isNull();
        assertThat(new RoutingRequest(null, List.of(), null, null, null, null, List.<WorkerCandidate>of(), null, null, null, null).timeoutMillis()).isNull();
    }

    @Test
    void roundTrip() throws Exception {
        WorkerRequest withBudget = new WorkerRequest(null, List.of(), null, null, null, null, null, null, null, 1234L);
        String json = JSON.writeValueAsString(withBudget);
        assertThat(json).contains("\"timeoutMillis\":1234");
        assertThat(JSON.readValue(json, WorkerRequest.class).timeoutMillis()).isEqualTo(1234L);

        RoutingRequest routing = new RoutingRequest(null, List.of(), null, null, null, null, null, null, null, null, null, 99L);
        assertThat(JSON.readValue(JSON.writeValueAsString(routing), RoutingRequest.class).timeoutMillis()).isEqualTo(99L);
    }
}
