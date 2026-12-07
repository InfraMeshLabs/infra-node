package com.inframesh.node.dto;

import com.inframesh.node.dto.router.RoutingHints;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.DataRoutingPolicy;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.enums.NodeStatus;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_JSON_OBJECT;
import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_JSON_SCHEMA;
import static com.inframesh.node.enums.NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY;
import static com.inframesh.node.enums.NodeCapability.STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** WorkerRequest.responseFormat and NodeHealthResponse.capabilities on the wire, and the format / capability rules. */
class StructuredOutputProtocolTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    private final JsonNode schema = mapper.readTree("""
            {"type": "object", "properties": {"city": {"type": "string", "description": "도시"}, "tags": {"type": "array", "items": {"type": "string"}}},
             "required": ["city", "tags"], "additionalProperties": false, "$defs": {"x": {"enum": [1, 2.5, null, true]}}}
            """);

    @Test
    void jsonSchemaRoundTripsWithoutLoss() {
        WorkerRequest request = new WorkerRequest("s-1", List.of(ChatMessage.user("hi")), null, List.of(), null, null, null, null,
                new ResponseFormat(ResponseFormat.Type.JSON_SCHEMA, new ResponseFormat.JsonSchema("city_answer", "a city", schema, true)));

        String json = mapper.writeValueAsString(request);
        WorkerRequest read = mapper.readValue(json, WorkerRequest.class);

        assertThat(mapper.readTree(json).path("responseFormat").path("type").asString()).isEqualTo("JSON_SCHEMA");
        assertThat(read.responseFormat().type()).isEqualTo(ResponseFormat.Type.JSON_SCHEMA);
        assertThat(read.responseFormat().jsonSchema().name()).isEqualTo("city_answer");
        assertThat(read.responseFormat().jsonSchema().description()).isEqualTo("a city");
        assertThat(read.responseFormat().jsonSchema().strict()).isTrue();
        assertThat(read.responseFormat().jsonSchema().schema()).isEqualTo(schema);
        assertThat(read.sessionId()).isEqualTo("s-1");
    }

    @Test
    void textAndJsonObjectRoundTrip() {
        for (ResponseFormat format : List.of(new ResponseFormat(ResponseFormat.Type.TEXT, null), ResponseFormat.jsonObject())) {
            WorkerRequest request = new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, List.of(), null, null, null, null, format);

            assertThat(mapper.readValue(mapper.writeValueAsString(request), WorkerRequest.class).responseFormat()).isEqualTo(format);
        }
    }

    // An older Console (or a request without a format) sends no responseFormat; the existing constructors keep it null.
    @Test
    void missingOrNullResponseFormatIsNull() {
        WorkerRequest absent = mapper.readValue("""
                {"sessionId": "s-1", "messages": [{"role": "USER", "content": "hi"}], "tools": [], "privateData": true}
                """, WorkerRequest.class);
        WorkerRequest explicitNull = mapper.readValue("""
                {"messages": [{"role": "USER", "content": "hi"}], "responseFormat": null}
                """, WorkerRequest.class);

        assertThat(absent.responseFormat()).isNull();
        assertThat(absent.isPrivateData()).isTrue();
        assertThat(explicitNull.responseFormat()).isNull();
        assertThat(new WorkerRequest(List.of(ChatMessage.user("hi")), null).responseFormat()).isNull();
        assertThat(new WorkerRequest("s", List.of(ChatMessage.user("hi")), null, List.of(), null, false, null, null).responseFormat()).isNull();
    }

    @Test
    void validateAcceptsTheContract() {
        new ResponseFormat(ResponseFormat.Type.TEXT, null).validate();
        ResponseFormat.jsonObject().validate();
        ResponseFormat.jsonSchema("a-Z_0-9", schema, false).validate();
        new ResponseFormat(ResponseFormat.Type.JSON_SCHEMA, new ResponseFormat.JsonSchema("x".repeat(64), null, schema, null)).validate();
    }

    @Test
    void validateRejectsBrokenFormats() {
        JsonNode array = mapper.readTree("[]");
        List<ResponseFormat> broken = List.of(
                new ResponseFormat(null, null),
                new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, new ResponseFormat.JsonSchema("n", null, schema, null)),
                new ResponseFormat(ResponseFormat.Type.JSON_SCHEMA, null),
                ResponseFormat.jsonSchema(null, schema, false),
                ResponseFormat.jsonSchema("", schema, false),
                ResponseFormat.jsonSchema("x".repeat(65), schema, false),
                ResponseFormat.jsonSchema("has space", schema, false),
                ResponseFormat.jsonSchema("한글", schema, false),
                ResponseFormat.jsonSchema("n", null, false),
                ResponseFormat.jsonSchema("n", array, false));

        for (ResponseFormat format : broken) {
            assertThatIllegalArgumentException().as(String.valueOf(format)).isThrownBy(format::validate);
        }
    }

    @Test
    void unknownTypeIsAPayloadError() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mapper.readValue("""
                {"messages": [], "responseFormat": {"type": "XML"}}
                """, WorkerRequest.class)).isInstanceOf(tools.jackson.databind.DatabindException.class);
    }

    @Test
    void supportFollowsDeclaredCapabilities() {
        ResponseFormat text = new ResponseFormat(ResponseFormat.Type.TEXT, null);
        ResponseFormat object = ResponseFormat.jsonObject();
        ResponseFormat loose = ResponseFormat.jsonSchema("n", schema, false);
        ResponseFormat strict = ResponseFormat.jsonSchema("n", schema, true);

        assertThat(List.of(text, object, loose, strict)).extracting(format -> format.isSupportedBy(Set.of())).containsExactly(true, false, false, false);
        assertThat(List.of(text, object, loose, strict)).extracting(format -> format.isSupportedBy(null)).containsExactly(true, false, false, false);
        assertThat(List.of(object, loose, strict)).extracting(format -> format.isSupportedBy(Set.of(STRUCTURED_OUTPUT_JSON_OBJECT)))
                .containsExactly(true, false, false);
        assertThat(List.of(object, loose, strict)).extracting(format -> format.isSupportedBy(Set.of(STRUCTURED_OUTPUT_JSON_SCHEMA)))
                .containsExactly(false, true, false);
        assertThat(List.of(object, loose, strict)).extracting(format -> format.isSupportedBy(Set.of(STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT)))
                .containsExactly(false, true, true);
    }

    @Test
    void healthCarriesCapabilityNamesAndReadersDropUnknownOnes() {
        NodeHealthResponse health = new NodeHealthResponse(NodeStatus.UP, null, new NodeHealthResponse.RuntimeInfo(0),
                List.of("STRUCTURED_OUTPUT_JSON_SCHEMA"));
        NodeHealthResponse read = mapper.readValue(mapper.writeValueAsString(health), NodeHealthResponse.class);

        assertThat(read.capabilities()).containsExactly("STRUCTURED_OUTPUT_JSON_SCHEMA");
        assertThat(NodeCapability.parse(List.of("STRUCTURED_OUTPUT_JSON_SCHEMA", "SOMETHING_NEWER", "")))
                .containsExactly(STRUCTURED_OUTPUT_JSON_SCHEMA);
        assertThat(NodeCapability.parse(null)).isEmpty();
        // The old three-argument constructor reports none.
        assertThat(new NodeHealthResponse(NodeStatus.UP, null, null).capabilities()).isEmpty();
    }

    // A node predating the field sends no capabilities: nothing is supported.
    @Test
    void healthWithoutCapabilitiesMeansNoneSupported() {
        NodeHealthResponse old = mapper.readValue("""
                {"status": "UP", "runtime": {"activeRequests": 0}}
                """, NodeHealthResponse.class);

        assertThat(old.capabilities()).isNull();
        assertThat(NodeCapability.parse(old.capabilities())).isEqualTo(EnumSet.noneOf(NodeCapability.class));
    }

    // ---------------------------------------------------------------- RoutingRequest.responseFormat

    @Test
    void routingRequestCarriesTheSameResponseFormat() {
        ResponseFormat strict = new ResponseFormat(ResponseFormat.Type.JSON_SCHEMA, new ResponseFormat.JsonSchema("city_answer", "d", schema, true));
        for (ResponseFormat format : List.of(ResponseFormat.jsonObject(), ResponseFormat.jsonSchema("n", schema, false), strict)) {
            RoutingRequest request = new RoutingRequest("s-1", List.of(ChatMessage.user("hi")), null, new RoutingHints(null, null, null, null, null, true),
                    List.of(), null, List.of(), null, null, DataRoutingPolicy.INTERNAL_ONLY, format);

            RoutingRequest read = mapper.readValue(mapper.writeValueAsString(request), RoutingRequest.class);

            assertThat(read.responseFormat()).isEqualTo(format);
            assertThat(read.dataRoutingPolicy()).isEqualTo(DataRoutingPolicy.INTERNAL_ONLY);
            assertThat(read.routing().isPrivateData()).isTrue();
        }
    }

    @Test
    void routingRequestWithoutFormatIsUnchanged() {
        RoutingRequest absent = mapper.readValue("""
                {"sessionId": "s-1", "messages": [{"role": "USER", "content": "hi"}], "workers": [{"workerId": 7, "name": "w"}],
                 "dataRoutingPolicy": "EXTERNAL_ALLOWED"}
                """, RoutingRequest.class);
        RoutingRequest explicitNull = mapper.readValue("""
                {"messages": [], "responseFormat": null}
                """, RoutingRequest.class);

        assertThat(absent.responseFormat()).isNull();
        assertThat(absent.dataRoutingPolicy()).isEqualTo(DataRoutingPolicy.EXTERNAL_ALLOWED);
        assertThat(explicitNull.responseFormat()).isNull();
        assertThat(explicitNull.dataRoutingPolicy()).isEqualTo(DataRoutingPolicy.AUTO);
        // Every existing public constructor still compiles and leaves the format out.
        List<RoutingRequest> existing = List.of(
                new RoutingRequest("s", List.of(), null, null, List.of(), null, List.of(), null, null, DataRoutingPolicy.AUTO),
                new RoutingRequest("s", List.of(), null, null, List.of(), null, List.of(), null, null),
                new RoutingRequest("s", List.of(), null, null, List.of(), null, List.of()),
                new RoutingRequest(List.of(), null, null),
                new RoutingRequest(List.of(), null, null, List.of()),
                new RoutingRequest(List.of(), null, null, List.of(), null));
        assertThat(existing).allSatisfy(request -> assertThat(request.responseFormat()).isNull());
    }

    @Test
    void routerCapabilityIsSeparateFromStructuredOutputExecution() {
        // A Router judging schemas does not make a node a structured-output Worker.
        assertThat(ResponseFormat.jsonObject().isSupportedBy(Set.of(ROUTING_RESPONSE_SCHEMA_SENSITIVITY))).isFalse();
        assertThat(ResponseFormat.jsonSchema("n", schema, false).isSupportedBy(Set.of(ROUTING_RESPONSE_SCHEMA_SENSITIVITY))).isFalse();
        assertThat(NodeCapability.parse(List.of("ROUTING_RESPONSE_SCHEMA_SENSITIVITY", "STRUCTURED_OUTPUT_JSON_OBJECT")))
                .containsExactlyInAnyOrder(ROUTING_RESPONSE_SCHEMA_SENSITIVITY, STRUCTURED_OUTPUT_JSON_OBJECT);
    }

    // ---------------------------------------------------------------- schema references

    @Test
    void sameDocumentReferencesAreAllowed() {
        for (String json : List.of(
                // Pydantic / LangChain style: local $defs references.
                """
                {"$defs": {"City": {"type": "object", "properties": {"name": {"type": "string"}}}},
                 "type": "object", "properties": {"city": {"$ref": "#/$defs/City"}, "list": {"type": "array", "items": {"$ref": "#/$defs/City"}}}}
                """,
                """
                {"$schema": "https://json-schema.org/draft/2020-12/schema", "$anchor": "root", "type": "object",
                 "properties": {"self": {"$ref": "#root"}, "dyn": {"$dynamicRef": "#meta"}, "rec": {"$recursiveRef": "#"}}}
                """,
                """
                {"$schema": "http://json-schema.org/draft-07/schema#", "definitions": {"a": {"type": "string"}}, "properties": {"a": {"$ref": "#/definitions/a"}}}
                """,
                // A property called "$ref" / "$id" is a name, and enum / const / default / examples are data.
                """
                {"type": "object", "properties": {"$ref": {"type": "string"}, "$id": {"type": "string"}},
                 "required": ["$ref", "$id"], "enum": [{"$ref": "https://example.com/x"}], "const": {"$id": "urn:x"},
                 "default": {"$ref": "http://x"}, "examples": [{"$schema": "http://x"}]}
                """)) {
            ResponseFormat.jsonSchema("n", mapper.readTree(json), true).validate();
        }
    }

    @Test
    void referencesThatCouldLeaveTheSchemaAreRefused() {
        for (String json : List.of(
                "{\"$ref\": \"https://example.com/schema.json\"}",
                "{\"properties\": {\"a\": {\"$ref\": \"other.json#/x\"}}}",
                "{\"items\": [{\"$ref\": \"file:///etc/passwd\"}]}",
                "{\"$defs\": {\"x\": {\"$dynamicRef\": \"https://example.com/meta#m\"}}}",
                "{\"allOf\": [{\"$recursiveRef\": \"urn:x\"}]}",
                "{\"$ref\": 1}",
                "{\"$id\": \"https://example.com/root\", \"properties\": {\"a\": {\"$ref\": \"#/x\"}}}",
                "{\"properties\": {\"a\": {\"$id\": \"#a\"}}}",
                "{\"$schema\": \"https://example.com/my-dialect\"}",
                "{\"anyOf\": [{\"$schema\": 7}]}")) {
            ResponseFormat format = ResponseFormat.jsonSchema("n", mapper.readTree(json), false);
            assertThatIllegalArgumentException().as(json).isThrownBy(format::validate);
        }
    }
}
