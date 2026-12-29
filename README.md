# InfraMesh Node

Core SDK and common protocol contracts for building **Router** and **Worker** nodes in the **InfraMesh distributed AI inference network**.

`infra-node` provides two things:

- **Common Contract** — the shared DTOs and protocol enums used by InfraMesh Console, Router, and Worker implementations.
- **Common Node Infrastructure** — health monitoring, API key authentication, and the **Outbound Connection SDK** that every Router and Worker node reuses instead of implementing its own Console connection.

## Overview

InfraMesh coordinates distributed GPU and CPU resources for AI inference.

```text
                         Client
                            │
                            ▼
                         Console
                            │
                    Routing Strategy
                            │
                ┌───────────┴───────────┐
                │                       │
                ▼                       │
              Router                    │
                │                       │
                └───────────┬───────────┘
                            │
                            ▼
                          Worker
                            │
                            ▼
                        AI Runtime
```

- **Console** — Manages nodes, routing strategies, and inference orchestration.
- **Router** — Optionally selects a Worker from candidates supplied by Console.
- **Worker** — Executes AI inference using a configured runtime.
- **infra-node** — Provides the common protocol contracts and the node infrastructure (health, authentication, outbound connection) shared between components.

A Router is optional when Console uses a built-in routing strategy.

## Features

- Common Router and Worker protocol contracts
- Shared inference and chat DTOs
- Tool calling contracts
- Node registration and outbound connection protocol contracts
- Outbound Node Connection SDK (persistent WebSocket connection to Console for Router and Worker nodes)
- Node health monitoring
- CPU and memory monitoring
- NVIDIA GPU monitoring
- Node API key authentication
- Servlet and reactive integration
- Spring Boot auto-configuration

## Protocol

`infra-node` acts as the common communication contract between InfraMesh components.

The language-neutral wire format (DIRECT HTTP, OUTBOUND WebSocket, message fields, capabilities and compatibility rules) is described in [docs/wire-protocol.md](docs/wire-protocol.md) - the reference for implementing a Node without this SDK. Its content is frozen as the SDK `1.0` wire contract (2026-12-14); no `1.0` artifact has been released yet.

```text
Common Protocol
├── Routing Protocol
├── Worker Protocol
├── Node Health Protocol
├── Node Registration Protocol
└── Node Connection Protocol
```

```text
Console
   │
   │ RoutingRequest
   ▼
Router
   │
   │ RoutingResponse
   ▼
Console
   │
   │ WorkerRequest
   ▼
Worker
   │
   ▼
AI Runtime
```

### Router

A Router receives eligible Worker candidates from Console and returns the selected Worker.

Common contracts include:

```text
RoutingRequest
RoutingHints
WorkerCandidate
RoutingResponse
```

The Router does not execute inference or call the selected Worker directly.

### Worker

A Worker receives an inference request and executes it against the configured AI runtime.

Common contracts include:

```text
WorkerRequest
Worker Response
Tool Contracts
```

Workers may integrate runtimes such as:

- Ollama
- vLLM
- OpenAI-compatible runtimes
- Custom AI runtimes

Workers may support both blocking and streaming inference.

```http
POST /api/v1/invoke
POST /api/v1/stream
```

## Session ID

`sessionId` identifies a logical inference session.

It can be propagated through:

```text
Client
   │
   ▼
Console
   │
   ▼
RoutingRequest / WorkerRequest
   │
   ▼
Router / Worker
```

Session creation and Worker affinity are managed by Console.

`infra-node` only defines and transports the session identifier.

## Data Routing Policy

`RoutingRequest.dataRoutingPolicy` (`DataRoutingPolicy`, available since `0.1.6`) is the Team's rule
for which Workers an `AI_ROUTER` Router may pick. Console fills it from Team settings, never from
client input.

| Value | Router behavior |
|---|---|
| `AUTO` | Judge whether the request holds sensitive data; a sensitive or unjudged request must go to a LOCAL-only Worker |
| `INTERNAL_ONLY` | No sensitivity judgement; LOCAL-only Workers only (Console already sends only those as candidates) |
| `EXTERNAL_ALLOWED` | No sensitivity judgement; any candidate (not a preference for EXTERNAL Workers) |

- `routing.privateData=true` always wins: LOCAL-only Workers under every policy.
- Missing/null (an older Console) is read as `AUTO` by the record's compact constructor. The
  previous constructor signatures remain available.

## Identity Context

Console authenticates every inference request with a Team Member API Key and forwards the
resulting identity to the Router and the Worker. Console does not store or search long-term
memory; these identifiers let a Router or Worker do so in its own store.

| Field | Where | Meaning |
|---|---|---|
| `teamUuid` | `RoutingRequest`, `WorkerRequest` | Team the API key belongs to |
| `memberUuid` | `RoutingRequest`, `WorkerRequest` | Team Member that owns the API key (per Team — the same account has a different value in each Team) |
| `nodeId` | `WorkerCandidate` | The Worker's immutable node UUID — the same value as `NodeRegistrationResponse.nodeId` / `NodeEnvelope.nodeId` |
| `sessionId` | `RoutingRequest`, `WorkerRequest` | Current conversation; chosen by the client |

- Values come only from Console's authentication result, never from client input. All are
  nullable (an older Console sends none of them).
- **They are identifiers, not credentials.** A memory service must authenticate the Router /
  Worker itself; knowing a UUID must not grant access.
- Scope long-term state by `teamUuid` / `memberUuid`. **Never by `sessionId` alone** — it is
  client-chosen and changes every session.
- `WorkerCandidate.workerId` (Long) is a Console-local database id and is what
  `RoutingResponse` returns. Persist `nodeId` instead in an external store and match it
  against later candidates. Re-registering a Worker issues a new `nodeId`; memory that must
  survive a Worker replacement belongs to your own agent / task ids.
- With Session Affinity on, an affinity hit sends the request straight to the bound Worker
  without calling the Router. A Team that wants memory-aware routing on every request
  disables Session Affinity for that Team.
- Compatibility: nodes that do not know these fields ignore them (Jackson's default
  `FAIL_ON_UNKNOWN_PROPERTIES=false`). The previous record constructor signatures remain
  available.

## Node Registration & Connection Protocol

Console reaches a node in one of two connection modes. Both coexist; `DIRECT` remains the default.

```text
DIRECT     Console ──HTTP──▶ Router / Worker
OUTBOUND   Router / Worker ──Persistent WebSocket──▶ Console
```

`OUTBOUND` lets a node open a persistent connection to Console, so it does not need to expose a
public IP or port. Console-side handling (registration, credential issuance, connection
management, request dispatch) lives in `infra-console`; the node-side connection runtime is the
[Outbound Node Connection](#outbound-node-connection) SDK below.

Contracts:

```text
NodeType                  ROUTER / WORKER
NodeConnectionMode        DIRECT / OUTBOUND
NodeConnectionState       CONNECTED / DISCONNECTED / RECONNECTING
NodeRegistrationRequest   registrationToken, name, nodeType
NodeRegistrationResponse  nodeId, credential
NodeMessageType           CONNECT, CONNECT_ACK, HEARTBEAT, HEARTBEAT_ACK, HEALTH, HEALTH_ACK,
                          REQUEST, RESPONSE, STREAM_REQUEST, STREAM_CHUNK, STREAM_COMPLETE,
                          STREAM_ERROR, CANCEL, ERROR
NodeEnvelope<T>           messageId, type, nodeId, timestamp, requestId, payload
NodeHeartbeat             (empty; heartbeat time is NodeEnvelope.timestamp)
NodeStreamChunk<T>        sequence, data
NodeStreamComplete        chunkCount
NodeError                 code, message
```

Flow:

```text
registrationToken ──▶ Registration ──▶ nodeId + credential
nodeId + credential ──▶ Connection handshake ──▶ NodeEnvelope<NodeHeartbeat> / other messages
```

- The registration token is one-time; reconnects use `nodeId` + `credential`.
- The credential is used only during the connection handshake and is never placed in a `NodeEnvelope`.
- `messageId` identifies the message itself, for debugging and tracing. It is distinct from
  `requestId`, which correlates a request with its response on the connection, which is in
  turn distinct from `sessionId`, which identifies a user inference session.
- `NodeEnvelope.nodeId` is the external identity of the sending node
  (`NodeRegistrationResponse.nodeId`). Once a connection is authenticated to a nodeId, the
  receiving side must verify every `NodeEnvelope.nodeId` on that connection matches — it must
  never trust the value as sent.
- `NodeConnectionState` describes the connection only and is independent of node health
  (`CONNECTED != HEALTHY`).
- A node sends `NodeEnvelope<NodeHeartbeat>` periodically over its connection to signal it is
  still alive.
- A `REQUEST` is answered by exactly one `RESPONSE` (success) or `ERROR` (payload `NodeError`,
  `{"code": ..., "message": ...}`) carrying the same `requestId`. A handler failure has code
  `REQUEST_FAILED` unless the handler sets its own (see [Error codes](#error-codes)).

### Streaming

Streaming inference has its own lifecycle; non-streaming `REQUEST`/`RESPONSE` is unchanged.

```text
Non-streaming   REQUEST ──▶ RESPONSE | ERROR
Streaming       STREAM_REQUEST ──▶ STREAM_CHUNK* ──▶ STREAM_COMPLETE | STREAM_ERROR
Cancellation    CANCEL (Console ──▶ node)
```

Every message of one request lifecycle carries that request's `NodeEnvelope.requestId`; each
message still has its own `messageId`:

```text
STREAM_REQUEST   messageId=M1  requestId=R1  payload=WorkerRequest
STREAM_CHUNK     messageId=M2  requestId=R1  payload={"sequence":0,"data":ChatStreamResponse}
STREAM_CHUNK     messageId=M3  requestId=R1  payload={"sequence":1,"data":ChatStreamResponse}
STREAM_COMPLETE  messageId=M4  requestId=R1  payload={"chunkCount":2}
```

| Type | Direction | Payload | Meaning |
| --- | --- | --- | --- |
| `STREAM_REQUEST` | Console → Worker | `WorkerRequest` (same as `REQUEST` and DIRECT) | Start a streaming inference. |
| `STREAM_CHUNK` | Worker → Console | `NodeStreamChunk<ChatStreamResponse>` | One part of the result. `data` is the same `ChatStreamResponse` DIRECT streams. `sequence` starts at `0` and increases by exactly `1` per chunk within a request. |
| `STREAM_COMPLETE` | Worker → Console | `NodeStreamComplete` | Normal end. `chunkCount` = number of chunks sent. Finish reason / usage stay in the last chunk's `data`, as in DIRECT. |
| `STREAM_ERROR` | Worker → Console | `NodeError` | The stream failed and ends here (possibly after some chunks). |
| `CANCEL` | Console → Worker | none | Stop the in-flight request whose `requestId` the envelope carries. Not streaming-specific. |

- Exactly one of `STREAM_COMPLETE` / `STREAM_ERROR` ends a stream. After sending `CANCEL`,
  Console treats the request as finished and ignores any later message with its `requestId`; the
  Worker need not acknowledge. A `CANCEL` for an unknown or finished request is a no-op.
- (since `0.1.7`) A `CANCEL` for a non-streaming `REQUEST` that has not started yet keeps its handler from running;
  for a running one it interrupts the handler's thread. The request ends - and sends its single
  `ERROR` with `NodeError.code = "CANCELLED"` (`NodeError.CANCELLED`) - only once the handler call has actually returned
  (or never started), never a `RESPONSE`, even if the handler returns a result. A handler that
  ignores the interrupt keeps running, stays counted in `activeRequests`, and the `ERROR` waits
  until it returns; the SDK never stops a thread forcibly. Whether the work behind the handler
  (an LLM runtime call) actually stops depends on the handler reacting to the interrupt - Reactor's
  `.block()` does (it cancels its subscription); the SDK guarantees only that the handler call ended.
  Losing the connection cancels the `REQUEST`s that arrived on it the same way; their final
  messages are dropped rather than sent over a new connection. A cancelled handler that ends by
  throwing an `Error` still ends with `ERROR(CANCELLED)` (the `Error` keeps propagating); an
  uncancelled one sends nothing for an `Error`, as before.
- `ERROR` keeps its meaning: protocol/connection errors and failures of non-streaming `REQUEST`s.
  `STREAM_ERROR` is always scoped to a stream.
- `NodeError.message` is a short client-safe description - never a stack trace, credential or
  internal detail.
- There is no per-chunk acknowledgement. Flow control is what the transport provides: the SDK's
  `send` blocks until the frame is handed to the socket (sends are serialized), so a Worker
  sending chunks from its handler thread is slowed down by a slow connection.

## Outbound Node Connection

`infra-node` provides reusable outbound connection infrastructure for Router and Worker nodes.

It provides:

- WebSocket connection lifecycle
- Node credential authentication
- Heartbeat
- Automatic reconnect
- Exponential backoff and jitter
- Graceful shutdown
- NodeEnvelope transport
- Generic message dispatch

A node implementation only supplies its business logic — inference for a Worker, a routing
decision for a Router. It never implements a WebSocket client, heartbeat, reconnect, or
authentication itself.

```text
                         infra-node
                             │
                  Outbound Connection SDK
                             │
          ┌──────────────────┴──────────────────┐
          │                                     │
     infra-worker                          infra-router
          │                                     │
   Inference Logic                        Routing Logic
          │                                     │
          └──────────────────┬──────────────────┘
                             │
                    Persistent WebSocket
                             │
                             ▼
                        infra-console
```

### Enabling

The SDK is auto-configured (`OutboundNodeConnectionAutoConfiguration`) **only** when
`inframesh.node.connection-mode=OUTBOUND`. With the property absent or set to `DIRECT`, no
connection bean is created and no WebSocket client starts — existing DIRECT nodes need no new
configuration.

Worker and Router use the same `inframesh.node.*` properties:

```yaml
inframesh:
  node:
    connection-mode: OUTBOUND
    console-url: ${INFRAMESH_CONSOLE_URL}      # http(s):// or ws(s)://
    node-id: ${INFRAMESH_NODE_ID}              # NodeRegistrationResponse.nodeId
    credential: ${INFRAMESH_NODE_CREDENTIAL}   # NodeRegistrationResponse.credential

    outbound:
      heartbeat-interval: 10s                  # default 10s - connection liveness (HEARTBEAT)
      health-interval: 30s                     # default 30s - runtime health (HEALTH)
      response-timeout: 30s                    # default 30s (since 0.1.13) - no frame from Console this long -> reconnect; also bounds one send (0.1.15); 0 disables
      # ssl-bundle: console                    # optional (since 0.1.15) - Spring Boot SSL bundle for this connection's TLS; unset = JVM default

      reconnect:
        initial-delay: 1s                      # default 1s - minimum delay; the first reconnect waits 1-2s
        max-delay: 30s                         # default 30s
        credential-failure-delay: 5m           # default 5m (since 0.1.15) - retry delay after a rejected credential (4002 / 4003 / 401); never below max-delay
```

### TLS for the outbound connection (since `0.1.15`)

A plaintext `console-url` (`http://` / `ws://`) still works, but if its host is not loopback (`localhost`, `127.x.x.x`, `::1`)
the node logs one WARN when the connection starts (not on every reconnect) - the credential and the prompts would cross the
network unencrypted. The message names only the scheme, host and port. Host names are not resolved.

By default the connection uses the JVM's TLS settings (its default trust store), as before. To trust a private CA for
Console - or the reverse proxy in front of it - or to present a client certificate to a proxy that requires mutual TLS, name a
[Spring Boot SSL bundle](https://docs.spring.io/spring-boot/reference/features/ssl.html) in `inframesh.node.outbound.ssl-bundle`.
It applies to this WebSocket connection only; other HTTPS clients of the application keep their own settings.

```yaml
spring:
  ssl:
    bundle:
      jks:
        console:
          truststore:                                          # CA that signed Console's (or the proxy's) certificate
            location: file:/etc/inframesh/console-ca.p12
            password: ${CONSOLE_CA_STORE_PASSWORD}
            type: PKCS12
          keystore:                                            # only for mutual TLS: the node's client certificate and key
            location: file:/etc/inframesh/node-client.p12
            password: ${NODE_CLIENT_STORE_PASSWORD}
            type: PKCS12
inframesh:
  node:
    console-url: https://console.example.com
    outbound:
      ssl-bundle: console
```

- PKCS12 / JKS bundles were verified against a TLS server requiring client certificates; PEM bundles (`spring.ssl.bundle.pem.*`) go
  through the same Spring Boot API but were not tested separately. No other library is needed.
- Hostname verification and certificate validation stay on; the SDK has no option to turn them off. The certificate must name the
  host of `console-url` (DNS or IP subject alternative name).
- Startup fails - instead of silently using the JVM default - for an unknown bundle name, a bundle that sets `options`
  (`ciphers` / `enabled-protocols` are not applied to this connection), or a `console-url` that is not `https` / `wss`.
- The bundle is read once at startup. A renewed certificate takes effect when the node restarts; `reload-on-update` does not
  apply to this connection.
- DIRECT nodes are not affected: the TLS of their own HTTP server stays `server.ssl.*` (the application's).
- Without Spring Boot, pass an `SSLContext` to the `WebSocketOutboundNodeConnection` constructor that takes one (`null` = JVM
  default).
- The node still authenticates with its node id and credential; a client certificate is checked by the proxy, not by Console.

### Serving requests

Register a `NodeRequestHandler` bean. The SDK deserializes the `REQUEST` payload into the type you
declare, runs the handler off the WebSocket listener thread, and answers with a `RESPONSE`
(or an `ERROR` if the handler throws or the payload is malformed) carrying the same `requestId`.
The SDK never interprets what the payload means.

```java
// Worker: inference
@Bean
NodeRequestHandler<WorkerRequest, ChatResponse> outboundRequestHandler(WorkerService workerService) {
    return NodeRequestHandler.of(WorkerRequest.class, workerService::invoke);
}

// Router: routing decision
@Bean
NodeRequestHandler<RoutingRequest, RoutingResponse> outboundRequestHandler(RouterService routerService) {
    return NodeRequestHandler.of(RoutingRequest.class, routerService::route);
}
```

The handler may block (for example `.block()` on a reactive service) without delaying heartbeats
or other in-flight requests. A node that defines no `NodeRequestHandler` still connects and
heartbeats; it rejects `REQUEST`s with an `ERROR` so Console does not wait for a timeout.

### Error codes

By default a handler that throws is answered with `NodeError("REQUEST_FAILED", <exception
message>)`. To send a machine-readable code Console can act on instead - a Router refusing a
request for a policy reason, say - throw an exception implementing `NodeErrorCarrier`; the SDK
sends its `nodeError()` as the `ERROR` (or `STREAM_ERROR`) payload. `NodeRequestException` is a
ready-made one:

```java
throw new NodeRequestException("PRIVATE_DATA_NO_LOCAL_WORKER",
        "privateData routing hint is set but no worker candidate is LOCAL-only.");
```

`NodeErrorCarrier` is an interface so an exception that already extends something else can
carry a code too - for example a Spring `ResponseStatusException` a node also uses for its DIRECT
HTTP error response:

```java
public class PrivateDataRejectedException extends ResponseStatusException implements NodeErrorCarrier {

    public PrivateDataRejectedException(String reason) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, reason);
    }

    @Override
    public NodeError nodeError() {
        return new NodeError("PRIVATE_DATA_NO_LOCAL_WORKER", getReason());
    }
}
```

A `null` `nodeError()` or a blank code falls back to `REQUEST_FAILED`. The message is sent to
Console as is, so it must be short and client-safe - never a stack trace, credential, request
content or other internal detail. Available since `0.1.5`.

### Structured output and capabilities (since `0.1.8`)

`WorkerRequest.responseFormat` asks for structured output: absent / `null` or `{"type": "TEXT"}` is ordinary
text (unchanged), `{"type": "JSON_OBJECT"}` is JSON mode, and `{"type": "JSON_SCHEMA", "jsonSchema": {"name": ...,
"description": ..., "schema": {...}, "strict": true}}` asks for output following the schema (`name` required,
`[A-Za-z0-9_-]{1,64}`; `schema` required JSON object, passed on as-is and never resolved; `strict` defaults to false).
`RoutingRequest.responseFormat` carries the same format to the Router, because the schema (property names,
descriptions, enum values) is request data a Router may have to judge.

`ResponseFormat.validate()` also refuses a schema that could reference anything outside itself: `$ref`,
`$dynamicRef` and `$recursiveRef` must be same-document (`#...`), `$id` is not allowed (it changes the base URI), and
`$schema` must be an official `json-schema.org` dialect URI. Property names and `enum` / `const` / `default` /
`examples` values are data and are not inspected. Nothing is ever resolved or fetched; nesting is bounded by the
JSON parser (Jackson's default maximum depth, 500).

A Worker serves a format only if it declares that its own runtime adapter really implements it. Nothing is declared
by default:

```yaml
infra:
  node:
    capabilities: STRUCTURED_OUTPUT_JSON_OBJECT, STRUCTURED_OUTPUT_JSON_SCHEMA   # or STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT
```

A Router declares `ROUTING_RESPONSE_SCHEMA_SENSITIVITY` the same way when its `AUTO` sensitivity judgment really
covers `RoutingRequest.responseFormat` as well as the messages. It is unrelated to executing structured output. Since
`0.1.9` the SDK also guards Router handlers: a `RoutingRequest` carrying a JSON schema is refused with
`UNSUPPORTED_RESPONSE_FORMAT` unless the Router declares it (OUTBOUND automatically, DIRECT through
`ResponseFormatGuard.check(routingRequest, capabilities)`). A Router on `0.1.7` or older drops the field.

- The declared capabilities are reported in health as `capabilities` (DIRECT `GET /api/v1/health` and OUTBOUND
  `HEALTH`), so Console can send a format only to Workers that declare it. A node on an older SDK reports nothing,
  and anything missing or unknown means "not supported" (`NodeCapability.parse`).
- `STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT` is needed for `strict: true` and also covers non-strict schemas. Do not
  declare it unless the runtime enforces the schema - never by dropping `strict` or by only asking for JSON in the prompt.
- OUTBOUND: the auto-configuration checks every `WorkerRequest` before your handler runs and answers an undeclared or
  malformed format with `ERROR` / `STREAM_ERROR` code `UNSUPPORTED_RESPONSE_FORMAT`. DIRECT: the SDK does not own your
  `/api/v1/invoke` / `/api/v1/stream` endpoints - call `ResponseFormatGuard.check(request, capabilities)` there.
- An unknown name in `infra.node.capabilities` (from `0.1.15` also `inframesh.node.capabilities`) fails startup. Declaring a capability is a promise about your adapter;
  the SDK does not run or verify the runtime.
- A Worker on `0.1.7` or older ignores `responseFormat` (the field is unknown to it) and would answer with plain text -
  this cannot be fixed from the Worker side, which is why Console must route by the reported capabilities.
- A Worker's format capabilities cover `invoke` and `stream`: a Worker that streams declares a format only when it also
  serves it streamed.

#### Formats together with tools (since `0.1.9`)

A request offers tools when it defines tools and `toolChoice` is not `NONE` (`WorkerRequest.offersTools()`; tool calls and
results from earlier turns in `messages` do not count). Some runtimes stop calling tools once a format is set, so a format
in such a request also needs `STRUCTURED_OUTPUT_WITH_TOOLS`: the declared formats keep working when tools are offered.
It adds no format by itself, and without it `ResponseFormatGuard` refuses the combination before your handler runs.
`ResponseFormatGuard.supports(request, capabilities)` is the same rule; Console uses it to pick Workers. Upgrading the SDK
declares nothing - a `0.1.8` Worker that took formats with tools now refuses them until it declares the capability.

#### DIRECT v2 endpoints (since `0.1.9`)

Over DIRECT, a `0.1.7` or older node silently ignores a format sent to `/api/v1/invoke`, `/api/v1/stream` or
`/api/v1/route`. Console therefore sends a request carrying a format (Worker) or a response schema (Router) to a DIRECT node
only on the v2 paths (`NodeEndpoints`), and only when the node declares `DIRECT_PROTOCOL_V2`:

| Node | v1 (unchanged) | v2 (format / schema requests) |
|---|---|---|
| Worker | `POST /api/v1/invoke`, `POST /api/v1/stream` | `POST /api/v2/invoke`, `POST /api/v2/stream` |
| Router | `POST /api/v1/route` | `POST /api/v2/route` |

- The SDK serves only `GET /api/v1/health`; map the v2 paths to the same handlers as v1 and call
  `ResponseFormatGuard.check` before any work. A request without a format is served on v2 exactly as on v1.
- Never answer 404 / 405 from a v2 path for any other reason: Console reads them as "v2 not served", answers
  `422 STRUCTURED_OUTPUT_NO_WORKER` (Router: a Router error) and never falls back to v1.
- An older node has no v2 path and answers 404 before running anything (checked against `0.1.7` Worker / Router).
  That keeps it from running the request; it does not keep the request bytes from reaching that host.
- `DIRECT_PROTOCOL_V2` says nothing about formats, and OUTBOUND does not use it (capabilities there belong to the
  connection).

### Tool calling capabilities (since `0.1.10`)

A Worker declares tool calling the same way as formats (`infra.node.capabilities`). Nothing is declared by default:

```yaml
infra:
  node:
    capabilities: TOOL_CALLING, TOOL_CHOICE_REQUIRED, TOOL_CHOICE_NAMED   # only what your runtime adapter really does
```

| Capability | Covers |
|---|---|
| `TOOL_CALLING` | New tool definitions under `toolChoice` `AUTO` / `NONE`, earlier assistant tool calls and tool results in `messages`, in `invoke` and `stream` |
| `TOOL_CHOICE_REQUIRED` | `toolChoice` `REQUIRED` (some tool must be called) - only together with `TOOL_CALLING` |
| `TOOL_CHOICE_NAMED` | `toolChoice` `TOOL` (the named function must be called) - only together with `TOOL_CALLING` |

- A request uses tools when it offers tools (`WorkerRequest.offersTools()`) or carries tool history (an assistant message with
  `toolCalls`, or a `TOOL` message) - `ToolCallingGuard.usesTools`. Absent / empty `tools`, and `NONE` without tool history,
  are ordinary inference and need nothing; a `REQUIRED` / `TOOL` choice without tools is ordinary inference too.
- `ToolCallingGuard` refuses undeclared tool use before your handler runs: `UNSUPPORTED_TOOL_CALLING` without `TOOL_CALLING`,
  `UNSUPPORTED_TOOL_CHOICE` for an undeclared forced choice. `ToolCallingGuard.supports(request, capabilities)` is the same
  rule; Console uses it to pick Workers.
- Formats together with tools stay `STRUCTURED_OUTPUT_WITH_TOOLS` (unchanged): `ResponseFormatGuard` is checked first, then
  `ToolCallingGuard`, so such a request needs both rules to pass. Neither capability implies the other.
- OUTBOUND: the auto-configuration wraps your `WorkerRequest` request / stream handlers with both guards (format first); a refusal
  is sent as `ERROR` / `STREAM_ERROR` with the codes above. Router handlers are not affected.

#### Capability revision

Health (DIRECT `GET /api/v1/health` and OUTBOUND `HEALTH`) now also reports `capabilityRevision`. This SDK reports `2`
(`NodeHealthResponse.CAPABILITY_REVISION`): its `capabilities` are a complete declaration of the tool capabilities, so a tool
capability that is not listed is **not supported**. `NodeHealthResponse.declaresToolCapabilities()` reads it.

| Health | Meaning for tool calling |
|---|---|
| No `capabilityRevision` (SDK `0.1.9` and older, or health built with the old constructors) | Unknown - the node could not say |
| `capabilityRevision: 2` + capability listed | Supported |
| `capabilityRevision: 2` + capability not listed | Not supported |
| Any other revision | Unknown - never read as `2` |

The revision is a contract number, independent of the SDK version string and of the DIRECT endpoint version. The existing
`NodeHealthResponse` constructors still work and report no revision.

#### Upgrading to `0.1.10` (intentional compatibility change)

- **A Worker that serves tools must declare `TOOL_CALLING` when it upgrades.** The SDK reports revision `2` automatically, so an
  upgraded Worker that declares nothing refuses tool requests before its handler (OUTBOUND), and Console stops sending them to it.
  That includes a Worker declaring `STRUCTURED_OUTPUT_WITH_TOOLS` - the combination still needs `TOOL_CALLING`.
- **Forced tool choices need an explicit declaration.** Console sends `REQUIRED` / a named function only to Workers declaring
  `TOOL_CHOICE_REQUIRED` / `TOOL_CHOICE_NAMED`. A Worker on `0.1.9` or older cannot declare them, so it no longer receives such
  requests; ordinary inference, streaming, `AUTO` tool calling and tool history keep working with it as before.
- Error codes: `NodeError.UNSUPPORTED_TOOL_CALLING` / `UNSUPPORTED_TOOL_CHOICE` are the strings Workers already used; a Worker may
  still send its own codes (`NodeRequestException`).

#### DIRECT v3 endpoints

A `0.1.9` node may already serve the v2 paths without knowing the tool contract, so v2 cannot protect a forced tool choice: if
the same endpoint is replaced by an older node before Console's next health check, a v2 request would be run as `AUTO`. Console
therefore sends a request whose acceptance depends on the revision-2 tool capabilities (at least a forced `toolChoice`) only on
the v3 paths, and only when the node declares `DIRECT_PROTOCOL_V3`:

| Node | v1 / v2 (unchanged) | v3 |
|---|---|---|
| Worker | `/api/v1/invoke`, `/api/v1/stream`, `/api/v2/invoke`, `/api/v2/stream` | `POST /api/v3/invoke`, `POST /api/v3/stream` |
| Router | `/api/v1/route`, `/api/v2/route` | none |

- The SDK does not own these endpoints: map the v3 paths to the same handlers and call `ResponseFormatGuard.check` and then
  `ToolCallingGuard.check` before any work. A v3 request may carry a format as well; both guards apply.
- Never answer 404 / 405 from a v3 path for any other reason: Console reads them as "v3 not served" and does not retry on v1 / v2.
  An older node has no v3 path and answers 404 before running anything.
- `DIRECT_PROTOCOL_V3` says nothing about tool or format support and does not imply `DIRECT_PROTOCOL_V2`; declare each one you serve.
  A node serving v3 should apply `ToolCallingGuard` on v1 / v2 as well.

### DIRECT route cancel (since `0.1.12`)

Over DIRECT, Console gives up on a Router call on its Router Timeout, its request deadline, or when its own request thread is
interrupted (the client went away). Closing that HTTP connection does not reach a Servlet Router's handler, so a Router can
take part in an explicit cancel contract by declaring `DIRECT_ROUTE_CANCEL`:

```yaml
infra:
  node:
    capabilities:
      - DIRECT_ROUTE_CANCEL
```

- Console sends `X-Infra-Route-Call-Id: <uuid>` on `/api/v1/route` and `/api/v2/route` - a new UUID for every Router call
  (a re-route of the same inference request is a new call), never the inference request id. The request body is unchanged.
- When it gives up on that call it sends, at most once and without waiting for the answer (2 s limit),
  `POST /api/v1/route/cancel` with the same header and the node API key. Console sends neither the header nor the cancel to a
  Router that does not report the capability (`0.1.11` and older, or any Router that does not declare it).
- The SDK serves both sides, so the Router needs no code: a Servlet filter tracks the call while the Router's handler runs on the
  request thread, and the cancel endpoint interrupts exactly that thread. The application's route handler must be a plain
  synchronous Spring MVC handler. A reactive (WebFlux) application declaring the capability fails startup.
- The cancel endpoint is under `/api` and needs the API key like every other path (`401` without it); it cannot be listed in
  `public-paths`. A missing or malformed call id is `400`. Otherwise it answers `200` with `DirectRouteCancelResponse`:

| `status` | Meaning |
|---|---|
| `CANCEL_REQUESTED` | The call was running; its handler thread was interrupted (once - a repeated cancel answers this again). |
| `NOT_RUNNING` | No handler is running for the call (finished, unknown, or not started yet). A later arrival of the same call is refused with `409` before its handler runs. |
| `NOT_RUNNING_UNRECORDED` | As `NOT_RUNNING`, but the tombstone table is full: a later arrival is not refused. |

- Tombstones (cancels that found no running call) expire after 5 minutes and are capped at 8192 entries per Router process; nothing
  is shared between Router instances or kept across restarts. Running calls are bounded by the server's request threads.
- The interrupt is decided under the same lock as the call's end, and the filter clears a leftover interrupt when the handler
  returns, so a pooled thread is never interrupted on behalf of an earlier call.
- **A cancel is a signal, not a stop.** `CANCEL_REQUESTED` says the handler thread was interrupted. Whether the handler stops depends on
  what it is blocked in, and whether the AI runtime it called stops generating is up to that runtime - an HTTP client giving up does
  not necessarily stop the remote model. Never use `Thread.stop` or kill a runtime to force it.
- The header is ignored by a Router without the capability, and a request without it (an older Console) is served untracked, exactly
  as before. OUTBOUND keeps its own `CANCEL` message; this contract is DIRECT only and means nothing on a Worker.

### DIRECT call status (since `0.1.15`)

Console holds one capacity slot per call it sends to a Worker. When the client leaves or a deadline passes, Console frees the slot although
your handler may still work; when the Console process is killed, the next one has to wait for the slot's lease (5 minutes by default) -
unless it can ask the Worker whether the call is over. Opt in by declaring the capability:

```yaml
infra:
  node:
    capabilities:
      - DIRECT_WORKER_CALL_STATUS
```

The SDK then tracks invoke / stream calls (all versions) that carry Console's per-call id and token, and answers
`GET /api/v1/calls/{callId}` with `RUNNING`, `FINISHED` or `UNKNOWN`. Without the capability nothing is registered. With `UNKNOWN` the answer
also carries `"declared": false` when it is certain that this very call was cancelled and its handler declared nothing
([below](#work-that-outlives-a-cancel-since-0115)); in every other case the field is missing, which does not mean `false`.

- **A call is `FINISHED` when your handler has ended**, so declare the capability only if your handlers end when their work does. A
  synchronous MVC handler needs nothing else. A **WebFlux invoke** that does blocking work must run it through
  `WorkerCalls.blocking(...)` instead of `Mono.fromCallable(...).subscribeOn(boundedElastic())`: cancelling a `Mono` does not stop
  blocking work, and without it a cancelled call is answered `UNKNOWN`.

  ```java
  @PostMapping(NodeEndpoints.INVOKE)
  Mono<ChatResponse> invoke(@RequestBody WorkerRequest request) {
      return WorkerCalls.blocking(() -> service.invoke(request));
  }
  ```
- A **WebFlux stream** that is cancelled is answered `UNKNOWN` too: a cancel does not stop a thread the handler started itself or a hot
  source. If cancelling your stream does end its work - an HTTP client stream that closes its connection, for example - say so:

  ```java
  return WorkerCalls.endsOnCancel(chatClient.stream(request));
  ```

  This speaks for the whole call, so any other work the handler starts must end with the cancel too, or run in `WorkerCalls.blocking`.
- `FINISHED` says nothing about an external runtime (Ollama, vLLM) that keeps computing after its client is gone.
- A call id that runs or has run here is answered `409`. The token is kept only as a SHA-256 hash and never logged.
- In memory only: at most 8,192 running calls (more are served untracked) and 1,024 ended ones for 10 minutes,
  plus up to 8,192 ended ones that Console asked about or that were cancelled. After a Worker restart
  every answer is `UNKNOWN`, and the slot returns when its lease ends.
- **A Worker process that is killed** takes its answers with it: the slots of calls that were running return only after the lease
  (5 minutes), declared or not. A normal shutdown lets running calls finish first.

Contract: [wire-protocol.md §3.6](docs/wire-protocol.md#36-status-of-a-direct-call).

### Work that outlives a cancel (since `0.1.15`)

Console counts one capacity slot per request. When the client leaves, a stream's slot is normally free at once - while a handler that
does not react to the cancel goes on, so more calls can run than the Worker's `concurrency` allows. `WorkerCalls` tells Console when the
work is really over. One declaration serves both transports:

| | OUTBOUND | DIRECT |
|---|---|---|
| Declared (`WorkerCalls.blocking` / `endsOnCancel`) | Console keeps the slot until the declared work has ended | Console 0.4.0 asks the call status above and keeps the slot until the declared work has ended (needs the capability) |
| Declared work that runs longer than the slot's lease (5 minutes) | Console asks this node every 30 s and keeps the slot while the work runs; nothing to configure (`OUTBOUND_WORKER_REQUEST_STATUS` is reported by the SDK) | the same through the call status |
| Not declared, stream | slot free as soon as the SDK has answered the cancel - normally one round trip | as before |
| Not declared, invoke | slot kept until the handler returns, as before | as before |

- The client's answer is never delayed. Only the slot is.
- Needs Console 0.4.0 (WebSocket subprotocol `inframesh.request-ended.v2`, offered when the application registers a stream handler for `WorkerRequest`). With an older Console nothing changes for streams.
- Works in WebFlux and Spring MVC handlers that return a reactive type, and in OUTBOUND handlers.
- **Where to declare.** The SDK finds the call through the Reactor `Context` of the subscription (or the thread of the handler call), so the
  declaration has to be part of the pipeline your handler returns, or be made on the handler's thread:

  | Your handler | Tracked |
  |---|---|
  | `WorkerCalls` anywhere in the returned `Mono` / `Flux`: behind `subscribeOn`, `publishOn`, `flatMap`, `defer`, `retry`, `merge`, nested | yes, until the last declared piece has ended |
  | one declared source subscribed several times in the same call | yes, until the last subscription has ended |
  | clean-up that a cancelled source runs in its own `doFinally` / `doOnCancel` **before** it passes the signal on | yes |
  | clean-up started asynchronously by a cancel; work after your handler has answered by itself, for example after `.timeout(...)` | no |
  | a thread, executor or `subscribe()` of your own, even if it calls `WorkerCalls` | no - the SDK cannot connect it to the call |
  | a hot or shared source (`share()`, `publish()`) wrapped in `endsOnCancel` | **do not**: the cancel ends this subscription, not the source. That is a wrong declaration |

  The SDK does not follow threads or external runtimes by itself. What you do not declare is treated as over when the client is gone.
- A Worker process that is killed, or hangs, cannot report. The slots of the streams it was running - declared or not, because Console
  cannot know which - then return after Console's grace period (default 300 s), as those of an invoke always did. A normal shutdown reports for up to 1 second before it closes the connection.
- It is about your handler. An external runtime that keeps computing after its connection is closed is not covered.

Contract: [wire-protocol.md §4.5.2](docs/wire-protocol.md#452-streams-that-outlive-a-cancel) and [§4.5.3](docs/wire-protocol.md#453-asking-whether-requests-still-run).

### Request deadline (since `0.1.15`)

`WorkerRequest.timeoutMillis` and `RoutingRequest.timeoutMillis` carry the remaining time budget of the whole client request,
in milliseconds, computed by Console right before it sends the request (a reselection or retry does not reset it - the value
just gets smaller). Console's own deadline remains the final limit; the value cannot account for the network transfer time.

| Value | Meaning |
|---|---|
| absent / `null` | Unknown: an older Console, or a streaming request (Console does not send it for streams). Behaves exactly as before. |
| positive | The most the node should spend. Use it to bound the runtime / model call. |
| `0` or negative | Already expired - do not run the request. |

OUTBOUND (non-streaming `REQUEST`): the SDK enforces it. A request already expired when its turn comes - zero or negative, or
used up while queued, measured from arrival - never reaches your handler and is answered with `ERROR` code `REQUEST_FAILED`.
Otherwise, when the budget runs out the request is cancelled exactly like a `CANCEL` (your handler's thread is interrupted, the
request ends with `ERROR` code `CANCELLED` once the handler returns). Stopping the actual model computation is up to your
handler: the SDK can only interrupt the thread. No new error code is used.

DIRECT: the SDK does not own your `/api/v1/invoke` / `/api/v1/route` endpoints - check `timeoutMillis != null && timeoutMillis <= 0`
there and refuse, and bound your runtime call by a positive value. STREAM requests: not applied.

### Serving streams

Register a `NodeStreamRequestHandler` bean to serve `STREAM_REQUEST`. It returns a
`org.reactivestreams.Publisher` (a Reactor `Flux` is one); the SDK owns the rest of the stream
lifecycle: it subscribes, sends every element as a `STREAM_CHUNK` with an increasing `sequence`,
and ends with `STREAM_COMPLETE`, or `STREAM_ERROR` if the publisher fails or the handler throws
(code `REQUEST_FAILED`, or the failure's own code - see [Error codes](#error-codes)).
A `CANCEL` for the stream's `requestId`, or losing the connection, cancels the subscription and
sends nothing further.

```java
// Worker: streaming inference
@Bean
NodeStreamRequestHandler<WorkerRequest, ChatStreamResponse> outboundStreamRequestHandler(WorkerService workerService) {
    return NodeStreamRequestHandler.of(WorkerRequest.class, workerService::stream);
}
```

This needs `org.reactivestreams:reactive-streams` on the classpath (already there with Reactor /
WebFlux). Nodes that register no `NodeStreamRequestHandler` do not need it.

### Creating the connection yourself (without the auto-configuration)

The auto-configuration wraps your `NodeRequestHandler` / `NodeStreamRequestHandler` beans in `ResponseFormatGuard` and
`ToolCallingGuard` with the capabilities from `infra.node.capabilities`, so a request using a format or tools the node did not
declare fails (`UNSUPPORTED_RESPONSE_FORMAT` / `UNSUPPORTED_TOOL_CALLING` / `UNSUPPORTED_TOOL_CHOICE`) before your handler runs.
A `WebSocketOutboundNodeConnection` you construct yourself gets none of this: wrap the handlers the same way, format guard
outside, with the same capability set your health report declares - and declare only what your handler really supports.

```java
import com.inframesh.node.connection.NodeRequestHandler;
import com.inframesh.node.connection.NodeStreamRequestHandler;
import com.inframesh.node.connection.ResponseFormatGuard;
import com.inframesh.node.connection.ToolCallingGuard;
import com.inframesh.node.connection.WebSocketOutboundNodeConnection;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeCapability;

Set<NodeCapability> capabilities = EnumSet.of(NodeCapability.TOOL_CALLING); // what the handlers really support

NodeRequestHandler<WorkerRequest, ChatResponse> invoke = ResponseFormatGuard.wrap(
        ToolCallingGuard.wrap(NodeRequestHandler.of(WorkerRequest.class, workerService::invoke), capabilities), capabilities);
NodeStreamRequestHandler<WorkerRequest, ChatStreamResponse> stream = ResponseFormatGuard.wrap(
        ToolCallingGuard.wrap(NodeStreamRequestHandler.of(WorkerRequest.class, workerService::stream), capabilities), capabilities);

WebSocketOutboundNodeConnection connection = new WebSocketOutboundNodeConnection(
        properties, invoke, stream, List.of(), healthSource, null, null); // healthSource reports the same capabilities
connection.connect();
```

`ToolCallingGuard.wrap` leaves a Router handler (`RoutingRequest`) unchanged; `ResponseFormatGuard.wrap` guards both
(`ROUTING_RESPONSE_SCHEMA_SENSITIVITY` for a Router). A DIRECT node's own endpoints call `check` instead - see
[Formats together with tools](#formats-together-with-tools-since-019) and
[Tool calling capabilities](#tool-calling-capabilities-since-0110).

### Cancellation and your runtime

The SDK delivers a cancel with standard Java / Reactive Streams means and adds no cancel hook of its own:

| Request | Signal your code receives | Raised by |
| --- | --- | --- |
| OUTBOUND `REQUEST` (`NodeRequestHandler`) | The handler's thread is **interrupted**. A request cancelled before it started never reaches the handler. | `CANCEL`, the request deadline (`timeoutMillis`) running out, the connection being lost, `disconnect()` / shutdown |
| OUTBOUND `STREAM_REQUEST` (`NodeStreamRequestHandler`) | **`Subscription.cancel()`** on your publisher (cancelled right after subscribing if the cancel came first) | `CANCEL`, the connection being lost, shutdown |
| DIRECT | Whatever your web framework does when the HTTP connection closes; Routers can also use [DIRECT route cancel](#direct-route-cancel-since-0112) | Console closing the HTTP request |

- **A signal is not a stop.** The SDK never stops a thread forcibly or calls the runtime itself. Whether the model stops
  generating depends on your adapter turning the signal into a cancel of the runtime call - closing an HTTP connection to the
  runtime does not necessarily stop the computation on the runtime's side.
- Your adapter's job: react to the interrupt (blocking I/O that ignores interrupts, such as a plain socket read, keeps running)
  or to the Reactive Streams cancel, cancel the runtime call (for example the HTTP client's call), and release what it holds - in a
  `finally` / `doFinally` that runs on normal completion, failure and cancel alike.
- A cancelled `REQUEST` ends with `ERROR` code `CANCELLED` only once your handler returns, and stays counted in `activeRequests`
  until then; a stream ends without a further message. A repeated cancel, or a cancel after the request finished, does nothing.
- Example: `CancellableOpenAiCalls` in the
  [worker-stream-example](https://github.com/InfraMeshLabs/infra-worker/tree/main/worker-stream-example) cancels the underlying
  OkHttp call on an interrupt (invoke) or a `Flux` cancel (stream); with it, cancelling stopped the Ollama / OpenAI-compatible
  HTTP call. Stopping the computation inside vLLM or an ONNX runtime has not been verified.

### Active requests

`NodeHealthResponse.runtime.activeRequests` is the number of requests the Worker is running
inference for right now - nothing else (not Console's in-flight count, a queue size, pending
WebSocket messages or HTTP connections). For OUTBOUND the SDK maintains it through
`ActiveRequestCounter`:

| Message | Counted from | Until |
| --- | --- | --- |
| `REQUEST` | the `NodeRequestHandler` starts | it returns or throws (sending the `RESPONSE`/`ERROR` is not included) |
| `STREAM_REQUEST` | the stream is accepted | the stream ends - complete, error or cancelled, exactly once |

A `CANCEL` does not decrement by itself; it cancels the stream (or interrupts the `REQUEST` handler),
and the stream ending (or the handler returning) does. Only
handlers whose request type is `WorkerRequest` are counted, so a Router's
`NodeRequestHandler<RoutingRequest, RoutingResponse>` never shows up as an active request. Do not
increment `ActiveRequestCounter` again inside an OUTBOUND handler - that would count the request
twice.

### Other messages

`NodeMessageHandler` beans receive every other inbound envelope type (`NodeEnvelope<JsonNode>`,
payload left as raw JSON) for protocol messages beyond REQUEST/RESPONSE, `CANCEL` included.
Without a `NodeStreamRequestHandler` they also receive `STREAM_REQUEST`, and a node can serve
streams there itself by sending `STREAM_CHUNK`/`STREAM_COMPLETE`/`STREAM_ERROR` through
`OutboundNodeConnection.send` - but the SDK cannot see where such a stream ends, so it is not
counted in `activeRequests`.

`NodeEnvelope.create(type, nodeId, requestId, payload)` fills a fresh `messageId` and the current
timestamp.

### Health reporting

While connected, the SDK pushes a `HEALTH` envelope every `health-interval` (and once right after
each connect/reconnect). Its payload is `NodeHealthResponse` from the same `NodeHealthService` that
serves DIRECT's `GET /api/v1/health`, so Worker and Router report identical payloads; Console
already knows the node type from the handshake. `HEARTBEAT` (connection alive) and `HEALTH`
(node runtime health) are separate - `CONNECTED != HEALTHY`. No HEALTH is sent while disconnected,
reporting restarts on reconnect and stops on shutdown. A `HEALTH_ACK` from Console reaches
`NodeMessageHandler`s like any other message and does not change connection state.

To send an envelope yourself, inject `OutboundNodeConnection` (`connect`, `disconnect`,
`isConnected`, `send(NodeEnvelope)`).

### Behavior

| Concern | Behavior |
| --- | --- |
| Endpoint | `ws(s)://<console-url host>/ws/v1/nodes/connect` (`http`→`ws`, `https`→`wss`) |
| Authentication | `X-Infra-Node-Id` and `X-Infra-Node-Credential` handshake headers. The credential never appears in the URL, a query parameter, a `NodeEnvelope`, a heartbeat, a log line, or an exception message. |
| SDK version (since `0.1.15`) | The handshake also carries `X-Infra-Node-Sdk-Version` (e.g. `0.1.15`, read from a resource generated by the build). Diagnostic only: Console 0.4.0 writes it into its connection log; it is never used for authentication, routing or rejecting a connection. Left out if the resource cannot be read. |
| Lifecycle | Spring `SmartLifecycle`: connects when the context starts. A connection failure never fails startup — it is logged and retried. |
| Heartbeat | `NodeEnvelope<NodeHeartbeat>` every `heartbeat-interval` while connected; stopped on disconnect, restarted after reconnect. |
| Response detection (since `0.1.13`) | Each heartbeat also sends a standard WebSocket Ping (Console's servlet container answers with a Pong; no new InfraMesh message). If no frame at all (Pong, Ping or message) arrives for `response-timeout` (default 30s, `0` disables), the connection is aborted and the normal reconnect runs - same `nodeId` / `credential`, in-flight requests on it are cancelled as on any disconnect. Since `0.1.15` it also bounds the handshake: one that is never answered is given up and retried (up to `0.1.14` it blocked reconnecting for good). Detects a Console that keeps the TCP connection open but no longer runs (paused process, an Active-Passive Console that lost its role). Detection takes up to `response-timeout + heartbeat-interval`. A proxy in between must pass Ping / Pong frames (TCP / HTTP Upgrade proxies do; a proxy that answers Pings itself would hide a stopped Console). A Pong only shows that the Console process answers - not that it can serve requests or holds the active role (Console enforces that itself by rejecting or closing connections). Works with any Console version. |
| Reconnect | Exponential backoff with jitter: attempt `n` waits a random delay in `[initial-delay, min(initial-delay × 2^max(n,1), max-delay)]` - the first reconnect too (1-2 s with the defaults, since `0.1.15`; up to `0.1.14` it waited exactly `initial-delay`). Same `nodeId`/`credential`; never re-registers. Concurrent close/error/handshake-failure events schedule a single reconnect. A successful connect resets the backoff. Since `0.1.15` the delay depends on Console's signal - see the table below. |
| Connection identity | A late `RESPONSE` for a `REQUEST` received on a connection that has since been replaced is dropped rather than sent over the new connection. Late events from a replaced connection do not affect the current one. Since `0.1.15` the node reports, after the reconnect, only that such an inference request **has ended** (`REQUEST_ENDED`, no result) and keeps the entry until Console confirms that its capacity slot is settled (`REQUEST_ENDED_ACK`) - for at most 1,024 requests / 10 minutes, in memory without content. Streams declared with `WorkerCalls` are also reported on the live connection when they end after a cancel. Only with a Console that selected the subprotocol in the handshake (0.4.0) ([wire-protocol.md §4.5.1](docs/wire-protocol.md#451-reporting-ended-requests-after-a-reconnect)). |
| Shutdown | Forbid reconnects → cancel a pending reconnect → stop heartbeat → close the socket. A handshake that completes after shutdown began is closed immediately instead of reviving the connection. |

#### Reconnect by Console signal (since `0.1.15`)

| Signal | Reconnect |
|---|---|
| Close `4002` credential revoked, `4003` credential expired, handshake HTTP `401` | Only after `reconnect.credential-failure-delay` (default 5 min) plus 0-10% jitter, logged at ERROR. Never the short backoff. |
| Close `4000` replaced by a newer connection of the same node | Stops reconnecting (state `DISCONNECTED`, logged at ERROR): another process holds this node identity. Restart the node (or call `connect()`) to take over again. |
| Close `4004` Console not active, handshake HTTP `503` (Active-Passive switch-over) | Normal backoff. |
| Handshake HTTP `429` | At least a valid `Retry-After` (delay-seconds or HTTP date), capped at `credential-failure-delay`, and never less than the normal backoff. A missing, unparsable or negative value means the normal backoff. |
| Anything else (`4001` heartbeat timeout, `1000` / `1001` / `1006` / `1011`, network errors, other HTTP statuses) | Normal backoff. |
| Explicit shutdown (`disconnect()` / `stop()`) | No reconnect. |

Only an event of the current connection counts: a late close of an older connection (including a late `4000` or
`4002`) is ignored and never stops or delays the current one. A long credential retry is cancelled by shutdown like any
other pending reconnect.

### Credential lifecycle

The credential is issued by InfraMesh Console. The registration response returns the first one;
more can be issued from the Console (**Nodes → node → Credential → Manage credentials**). The raw
credential is shown only once, at issue time — Console stores only its hash.

Set it through the environment rather than a file in version control:

```bash
INFRAMESH_NODE_ID=<nodeId>                 # never changes
INFRAMESH_NODE_CREDENTIAL=<credential>
```

The SDK reads `nodeId` and `credential` once, at startup. Changing the credential therefore needs a
node restart; reconnects always reuse the credential the process started with.

**Rotation** — a node may have several valid credentials at once, so a credential can be replaced
without a window in which the node cannot authenticate:

1. Issue a new credential in the Console. The current credential and connection stay valid.
2. Disable the node in the Console. This only stops new requests from being routed to it
   (including sticky Session Affinity sessions); requests already running keep running.
3. Wait for running requests to finish: the node's **Active requests** in the Console node detail
   (reselect the node to refresh) should reach `0`. If it stays above `0`, wait for your longest
   request timeout. Router nodes have no such counter — wait for the router request timeout.
4. Set `INFRAMESH_NODE_CREDENTIAL` to the new credential.
5. Restart the node.
6. In the Console credential list, check that the new credential is marked **Connected**.
7. Enable the node again.
8. Revoke the previous credential. Nothing is disconnected, because no connection uses it anymore.

Steps 2, 3 and 7 avoid failing requests during the restart; skip them if a few failed requests are
acceptable. Disabling a node does not cancel or complete running requests — any request still
running when the node restarts fails on the Console side.

If the node cannot connect with the new credential (for example a copy error), the previous
credential is still valid — restore the previous configuration and restart.

Do not run the old and the new process at the same time: the Console keeps one connection per
node, so the two processes keep replacing each other's connection. Stop the old process first
(revoking the old credential also stops it from reconnecting).

**Revocation and expiry** — when a credential is revoked, Console closes the connection
authenticated with it (close code `4002`). A credential can also be issued with an expiry date;
when it expires, Console closes the connection (close code `4003`, checked every 10 seconds).
Credentials issued at registration never expire. Since `0.1.15` the SDK then retries only every
`outbound.reconnect.credential-failure-delay` (default 5 minutes, 0-10% jitter) instead of on the short backoff, logging
each rejection at ERROR (`InfraMesh Console rejected this node's credential (close 4002 credential revoked) - retrying in
...`); up to `0.1.14` it retried with the normal backoff (up to `outbound.reconnect.max-delay`). The credential itself is
never logged.

Recovering from a rejected credential - the SDK reads the credential once at startup, so a retry succeeds only if Console
accepts that same credential again:

| Situation | What recovers it | Restart needed |
|---|---|---|
| Credential revoked (`4002`) | Console has no "un-revoke": issue a new credential, set `INFRAMESH_NODE_CREDENTIAL`, restart | Yes |
| Credential expired (`4003`) | Console cannot extend an expiry: issue a new credential, set it, restart | Yes |
| Handshake `401` for another reason (node switched to DIRECT, wrong `node-id` / `credential` in the settings) | Fix it on the Console side (for example switch the node back to OUTBOUND) - the next long retry connects; or fix the settings and restart | Only when the settings change |
| New credential issued while the old one is still valid (rotation) | The rotation steps above | Yes (step 5) |

The SDK has no credential hot reload.

## Node Health

Router and Worker nodes can expose runtime health information through:

```http
GET /api/v1/health
X-Infra-Api-Key: <NODE_API_KEY>
```

Health information may include:

- CPU usage (average since the previous reading, at least one second apart; `null` until the first second after startup)
- Memory usage
- GPU utilization (the GPU command runs at most once per second)
- GPU memory
- Active requests

CPU-only nodes are supported.

## Authentication

Every inbound HTTP request to a node must carry the node API key (`infra.node.api-key`; from `0.1.15` also `inframesh.node.api-key` - see [Settings prefix](#settings-prefix-since-0115)):

```http
X-Infra-Api-Key: <NODE_API_KEY>
```

Since `0.1.11` the check is **fail-closed** and identical on Servlet (Spring MVC) and WebFlux:

- Every path requires the key - the SDK paths (`/api/v1`, `/api/v2`, `/api/v3`), any future API version, and the
  application's own endpoints. A request without the right key gets `401` before it reaches a handler.
- Only paths listed in `infra.node.public-paths` (Spring path patterns, none by default) are served without the key,
  for example an orchestrator probe. A pattern that would open the node API (`/api/**`) fails startup.
- Ambiguous request paths are rejected with `400` whatever the key: percent-encoded ASCII characters, backslashes,
  `;` path parameters, empty or dot segments, control characters. Console never sends such paths.
- Without an API key every request is rejected with `401` (a warning is logged at startup).
- The key is compared in constant time and is never logged or echoed.
- On Servlet, an internal `FORWARD` / `INCLUDE` is checked again on its target path, so a public path cannot hand a
  request on to a protected handler.
- CORS preflight (`OPTIONS`) requests are not an exception: nodes are called by Console, not by browsers.
- A separate Spring Boot management port (`management.server.port`) is served outside this filter. Bind it to a private
  address or firewall it; endpoints on the application port (including `/actuator/**`) need the key unless listed.

The key is a UUID - the one Console issues when a DIRECT node is created (or its key is rotated); a value that is not a UUID fails startup.

```yaml
infra:
  node:
    api-key: <NODE_API_KEY>
    public-paths:            # optional
      - /actuator/health
```

### Settings prefix (since `0.1.15`)

The examples in this README use `infra.node.*` because it works with `0.1.14` and earlier as well as with `0.1.15`. With `0.1.15`
or later, prefer `inframesh.node.*`:

From `0.1.15`, `api-key`, `capabilities` and `public-paths` have the standard prefix `inframesh.node.*` (the same prefix as the OUTBOUND
connection settings). The earlier `infra.node.*` keys keep working as an alias; removing the alias is not planned before `2.0`.
Each key is resolved on its own:

1. `inframesh.node.<key>` is used when it is set in any property source - **also when it is set to an empty value**
   (an empty `api-key` means no key: every request gets `401`; it does not fall back to the alias).
2. Otherwise `infra.node.<key>`.
3. Otherwise the default (no key, no capabilities, no public paths).

If both are set to different values the standard key wins and a WARN names the two keys (never the values). This is decided
per key before property-source precedence: an `inframesh.node.api-key` in `application.yml` wins over an `INFRA_NODE_API_KEY`
environment variable. Environment variables bind as usual: `INFRAMESH_NODE_API_KEY`, `INFRAMESH_NODE_CAPABILITIES_0`, ... and the
old `INFRA_NODE_*` names.

Upgrading from `0.1.10` or earlier: any endpoint that was served without the key now needs the key or an explicit
`public-paths` entry. See the `0.1.11` release notes and the security advisory.

## Installation

`infra-node` requires Java 17 or later.

> **Published version: `0.1.14`.** `0.1.15` described in this README is still in development and is **not on Maven Central**
> yet (an earlier `v0.1.15` tag exists, but its artifact was never published and the final `0.1.15` will be built from a later
> commit). Until `0.1.15` is published, use `0.1.14` below, or build `0.1.15` locally ([Local Development](#local-development)).

### Gradle

```gradle
repositories {
    mavenCentral()
}

dependencies {
    implementation 'io.github.inframeshai:inframesh-node:0.1.14'   // 0.1.15 once published
}
```

### Maven

```xml
<dependency>
    <groupId>io.github.inframeshai</groupId>
    <artifactId>inframesh-node</artifactId>
    <version>0.1.14</version> <!-- 0.1.15 once published -->
</dependency>
```

### Dependency versions and Jackson security

The SDK brings Jackson 3 (`tools.jackson.core:jackson-databind`, an `api` dependency) and a few Spring
modules as ordinary versioned dependencies - it does not force versions on your build (no enforced
platform, no resolution strategy). `0.1.13` and earlier publish `jackson-databind` / `jackson-core` 3.1.5,
which has known HIGH advisories (for example GHSA-cxp5-3px4-pw24, GHSA-7hhh-6rmp-j9qf, GHSA-p6pp-m3f8-5c89).
`0.1.14` and later publish Jackson 3.1.8 (security patch release).

Which Jackson your application actually runs depends on how your build manages versions, with any SDK release:

- Spring Boot dependency management (the `io.spring.dependency-management` plugin, or the Maven parent /
  BOM import): Jackson and Spring come from **your** Spring Boot version. Spring Boot 4.2.0 picks Jackson
  3.1.8; Spring Boot 4.0.0 - 4.0.8 pick a Jackson 3 below 3.1.7 (4.0.0 picks 3.0.2), which these advisories
  affect.
- A Gradle `platform(...)` import of the Spring Boot BOM: the higher version wins, so the version the SDK
  publishes is kept.

This is a security recommendation, not a runtime requirement - the SDK still runs on Spring Boot 4.0.0 (see
[Requirements](#requirements)). On Spring Boot 4.0.0 - 4.0.8 with dependency management, either upgrade to a
Spring Boot 4.x release whose Jackson includes the fixes (4.0.9 or later), or manage all Jackson 3 modules
consistently at a fixed version (for example through the `tools.jackson:jackson-bom` version) - raising
only `jackson-databind` leaves `jackson-core` and the other modules at the old version. Check what your
build really resolves (`./gradlew dependencyInsight --dependency jackson --configuration runtimeClasspath`
or `mvn dependency:tree -Dincludes=tools.jackson.core`). The SDK cannot protect against a build that pins
an older, vulnerable version.

## Local Development

Build the SDK:

```bash
./gradlew build
```

Publish to Maven Local:

```bash
./gradlew publishToMavenLocal
```

Use the local publication from another Gradle project without changing that project's
repositories: build it with an init script (kept outside the project) that lets only
`inframesh-node` come from `~/.m2`. Everything else still resolves from Maven Central, and the
project's own build keeps using the released artifact:

```gradle
// local-sdk.gradle
allprojects {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeModule('io.github.inframeshai', 'inframesh-node') }
        }
    }
}
```

```bash
./gradlew -I /path/to/local-sdk.gradle build
```

Do not add a plain `mavenLocal()` to a project's repositories: any artifact in `~/.m2` with the
same coordinates would then be used instead of the one on Maven Central.

The init script only applies when the consumer asks for the same version as the local build. To try an
unreleased SDK (for example `0.1.15`) in a project that still declares the published version, use a Gradle
composite build instead - it replaces `io.github.inframeshai:inframesh-node` whatever version is declared,
without changing the project:

```bash
# from infra-console/backend, infra-router or infra-worker (sibling checkouts)
./gradlew --include-build ../../infra-node build      # infra-console/backend
./gradlew --include-build ../infra-node build         # infra-router, infra-worker
```

`./gradlew dependencyInsight --dependency inframesh-node` then shows `project :infra-node:inframesh-node`.

## Requirements

- Java 17 or later
- Spring Boot 4.x with Spring Framework 7.x and Jackson 3.x (`tools.jackson`) - Servlet (Spring MVC) and Reactive
  (WebFlux) applications
- Spring Boot 3.x is not supported (Spring Framework 6 / Jackson 2)

Verified at runtime with Spring Boot 4.0.0, 4.0.11, 4.1.4 and 4.2.1 (Servlet and Reactive, DIRECT and OUTBOUND
auto-configuration). Other 4.x versions are expected to work but were not each tested; compatibility with a future Spring
Boot 5.x is not guaranteed. One combination does not work: a WebFlux application on Spring Boot **4.0.0** whose Gradle build
imports the BOM with `platform(...)`. The SDK then raises only some Spring Boot modules to 4.0.10 and the application starts
without a web server. Use 4.0.1 or later, `enforcedPlatform(...)` or the `io.spring.dependency-management` plugin; Maven is
not affected. `0.1.14` behaves the same. Running on Spring Boot 4.0.0 - 4.0.8 is supported, but see
[Dependency versions and Jackson security](#dependency-versions-and-jackson-security).

## Versioning

`infra-node` follows semantic versioning.

### `0.1.15` (in development - not published yet)

Release notes: [.github/releases/v0.1.15.md](.github/releases/v0.1.15.md). `0.1.15` is not on Maven Central yet; the
published version is `0.1.14`. The existing `v0.1.15` Git tag points to an earlier commit than the final `0.1.15` (its artifact
was never published) and is planned to be replaced at release time. A separate `0.1.16` is not planned: everything below
ships as `0.1.15`. Changes:

- **Breaking (source and binary): two convenience constructors removed** - `RoutingRequest(List<ChatMessage>, ChatOptions,
  RoutingHints, List<ToolDefinition>, ToolChoice)` and `WorkerRequest(List<ChatMessage>, ChatOptions, List<ToolDefinition>,
  ToolChoice, Boolean)`. Code using them must switch to another constructor (for example the canonical one) and be recompiled;
  an application compiled against `0.1.14` that calls them fails at runtime with `NoSuchMethodError`. Every other constructor,
  every record component and the JSON on the wire are unchanged.
- The bean method `OutboundNodeConnectionAutoConfiguration.outboundNodeConnection(...)` takes more arguments than in `0.1.14`. It is
  called by Spring, not an API: an application that uses the starter, sets properties or defines its own `OutboundNodeConnection` bean
  needs no change. Only code that calls or overrides this method itself has to define its own bean instead.
- Unknown values in three reply / status fields are read as `null` instead of failing the message: `finishReason`
  (`ChatResponse`, `ChatStreamResponse`), `status` (`NodeHealthResponse` - `null` is never `UP`) and `executionLocation`
  (`ModelInfo` - `null` is "unknown, not local"). Fields that decide what a request does or who may do it - `role`,
  `toolChoice.mode`, `responseFormat.type`, `dataRoutingPolicy`, `nodeType` - still reject unknown values. Only these
  per-field rules changed; no mapper setting was relaxed. A receiver on `0.1.14` or older still rejects unknown values.
- **Wire input change: enum values are read by name only** (AU-14). A JSON number, a numeric string (`"1"`), a negative or an
  out-of-range number in any SDK enum field is rejected (`MismatchedInputException`), also in the fields above that read unknown
  names as `null`. `0.1.14` read an in-range number as the value at that position. Names, `null`, missing fields and the
  unknown-name rules are unchanged; this matches the Console. It is applied with `@JsonDeserialize` on the SDK enums only -
  your `ObjectMapper` settings and your own enums are not changed. Java source / binary: no public signature changed (one new
  public class `com.inframesh.node.enums.WireEnumDeserializer`, used by Jackson, not an API to call).
- Settings prefix `inframesh.node.*` for `api-key`, `capabilities`, `public-paths` with `infra.node.*` as an alias
  ([Settings prefix](#settings-prefix-since-0115)).
- `org.reactivestreams:reactive-streams` is now an `api` dependency, so implementing `NodeStreamRequestHandler` (which returns
  a `Publisher`) compiles without Reactor on the classpath.
- An `ERROR` from Console that belongs to no request (Console rejected a `HEALTH`) is logged as a WARN with its code and
  message (control characters removed, length capped) instead of only at debug level. It repeats with each rejected health
  report.
- **Request deadline** (`timeoutMillis` on `WorkerRequest` / `RoutingRequest`) - see [Request deadline](#request-deadline-since-0115).
  The canonical constructors without the field stay (source / binary compatible); a receiver on `0.1.14` ignores the field.
- **Behavioral: reconnect by Console signal** - credential rejections retry every 5 minutes instead of on the short backoff,
  `4000` (replaced) stops reconnecting, `429` honors `Retry-After` ([table](#reconnect-by-console-signal-since-0115)).
  New setting `inframesh.node.outbound.reconnect.credential-failure-delay` (a value below `reconnect.max-delay`, including
  zero or negative, is raised to `max-delay`; unset = 5 minutes; a huge value saturates instead of overflowing).
- **After a reconnect the node reports which inference requests of the lost connection have ended** (no result; new messages
  `REQUEST_ENDED` / `REQUEST_ENDED_ACK`, used only with a Console that supports them), so Console 0.4.0 returns their capacity at once
  instead of at lease expiry (about 5 minutes). Reported when your handler has returned - a handler that ignores its interrupt keeps
  the slot until it does. A handler that waits with `Mono.block()` returns at the interrupt, and a cancelled stream ends at once, even if
  the work behind them goes on: make that work stop with the cancel. OUTBOUND Workers only.
- **Console can ask whether an OUTBOUND request still runs** (`REQUEST_STATUS` / `REQUEST_STATUS_REPORT`, capability
  `OUTBOUND_WORKER_REQUEST_STATUS`, reported by the SDK itself), so that declared work ([below](#work-that-outlives-a-cancel-since-0115)) keeps
  its slot for as long as it really runs instead of at most 5 minutes after the client has gone.
- **DIRECT call status** (`DIRECT_WORKER_CALL_STATUS`, opt-in) - the same for DIRECT Workers: a Console that took over asks whether a
  call of the previous one is over ([DIRECT call status](#direct-call-status-since-0115)).
- **An unanswered handshake no longer blocks reconnecting**: it is given up after `inframesh.node.outbound.response-timeout`.
- A late close / error of an older connection no longer schedules a second reconnect while a reconnect handshake is in flight.
- **Behavioral: the first reconnect is jittered** (B4-O1) - it waits a random 1-2 s (`[initial-delay, min(2 × initial-delay,
  max-delay)]`) instead of exactly `initial-delay`, so nodes dropped at the same moment no longer retry at the same moment. Later
  attempts, `max-delay`, `Retry-After` handling and the settings are unchanged.
- **TLS for the outbound connection** - new optional setting `inframesh.node.outbound.ssl-bundle` (a Spring Boot SSL bundle:
  private CA, client certificate) and one added `WebSocketOutboundNodeConnection` constructor taking an `SSLContext`
  ([TLS](#tls-for-the-outbound-connection-since-0115)).
- A plaintext `console-url` to a non-loopback host logs one WARN at start ([TLS](#tls-for-the-outbound-connection-since-0115)) -
  behavior and settings are unchanged.
- The binary and the sources JAR contain the license (`META-INF/LICENSE`).
- **SDK version in the handshake** - optional diagnostic header `X-Infra-Node-Sdk-Version`; Console only logs it.
- The wire protocol version (v1), the existing messages, error codes and `capabilityRevision` (2) are unchanged; the new message types and
  capability names above are optional and used only when both sides know them (`timeoutMillis` is an
  added optional field, `X-Infra-Node-Sdk-Version` an added optional handshake header).

### Compatibility policy (`1.x`, contract frozen)

The content of this policy and of the [wire protocol](docs/wire-protocol.md) was **frozen on 2026-12-14** as the SDK 1.0
contract. It applies to `1.0.0` and every later `1.x` release. Freezing the contract is not a release: no `1.0.0` (or
release-candidate) artifact has been published or verified yet; `0.1.15` is a `0.x` release.
`0.x` releases are not bound by it.

**Version numbers.** The SDK follows [Semantic Versioning](https://semver.org/). Three version numbers are kept apart and
change independently: the SDK artifact version (this library - on the wire only as the optional diagnostic handshake header
`X-Infra-Node-Sdk-Version`, never negotiated), the wire protocol version (`v1` in
the paths) and the capability revision (`capabilityRevision`, currently `2`) - see
[docs/wire-protocol.md](docs/wire-protocol.md#2-versions).

| Release | May contain |
| --- | --- |
| MAJOR (`2.0`) | Incompatible changes to the public API or the wire contract, removal of deprecated API |
| MINOR (`1.x`) | Compatible additions: new types, methods, optional fields, capabilities, error codes |
| PATCH (`1.x.y`) | Fixes that keep the public API and the wire contract |

**Public API** (covered by this policy):

| Area | Types / keys |
| --- | --- |
| Worker messages | `WorkerRequest`, `ChatMessage`, `ChatOptions`, `ChatResponse`, `ChatStreamResponse`, `ToolCall`, `ToolCallDelta`, `ToolChoice`, `ToolDefinition`, `Usage`, `ResponseFormat` (with `Type`, `JsonSchema`) |
| Router messages | `RoutingRequest`, `RoutingHints`, `RoutingResponse`, `WorkerCandidate`, `ModelInfo` |
| Health | `NodeHealthResponse` (with its nested `SystemInfo`, `RuntimeInfo`, `CpuInfo`, `MemoryInfo`, `GpuInfo`), `ActiveRequestCounter` |
| Wire records and enums | `NodeEnvelope`, `NodeError`, `NodeRegistrationRequest`, `NodeRegistrationResponse`, the enums in `com.inframesh.node.enums` (see the wire rules for adding values) |
| Extension points | `NodeRequestHandler`, `NodeStreamRequestHandler`, `NodeErrorCarrier`, `NodeRequestException`, `ResponseFormatGuard`, `ToolCallingGuard`, `NodeEndpoints` |
| Settings keys | `inframesh.node.api-key` / `capabilities` / `public-paths` (alias `infra.node.*`), `inframesh.node.connection-mode` / `console-url` / `node-id` / `credential`, `inframesh.node.outbound.heartbeat-interval` / `health-interval` / `response-timeout` / `reconnect.initial-delay` / `reconnect.max-delay` / `reconnect.credential-failure-delay` / `ssl-bundle` (since 0.1.15) |

**Experimental** (may change in a minor release): `NodeMessageHandler`, `OutboundNodeConnection`, `DirectRouteCancelResponse`,
`NodeHeartbeat`, `NodeStreamChunk`, `NodeStreamComplete` (their JSON is part of the wire contract; the Java types are not).

**Internal** (no compatibility promise, even when the class is `public`): `WebSocketOutboundNodeConnection`, everything in the
`com.inframesh.node.autoconfigure`, `.collector`, `.filter`, `.router` and `.service` packages, `HealthCheckController`, `NodeProperties`,
`NodeConnectionProperties`, `NodeConnectionState`. Configure them through the settings keys above, not through the classes.

**Three kinds of compatibility** are judged separately for every change:

- **Source** - code written against the SDK still compiles.
- **Binary** - code compiled against an older `1.x` still links and runs without recompiling.
- **Wire** - JSON requests and responses and the DIRECT / OUTBOUND messages from the other version are still handled (rules in
  [docs/wire-protocol.md](docs/wire-protocol.md#8-compatibility-rules)).

A change can be compatible on the wire but not in Java, so Java API compatibility and JSON wire compatibility are reviewed
separately. The records are Java records: adding a component changes the canonical constructor (and record patterns), so a new
optional JSON field is **not** automatically source or binary compatible. Within `1.x`:

- Every public constructor and method signature of the public API that was released in any `1.x` version is kept - not only the
  previous canonical constructor. A new record component therefore comes with constructors that keep every earlier signature.
- Interfaces you implement (`NodeRequestHandler`, `NodeStreamRequestHandler`, ...) do not gain abstract methods. A new `default`
  method is not assumed to be compatible just because it is `default`: it is checked for source conflicts (a method of the same
  signature in an implementing class, or two interfaces with conflicting defaults) and for unchanged behaviour of existing
  implementations before it is added.
- The meaning, unit and `null` rules of existing fields, error codes and capabilities do not change.

**Deprecation.** Public API that is to be removed is first marked `@Deprecated` and stays available (and working) for the rest
of `1.x`; it is removed no earlier than `2.0`. Settings aliases (`infra.node.*`) follow the same rule.

**Security exception.** A fix for a security problem may break compatibility within `1.x` when there is no compatible fix. Such
a change is listed in the release notes with the affected versions and the reason, and announced in a security advisory (as
for the fail-closed API key check in `0.1.11`).

Changes before `1.0.0` are not bound by this policy - for example the two constructors removed in `0.1.15` above. No support
period or end-of-life date has been set for `1.x`; see [SECURITY.md](SECURITY.md) for which versions receive security fixes.

The `0.x` release line represents the active development phase of the SDK. Public APIs and protocol contracts may change before `1.0.0`.

Console, Router, and Worker should use compatible `infra-node` versions because the SDK defines their shared communication contracts.

The SDK version is never negotiated (since `0.1.15` it is sent only in the diagnostic `X-Infra-Node-Sdk-Version` handshake header, which Console only logs); feature support is decided by declared capabilities and `capabilityRevision` (see [docs/wire-protocol.md](docs/wire-protocol.md#2-versions)).

## Related Projects

| Project | Description |
| --- | --- |
| `infra-console` | Control plane and inference orchestration layer |
| `infra-router` | Reference implementation for Router nodes |
| `infra-worker` | Reference implementations for Worker nodes |

## Status

`infra-node` is currently under active development.

APIs and protocol contracts may change before the first stable `1.0.0` release.

## Security

To report a vulnerability, see [SECURITY.md](SECURITY.md). Do not open public issues with vulnerability details.

## License

Apache License 2.0
