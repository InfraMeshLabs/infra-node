# InfraMesh Node Wire Protocol

**Status: FROZEN - SDK 1.0 wire contract** (content frozen 2026-12-14; reviewed against the code 2026-12-14; 2026-12-16: one optional diagnostic handshake header added within the [compatibility rules](#8-compatibility-rules) - §4.2; 2026-12-23: two approved, optional additions so that a Console can return the capacity of requests whose Console process died - the messages `REQUEST_ENDED` / `REQUEST_ENDED_ACK` with the WebSocket subprotocol that enables them, [§4.5.1](#451-reporting-ended-requests-after-a-reconnect), and the status of a DIRECT call with the capability `DIRECT_WORKER_CALL_STATUS`, [§3.6](#36-status-of-a-direct-call); 2026-12-24: approved, optional: a second subprotocol value under which a stream can say that it outlives a cancel, with existing messages only, and an answer to every cancelled stream there, [§4.5.2](#452-streams-that-outlive-a-cancel); the optional field `declared` in the status of a DIRECT call, [§3.6](#36-status-of-a-direct-call); 2026-12-27: approved, optional: the messages `REQUEST_STATUS` / `REQUEST_STATUS_REPORT` with the capability `OUTBOUND_WORKER_REQUEST_STATUS`, by which a Console asks whether a request still runs, [§4.5.3](#453-asking-whether-requests-still-run); a peer without them behaves as before). This document describes how an InfraMesh Console talks to Nodes (Workers and Routers) on the wire, so a Node can be written without the Java SDK. The content was checked against the current Console and the Java SDK `0.1.15`. Within wire protocol v1 / SDK `1.x` it changes only as allowed by [Compatibility rules](#8-compatibility-rules). Freezing the content is not a release: the SDK 1.0 artifacts have not been published or verified yet, and labels below such as **[CURRENT]** still describe the released `0.1.14` and the unpublished `0.1.15`. The Java API compatibility policy is in the [README](../README.md#compatibility-policy-1x-contract-frozen).

Each rule carries one of these labels:

| Label | Meaning |
|---|---|
| **[CURRENT]** | What the Console and the Java SDK actually do today (checked against the code). Where the SDK `0.1.15` behaves differently from `0.1.14` and earlier, the rule says so. Where a rule says "Console (S3a)" / "(S3b)", it applies to Console versions that include those changes; older Consoles behave as noted. |
| **[PLANNED 1.0]** | A commitment of the frozen 1.0 contract (for example "all three DIRECT paths stay"). Where it describes behaviour, that behaviour is already what the current code does. |
| **[1.x CANDIDATE]** | A possible compatible extension after 1.0. Not designed in detail, not implemented. |

Anything not described here is not part of the protocol. In particular: there is **no Router streaming**, no protocol version negotiation (one optional subprotocol only enables the two messages of §4.5.1), and no field or message reserved for future features beyond the unused enum values listed in [Message types](#43-message-types).

The key words MUST, MUST NOT, SHOULD and MAY are used in their usual sense.

---

## 1. Roles and connection modes

| Role | What it does |
|---|---|
| **Console** | Authenticates clients, chooses a Worker (itself, or by asking a Router), sends the inference request, owns capacity, session affinity and request logs. |
| **Worker** | Runs inference. Receives a `WorkerRequest`, returns a `ChatResponse` or a stream of `ChatStreamResponse`. |
| **Router** | Only chooses a Worker. Receives a `RoutingRequest` (with the candidate Workers), returns a `RoutingResponse`. Never streams. |

| Mode | Direction | Transport | Node authentication |
|---|---|---|---|
| **DIRECT** | Console → Node | HTTP (§3) | `X-Infra-Api-Key` header sent by the Console |
| **OUTBOUND** | Node → Console (Node dials out, then the Console sends requests over that connection) | WebSocket (§4) | Node id + credential sent by the Node at handshake |

A Node is registered in the Console with one mode. The request and response bodies are the same JSON objects in both modes; only the transport around them differs.

## 2. Versions

There are three separate version numbers. Do not treat one as another.

| Version | Where it appears | What it means |
|---|---|---|
| **SDK artifact version** (e.g. `0.1.14`) | Maven coordinate `io.github.inframeshai:inframesh-node` | The Java library release. Up to `0.1.14` it is never sent on the wire. **[0.1.15 - unpublished]** The Java SDK sends it only in the optional, diagnostic handshake header `X-Infra-Node-Sdk-Version` (§4.2) - never negotiated and never used to decide anything. A non-Java Node has no SDK version. |
| **Wire protocol version** | The `v1` in `/ws/v1/nodes/connect`, `/api/v1/...` | The overall message format and transport. Only `v1` exists. An incompatible change would need a new path; none is planned. The DIRECT `/api/v2/...` and `/api/v3/...` paths are **feature paths inside wire protocol v1** (§3.3), not new protocol versions. |
| **Capability revision** (`capabilityRevision` in Health, §6.2) | Health response | The meaning of the `capabilities` list. Currently `2`. |

**[CURRENT]** There is no version negotiation, handshake version field or `CONNECT` exchange. Feature support is decided only from the declared `capabilities` and `capabilityRevision` (§6), with one exception: `REQUEST_ENDED` / `REQUEST_ENDED_ACK` need the **Console's** support to be known to the Node, which a Node capability cannot express, so they are enabled by a standard WebSocket subprotocol (§4.5.1, §4.5.2). **[PLANNED 1.0]** This stays the 1.x model: new features are introduced behind new capabilities; there will be no version negotiation step.

## 3. DIRECT (HTTP)

### 3.1 Authentication

Every request from the Console carries `X-Infra-Api-Key: <key>`; the key is configured on both sides when the Node is registered. A Node MUST reject a missing or wrong key with `401`. The Java SDK compares in constant time and requires the key on every `/api/**` path, including `GET /api/v1/health` and the versioned inference paths; paths it may serve without the key must be outside `/api`, and an ambiguous path (e.g. encoded separators) is answered with `400`.

All bodies are `application/json` (UTF-8) unless stated.

### 3.2 Endpoints

| Method / path | Role | Implemented by | Request | Response |
|---|---|---|---|---|
| `GET /api/v1/health` | Worker, Router | Java SDK (or the Node) | - | `NodeHealthResponse` (§5.7) |
| `GET /api/v1/calls/{callId}` | Worker with `DIRECT_WORKER_CALL_STATUS` | Java SDK (or the Node) | - | `{"status": ...}` (§3.6) |
| `POST /api/v1/invoke` | Worker | the Node | `WorkerRequest` | `ChatResponse` |
| `POST /api/v1/stream` | Worker | the Node | `WorkerRequest` | stream of `ChatStreamResponse` (§3.4) |
| `POST /api/v2/invoke`, `/api/v2/stream` | Worker | the Node | `WorkerRequest` with `responseFormat` | as v1 |
| `POST /api/v3/invoke`, `/api/v3/stream` | Worker | the Node | `WorkerRequest` with tools / tool history | as v1 |
| `POST /api/v1/route` | Router | the Node | `RoutingRequest` | `RoutingResponse` |
| `POST /api/v2/route` | Router | the Node | `RoutingRequest` with `responseFormat` | `RoutingResponse` |
| `POST /api/v1/route/cancel` | Router | Java SDK (Servlet apps) | header `X-Infra-Route-Call-Id`, no body | `{"status": "CANCEL_REQUESTED" \| "NOT_RUNNING" \| "NOT_RUNNING_UNRECORDED"}` |

### 3.3 Which path the Console calls (v1 / v2 / v3)

**[CURRENT]** The Console picks one path per request and never falls back to another:

| Path | Console uses it when | Node must declare |
|---|---|---|
| Worker v3 | the Node reports `capabilityRevision: 2` **and** the request offers tools or carries tool history (a `TOOL` message or assistant `toolCalls`) - also when a `responseFormat` is present | `DIRECT_PROTOCOL_V3` |
| Worker v2 | otherwise, `responseFormat.type` is not `TEXT` | `DIRECT_PROTOCOL_V2` |
| Worker v1 | everything else | - |
| Router v2 | `responseFormat` is present (only sent to Routers that declare `ROUTING_RESPONSE_SCHEMA_SENSITIVITY`) | - |
| Router v1 | everything else | - |

`DIRECT_PROTOCOL_V3` does not imply `DIRECT_PROTOCOL_V2`. If a Node has not declared the capability for the needed path, the Console refuses the request itself (`422`, e.g. `STRUCTURED_OUTPUT_NO_WORKER`, `TOOL_CALLING_NO_WORKER`) and does not call the Node. If a declared v2 / v3 path answers `404` or `405`, the Console treats it as "not served", refuses with `422` and does **not** retry on v1. A Node that serves v2 / v3 MUST NOT answer those statuses for them. **[PLANNED 1.0]** All three paths stay (no removal).

### 3.4 DIRECT streaming

**[CURRENT]**, defined:
- Request body `WorkerRequest`; each element is one `ChatStreamResponse` JSON object (§5.3).
- The stream ends when the HTTP response ends. There is **no in-band end marker and no in-band error object**. A failure before the stream starts is a non-2xx status; a failure after it started is an aborted response (the Console reports `WORKER_CONNECTION_FAILED`) or an undecodable element (`WORKER_RESPONSE_ERROR`).
- A Worker that reports a model error inside the content uses `finishReason: "ERROR"` on a chunk.
- Idle limit: the Console allows at most `stream-idle-timeout` (default 60 s) before the first chunk and between chunks, then cancels (`WORKER_REQUEST_TIMEOUT`). There is no total stream duration limit.
- Cancellation: the Console closes the HTTP request. There is no DIRECT stream cancel endpoint.

**Framing** (decided 2026-12-13): the Worker chooses the format; the Console sends `Accept: */*` and does not ask for one.

| `Content-Type` | Element framing | Status |
|---|---|---|
| `text/event-stream` | One `ChatStreamResponse` JSON object per SSE event, in the `data:` field (`data:{...}` + blank line). No event names, ids or a `[DONE]` sentinel. | **Standard.** New Workers SHOULD use this. |
| `application/x-ndjson` | One JSON object per line | Accepted for compatibility |
| `application/json` | One JSON array of objects, streamed | Accepted for compatibility |

**[CURRENT]** The Console reads all three the same way (covered by Console tests for each). The Java example Workers return `Flux<ChatStreamResponse>` without declaring a type, so Spring answers `*/*` with `application/json` (a streamed array). Checked 2026-12-13 against `worker-stream-example` over real HTTP (random port, mocked model service): `Content-Type: application/json`, `Transfer-Encoding: chunked`, each array element sent as soon as it is produced (the first element arrived ~2 s before a delayed second one), the array closed and the response ended after the chunk with `finishReason`; a Spring `WebClient` (`bodyToFlux`) read the elements one by one as they arrived. `worker-tool-example` has the same controller signature and was not run. That is a compatible format, not a defect: the examples are not being switched to SSE.

### 3.5 DIRECT invoke and errors

**[CURRENT]**
- Success: `200` with the response object. The Console waits at most `request-timeout` (default 60 s) or the request's remaining deadline, whichever is shorter.
- The Console does **not read error bodies from Workers**; it maps by status: `401`/`403` → `WORKER_AUTHENTICATION_FAILED`, any other non-2xx → `WORKER_RESPONSE_ERROR`; connection failures → `WORKER_CONNECTION_FAILED`. A Node SHOULD still return a `NodeError` body (§5.9) - the Java examples return `400` + `{"code":"MALFORMED_PAYLOAD",...}` for unreadable requests.
- **Routers**: a `422` with a JSON body is read for `code` and `message`. The codes `PRIVATE_DATA_NO_LOCAL_WORKER`, `SENSITIVE_DATA_NO_LOCAL_WORKER`, `INTERNAL_ONLY_NO_LOCAL_WORKER` and `SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER` are passed to the client as refusals; anything else becomes a Router error. Router timeout: the Router's configured `requestTimeoutMillis` (default 30 s), capped by the request deadline.
- **Request deadline** **[0.1.15 - unpublished]**: a Node that applies `timeoutMillis` (§5.3) over DIRECT answers an expired or used-up request with a non-2xx status - the Java Worker / Router examples use `504` - and no new error code. A Node error answer (non-2xx; OUTBOUND: `ERROR`, `CANCELLED` included) that the Console observes after the budget it sent for that call is classified as the Console's timeout; an error answer within the budget stays a Node error, whatever its code or status (the SDK also ends queued requests with `CANCELLED` on `disconnect()`) (`WORKER_REQUEST_TIMEOUT` / `ROUTER_REQUEST_TIMEOUT`, or `INFERENCE_DEADLINE_EXCEEDED` when the request deadline was the shorter limit), not as a Node error - Console.
- **Router cancel**: only for Routers that declare `DIRECT_ROUTE_CANCEL`. The Console then sends a fresh UUID in `X-Infra-Route-Call-Id` with every route call; if the call times out or the client goes away, it sends one `POST /api/v1/route/cancel` with the same header (2 s limit, result not awaited). A Node answers `400` for a missing / invalid header. The Java SDK answers `409` to a route call whose id is already running or already cancelled.

### 3.6 Status of a DIRECT call

**[0.1.15 - unpublished / Console 0.4.0]** The Console holds one capacity slot per Worker call. When its client leaves or a deadline passes, or when the Console process that sent a call is killed, the Console cannot know whether the Worker still runs it. A Worker that declares `DIRECT_WORKER_CALL_STATUS` can be asked:

- **On every invoke / stream call (v1 / v2 / v3)** to such a Worker the Console sends two headers: `X-Infra-Worker-Call-Id`, a new lower-case UUID per call, and `X-Infra-Worker-Call-Token`, a new random secret for this call only (Console: 32 random bytes, URL-safe Base64 without padding; a Worker accepts 32-128 characters of `A-Z a-z 0-9 _ -`). A call without valid headers is served as before and is not tracked. The Worker SHOULD keep only a hash of the token, and MUST NOT log it.
- **`GET /api/v1/calls/{callId}`** with `X-Infra-Api-Key` (§3.1) and `X-Infra-Worker-Call-Token` answers `200 {"status":"RUNNING" | "FINISHED" | "UNKNOWN", "declared": true | false}`; `declared` is optional and left out when there is nothing certain to say. `400`: malformed id, or the token header is missing or malformed (it is never accepted as a query parameter). `401`: wrong or missing API key. A reader MUST ignore unknown fields.

| `status` | Meaning |
|---|---|
| `RUNNING` | The call's handler still runs. |
| `FINISHED` | The handler has ended - returned, failed, or its response completed - and does not run again. Not proof that an external runtime stopped computing. |
| `UNKNOWN` | Everything else: never seen here, another token, forgotten (age, limit, Worker restart), or the end could not be observed. The answer does not say which. |

- **`declared`** says whether the handler told the SDK when its work ends (`WorkerCalls`):
  - `true`: it did. Only seen with `RUNNING`.
  - `false`, only with `UNKNOWN`: this very call - id and token verified - was cancelled or cut off here, and it is **certain** that its handler declared nothing. Nobody will ever see the end of its work.
  - missing: not known, or not relevant. A reader MUST NOT read a missing field as `false`. A Worker MUST NOT answer `false` while the handler may still declare something, nor for a call it does not know: never seen, another token, forgotten by age or limit, not tracked because of the running limit, or a restarted Worker.
- `UNKNOWN` is **not** an end. The Console releases a slot only if the slot still carries the token it asked with, and:
  - **while it runs itself** and the client left, a deadline passed or the connection broke after the call was sent: on `FINISHED`, and on `UNKNOWN` with `declared: false` (a handler that declares nothing keeps the behaviour of earlier versions: its slot is free when its client is gone). On everything else - `RUNNING`, any other `UNKNOWN`, `4xx` / `5xx`, no answer - it keeps the slot and asks again (after 50 ms, growing to 1 s; 5 s for a Worker that does not answer). `RUNNING` with `declared: true` extends the lease, counted from the time of the question, as often as it is confirmed - there is no upper limit while the work runs. Without such a confirmation nothing extends it, and the slot returns when the lease ends (default 5 minutes after it was last extended);
  - **for calls a previous Console left**: on `FINISHED` only; `RUNNING` with `declared: true` extends the lease as above; otherwise the slot returns when its lease ends.
- A Worker MUST NOT answer `FINISHED` merely because the caller disconnected or a cancel was asked for.
- The same call id again, while it is remembered as running or ended, is answered `409` without running the handler.
- It answers about one call whose id and token the caller already has. There is no list of calls, no cancel and no way to force a slot free.

The Java SDK tracks calls on Spring MVC and WebFlux once the application lists the capability in `infra.node.capabilities`; it is not on by default, because a Worker with its own controllers has to be sure that its handlers end when their work ends:

| Handler | Ended when |
|---|---|
| MVC, synchronous | it returns - also when the caller is long gone |
| MVC, asynchronous (reactive type, `DeferredResult`, `SseEmitter`) | the response completed. Timeout or a failed response: `UNKNOWN`, unless a returned reactive type declares its work as below |
| WebFlux stream | the stream completed or failed. Cancelled, or cut off because the caller disconnected: `UNKNOWN`, unless the handler declares with `WorkerCalls.endsOnCancel(...)` that a cancel ends its work, or runs that work in `WorkerCalls.blocking(...)` |
| WebFlux invoke | the response completed or failed. Cancelled: `UNKNOWN`, unless the blocking work runs in `WorkerCalls.blocking(...)` - then when that work has returned |

A cancelled reactive stream is only a request to stop: work that a handler started on a thread of its own, or a hot source, goes on, and the SDK cannot see it. (OUTBOUND differs: there the end of the subscription is the end of a stream, unless the handler declared work that goes on - §4.5.2.) An id that arrives here only after it was asked about is answered `UNKNOWN` at that moment.

Limits: 8,192 running calls (beyond that a call is served untracked), 1,024 ended calls for 10 minutes, plus up to 8,192 ended calls that were asked about or cancelled (ordinary completions do not push those out), in memory only. Routers hold no slot and are not asked; a `DIRECT_ROUTE_CANCEL` id (§3.5) is unrelated.

## 4. OUTBOUND (WebSocket)

### 4.1 Registration (once)

`POST {console}/api/v1/nodes/register` with `NodeRegistrationRequest` (§5.10) → `200` `NodeRegistrationResponse` (`Cache-Control: no-store`). Errors: `400` (missing / too long `name`, missing `nodeType`, `REGISTRATION_NODE_TYPE_MISMATCH`), `401 REGISTRATION_TOKEN_INVALID`, `429` (rate limited), `503` (Console 0.4.0: `CONSOLE_DATABASE_UNAVAILABLE`, its database cannot be reached; earlier `500`. After a `500`, or when no answer arrives, the Node may have been registered - look in the Console before you register again). The registration token is single-purpose and issued by an operator in the Console. Store `nodeId` and `credential`; reconnecting never registers again. The Java SDK does not call this endpoint - an operator or the Node's own tooling does.

### 4.2 Connection

`GET {console}/ws/v1/nodes/connect` (`ws://` / `wss://`, the Console's base URL with its path dropped by the Java SDK), with headers:

```
X-Infra-Node-Id: 00000000-0000-4000-8000-000000000001
X-Infra-Node-Credential: example-credential-not-real
```

**[0.1.15 - unpublished]** The Java SDK also sends `X-Infra-Node-Sdk-Version: 0.1.15` (optional, diagnostic only - added 2026-12-16 as the only change to the frozen content: one optional header, no message, field or capability change). A Node MAY send it (at most 64 characters of `0-9 A-Z a-z . + -`) or leave it out. The Console (0.4.0) only writes a valid value into its connection log; a missing or invalid value is ignored, and it never affects authentication, authorization, routing or whether the connection is accepted. Older Consoles ignore it.

**[0.1.15 - unpublished]** A Worker or Router built on the Java SDK also offers `Sec-WebSocket-Protocol: inframesh.request-ended.v2, inframesh.request-ended.v1` (optional, §4.5.1, §4.5.2), and gives up a handshake that gets no answer within `response-timeout` (default 30 s, then the normal backoff); up to `0.1.14` such a handshake waited forever and the Node never came back until it was restarted.

The credential is never sent in a query parameter or inside messages. Handshake results: `101` connected; `401` unknown node, wrong / revoked / expired credential, or the Node is not registered as OUTBOUND; `429` + `Retry-After` (rate limited); `503` (this Console is not the active instance, or its rate-limit store or database is unavailable).

One connection per Node: a new connection for the same Node **replaces** the previous one (the Console closes the old one with `4000`, and requests still waiting on the old connection fail).

### 4.3 Message types

Every message, in both directions, is one WebSocket **text** message holding one JSON `NodeEnvelope` (§4.4). Binary messages are not used.

| `type` | Direction | `requestId` | `payload` | Notes |
|---|---|---|---|---|
| `HEARTBEAT` | Node → Console | `null`; a running stream (§4.5.2) | `{}` | Liveness (§4.6) |
| `HEALTH` | Node → Console | `null` | `NodeHealthResponse` | Status, runtime and capabilities (§4.6, §6) |
| `HEALTH_ACK` | Console → Node | `null` | `null` | HEALTH accepted |
| `REQUEST` | Console → Node | set | `WorkerRequest` (Worker) / `RoutingRequest` (Router) | Non-streaming |
| `RESPONSE` | Node → Console | same as REQUEST | `ChatResponse` / `RoutingResponse` | Ends the request |
| `ERROR` | Node → Console | same as REQUEST | `NodeError` | Ends the request |
| `ERROR` | Console → Node | `null` | `NodeError` (older Consoles: `{"message": ...}` without `code`) | HEALTH rejected (see §4.9) |
| `STREAM_REQUEST` | Console → Node | set | `WorkerRequest` | Workers only |
| `STREAM_CHUNK` | Node → Console | same | `{"sequence": n, "data": ChatStreamResponse}` | `sequence` starts at 0 and increases by 1 |
| `STREAM_COMPLETE` | Node → Console | same | `{"chunkCount": n}` | `n` = number of chunks sent; ends the stream |
| `STREAM_ERROR` | Node → Console | same | `NodeError` | Ends the stream |
| `CANCEL` | Console → Node | the request to stop | `null` | §4.7 |
| `REQUEST_ENDED` | Node → Console | `null` | `{"requests":[{"requestId": ..., "outcome": ...}]}` | Requests of an earlier connection, or marked streams, are over; only where the subprotocol was selected (§4.5.1, §4.5.2) |
| `REQUEST_ENDED_ACK` | Console → Node | `null` | `{"requestIds":[...]}` | Their slots are settled (§4.5.1) |
| `REQUEST_STATUS` | Console → Node | `null` | `{"requestIds":[...]}` | Do these still run? Only to a Node that declared the capability (§4.5.3) |
| `REQUEST_STATUS_REPORT` | Node → Console | `null` | `{"queryId": ..., "requests":[{"requestId": ..., "status": ..., "declared": ...}]}` | The answer (§4.5.3) |
| `CONNECT`, `CONNECT_ACK`, `HEARTBEAT_ACK` | - | - | - | **Defined in the Java enum but never sent by anyone.** Treat as reserved; do not send them. |

There is no Router streaming: a Router only ever receives `REQUEST`.

### 4.4 Envelope

| Field | Type | Required | Meaning |
|---|---|---|---|
| `messageId` | string (UUID) | yes (sender generates) | Identifies this message, for tracing only. Receivers do not use it. |
| `type` | string (§4.3) | **yes** | Message type. |
| `nodeId` | string (UUID) | **yes** | The Node's id - the sender's own id when the Node sends, the target Node's id when the Console sends. The Console **drops** any message whose `nodeId` is missing or differs from the id authenticated at the handshake. |
| `timestamp` | string (ISO-8601 UTC instant) | yes (informational) | Send time. Not used for any decision. |
| `requestId` | string or `null` | for request-scoped types | Correlates REQUEST / STREAM_REQUEST with their replies and with CANCEL. Chosen by the Console (a UUID); a Node MUST echo it unchanged. |
| `payload` | object or `null` | per type (§4.3) | Message body. |

The Java implementations write every field, including `null` ones.

Example (Console → Worker):

```json
{"messageId":"11111111-1111-4111-8111-111111111111","type":"REQUEST","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":"22222222-2222-4222-8222-222222222222","payload":{"sessionId":null,"messages":[{"role":"USER","content":"Hello","toolCalls":[],"toolCallId":null}],"options":null,"tools":[],"toolChoice":null,"privateData":false,"teamUuid":null,"memberUuid":null,"responseFormat":null}}
```

Replies (Worker → Console):

```json
{"messageId":"33333333-3333-4333-8333-333333333333","type":"RESPONSE","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":"22222222-2222-4222-8222-222222222222","payload":{"message":"Hi","toolCalls":[],"finishReason":null,"usage":null}}
{"messageId":"44444444-4444-4444-8444-444444444444","type":"ERROR","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":"22222222-2222-4222-8222-222222222222","payload":{"code":"REQUEST_FAILED","message":"model not loaded"}}
```

Streaming (Worker → Console):

```json
{"messageId":"55555555-5555-4555-8555-555555555555","type":"STREAM_CHUNK","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":"66666666-6666-4666-8666-666666666666","payload":{"sequence":0,"data":{"content":"Hel","toolCallDeltas":[],"finishReason":null,"usage":null}}}
{"messageId":"77777777-7777-4777-8777-777777777777","type":"STREAM_COMPLETE","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":"66666666-6666-4666-8666-666666666666","payload":{"chunkCount":2}}
```

Heartbeat and cancel:

```json
{"messageId":"99999999-9999-4999-8999-999999999999","type":"HEARTBEAT","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":null,"payload":{}}
{"messageId":"88888888-8888-4888-8888-888888888888","type":"CANCEL","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-13T09:00:00.123Z","requestId":"22222222-2222-4222-8222-222222222222","payload":null}
```

### 4.5 Request lifecycle

- **Non-streaming**: Console sends `REQUEST`; the Node answers with exactly one `RESPONSE` or `ERROR` carrying the same `requestId`. The Console waits at most `request-timeout` (default 60 s) or the request deadline; on expiry it answers its client (`WORKER_REQUEST_TIMEOUT` or a deadline error), sends `CANCEL` once, and ignores a late reply.
- **Streaming (Workers)**: Console sends `STREAM_REQUEST`; the Node sends `STREAM_CHUNK` messages with `sequence` 0, 1, 2, … and ends with exactly one `STREAM_COMPLETE` (with `chunkCount` equal to the number of chunks) or `STREAM_ERROR`. The Console rejects the stream (error + `CANCEL`) if a `sequence` is skipped, repeated or out of order, or `chunkCount` does not match. The idle limit is as in DIRECT (§3.4).
- A Node SHOULD ignore a duplicate `REQUEST` / `STREAM_REQUEST` for a `requestId` that is already running (the Java SDK logs and ignores it).
- Replies for an unknown or already-finished `requestId` are ignored by the Console. **[CURRENT - Console 0.4.0]** So are replies (`RESPONSE`, `ERROR`, `STREAM_CHUNK`, `STREAM_COMPLETE`, `STREAM_ERROR`) that do not arrive on the connection the request was sent on - another node, or another (older / newer) connection of the same node: a request is only ended by its own connection, and it keeps waiting for that reply. A reconnect does not take over the requests of the previous connection (they already failed when it closed). §4.5.1 reports only that they ended, never a result.

#### 4.5.1 Reporting ended requests after a reconnect

**[0.1.15 - unpublished / Console 0.4.0]** The Console holds one capacity slot per Worker request. When the connection is lost - above all when the Console process that sent the request is killed - only the Worker knows when that request is over. After it has reconnected, a Worker MAY tell the current Console so:

```json
{"messageId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","type":"REQUEST_ENDED","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-23T04:00:00.123Z","requestId":null,"payload":{"requests":[{"requestId":"22222222-2222-4222-8222-222222222222","outcome":"COMPLETED"}]}}
```

and the Console answers, on the same connection:

```json
{"messageId":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","type":"REQUEST_ENDED_ACK","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-23T04:00:00.456Z","requestId":null,"payload":{"requestIds":["22222222-2222-4222-8222-222222222222"]}}
```

- **Both sides must support it.** The Node offers the WebSocket subprotocol `inframesh.request-ended.v1` in the handshake (`Sec-WebSocket-Protocol`); a Console that understands the two messages selects it. A Node MUST NOT send `REQUEST_ENDED` on a connection where it was not selected. A Console that does not know it (up to 0.3.x) selects nothing and the connection works as before; a Node that does not offer it never sees an acknowledgement. Nothing else is negotiated this way.
- **Meaning**: these requests arrived on an **earlier** connection of this Node and no longer run here. `outcome` says how the handler ended - `COMPLETED` (returned a result, or the stream completed), `FAILED` or `CANCELLED` - for logs only; an unknown value is read as "no outcome". It carries no result, prompt or error text, and the original `RESPONSE`, `ERROR` or stream messages MUST NOT be sent on the new connection.
- **When**: only once the work is really over - the handler call has returned or never started, or the stream's subscription was cancelled and no declared work (§4.5.2) is left - never merely because the connection was lost or a stop was asked for. It is about the handler, not proof that an external runtime stopped computing.
- **Scope**: Worker requests (`REQUEST`, `STREAM_REQUEST`) only. A Router's requests hold no slot and are not reported.
- **Size**: at most 256 requests per message; more go into further messages.
- **Console**: releases exactly the slot of each `requestId` on the Worker authenticated by this connection, if it still exists. A report on a connection that is no longer the Node's current one, or to a Console that is not the active instance, is ignored and not acknowledged.
- **Acknowledgement**: `REQUEST_ENDED_ACK` means "none of these holds a slot of this Node any more", and is sent only after the capacity store has answered. It does **not** say whether a slot had existed: an unknown, expired, already released or foreign `requestId` is acknowledged the same way. While the store fails, the Console retries and stays silent; if it gives up, it never acknowledges. It may split or merge the ids of several reports.
- **Repeating is allowed** and harmless. Until it is acknowledged, a Node SHOULD keep a report and send it again after the next reconnect; receiving, a Pong or a successful send prove nothing about the slot.
- **`requestId`**: Console 0.4.0 uses the id of the capacity slot as the `requestId` of a Worker request - a new UUID per request, as before. A Node MUST still treat it as opaque.
- **Fallback**: if nothing is reported (a Java SDK up to `0.1.14`, a Console before 0.4.0, a restarted Worker process, an entry dropped by the limits below), the slot returns when the Console's own lease or grace period ends (default 5 minutes).

The Java SDK keeps, in memory and per connection object, the `requestId`, the outcome, the end time and the connection it arrived on - no prompt, result, error text or credential. An entry leaves when it is acknowledged; without an acknowledgement it is kept for at most 10 minutes, and at most 1,024 of them. When that is full, requests of the live connection (whose own final message normally releases the slot) are given up first, then the oldest.

#### 4.5.2 Streams that outlive a cancel

**[0.1.15 - unpublished / Console 0.4.0]** After a `CANCEL` a stream sends nothing more, so the Console frees its slot as soon as its client is gone - although the handler may still be working. Under the subprotocol `inframesh.request-ended.v2` a Node can say which streams that is wrong for. There is no new message and no new field:

1. While the stream runs, the Node sends one `HEARTBEAT` whose `requestId` is the stream's id: **the mark**. It means "if you cancel this stream, I will tell you when its work is over".
2. If the stream ends normally (`STREAM_COMPLETE`, `STREAM_ERROR`), nothing else happens: that message frees the slot, as before.
3. If it is cancelled, the Node sends `REQUEST_ENDED` (§4.5.1) for it **on the same connection** once its work is over, and the Console frees the slot then. If the connection is lost in between, the report follows after the reconnect, as in §4.5.1.
4. **Every cancelled stream is answered**, marked or not, because a `CANCEL` can cross a mark on the way: with `REQUEST_ENDED` once nothing declared is left - at once for a stream that declared nothing or that had not started - or with a mark first, if the handler call has not returned its stream yet and may still declare something. A stream whose own `STREAM_COMPLETE` / `STREAM_ERROR` crossed the `CANCEL` has ended with that message.

- **Negotiation**: the Node offers `inframesh.request-ended.v2, inframesh.request-ended.v1`; the Console selects one. v2 includes everything of v1. Where v1 or nothing was selected a Node MUST NOT send a mark, and streams behave as before.
- **The slot is held until the answer.** A missing answer does not mean that the work is over, so the Console keeps the slot of a cancelled stream, marked or not, until rule 4 is satisfied: a mark keeps the same slot, `REQUEST_ENDED` frees it, however late they arrive and also after a reconnect. For a stream that declared nothing this is normally one round trip. A Node that offers v2 therefore MUST answer every cancelled stream; one that cannot offers v1 only. A mark for an unknown stream, or one of another Node, is only a heartbeat. Where v1 or nothing was selected the slot is free when the client leaves.
- **The client is never kept waiting**: only the slot is held. Without a report it returns after the Console's grace period (default 300 s), counted again from every confirmation that the work still runs (§4.5.3). That includes every stream, marked or not, of a Worker process that was killed. A Node should mark only streams whose end it will know.
- **Non-streaming requests need no mark**: their final `RESPONSE` or `ERROR` is the report. After a `CANCEL` it MUST NOT be sent before the work is over (§4.7).

The Java SDK marks a stream when its handler uses `WorkerCalls.blocking(...)` or `WorkerCalls.endsOnCancel(...)`. When it is stopped normally, it cancels what runs and waits up to 1 second to report the ends (`REQUEST_ENDED`, for invokes too, wherever §4.5.1 is enabled) before it closes the connection.

#### 4.5.3 Asking whether requests still run

**[0.1.15 - unpublished / Console 0.4.0]** After its client has gone, a request can run longer than the lease of its slot (default 300 s). A report (§4.5.1, §4.5.2) says that work has ended; its absence says nothing. The Console may therefore ask, on the Node's current connection:

```json
{"messageId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","type":"REQUEST_STATUS","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-27T04:00:00.123Z","requestId":null,"payload":{"requestIds":["22222222-2222-4222-8222-222222222222"]}}
```

and the Node answers on the same connection:

```json
{"messageId":"dddddddd-dddd-4ddd-8ddd-dddddddddddd","type":"REQUEST_STATUS_REPORT","nodeId":"00000000-0000-4000-8000-000000000001","timestamp":"2026-12-27T04:00:00.125Z","requestId":null,"payload":{"queryId":"cccccccc-cccc-4ccc-8ccc-cccccccccccc","requests":[{"requestId":"22222222-2222-4222-8222-222222222222","status":"RUNNING","declared":true}]}}
```

- **Both sides must support it.** The Console sends `REQUEST_STATUS` only on a connection whose Health lists the capability `OUTBOUND_WORKER_REQUEST_STATUS` (§6.1). A Node that does not declare it is never asked and its slots end as before. A Console that does not know the capability ignores it (§6.1) and never asks; a Node MUST NOT send `REQUEST_STATUS_REPORT` unasked. This does not depend on the WebSocket subprotocol and changes nothing in §4.5.1 and §4.5.2: a Node still sends `REQUEST_ENDED` when work ends.
- **`status`** has the meaning of §3.6, for each `requestId`, at the moment the question is read:
  - `RUNNING`: this process took the request and its work is not over. A `CANCEL`, a lost connection or a stop request does not change that. `declared: true` is added only when the handler described its work (`WorkerCalls`), so that the Node will see its end; it is left out otherwise.
  - `FINISHED`: over - exactly what `REQUEST_ENDED` would say, no more. Never because a cancel was received.
  - `UNKNOWN`: everything else - never seen here, forgotten, or an earlier process. It never means "over". A reader treats an unknown value the same way.
- **`queryId`** is the `messageId` of the question. The Console uses only the answer to its latest question about that Node, only for the ids it asked about, and only within a short time after asking (10 s with the default settings): a late or repeated answer has no effect.
- **What the Console does**: `RUNNING` with `declared: true` extends the lease of that slot, counted from the time of the question. `RUNNING` without it (the handler call has not returned) extends it only until the Console's fixed limit for a request whose client has gone (default 300 s), as before. `FINISHED` releases it like `REQUEST_ENDED` (no acknowledgement is sent). Anything else, or no answer, changes nothing: the lease ends by itself. A slot that is already gone is never created again. The total number of running requests in Health (§5.7) is never used for this.
- **Load**: the Console asks only while it holds slots of requests whose client has gone, one round per Node every 30 s by default, at most 256 ids per message. A Node MAY ignore ids beyond 256, and SHOULD answer without blocking and without a thread per request.

The Java SDK declares the capability by itself when it serves inference (`WorkerRequest` handlers) over OUTBOUND, and answers from the requests it already tracks; there is nothing to configure.

### 4.6 Liveness and health

| Signal | Who | Java SDK default | Console rule |
|---|---|---|---|
| `HEARTBEAT` message | Node | every 10 s | Connection closed with `4001` if no `HEARTBEAT` **message** arrives for `heartbeat-timeout` (default 30 s). WebSocket ping / pong frames do **not** count. |
| `HEALTH` message | Node | at connect, then every 30 s | Runtime shown offline (connection kept) if no accepted HEALTH for `health-timeout` (default 90 s). Capabilities are empty until the first accepted HEALTH on a connection, so format / tool requests are refused until then. |

The Java SDK also sends WebSocket pings and reconnects if it receives nothing at all for 30 s.

**[CURRENT]** `HEALTH` / `HEALTH_ACK` contract (no message change - Console 0.4.0 applies HEALTH off the connection's receive path):
- A `HEALTH` is a full snapshot of the Node's state (status, runtime, capabilities). A newer one replaces an older one completely; nothing is lost when an older one is skipped.
- `HEALTH_ACK` (`requestId: null`) means "a HEALTH from this connection was accepted"; it does not identify which one. A Node MUST NOT expect one `HEALTH_ACK` per `HEALTH`.
- A Console MAY replace a `HEALTH` that is still waiting to be applied with a newer one from the same Node, and MAY drop a `HEALTH` when it cannot apply it (its processing queue is full, the connection was closed or replaced, or it is not the active instance). A replaced or dropped `HEALTH` gets no `HEALTH_ACK` and no `ERROR`; the Node's next `HEALTH` is applied as usual, and the `health-timeout` above still applies.
- An applied `HEALTH` gets its `HEALTH_ACK` after it was applied (as before). A `HEALTH` rejected because the Node is unknown or applying it failed gets the `ERROR` of §4.9 after the attempt. Both may arrive after later messages on the same connection (for example a reply to a `REQUEST`); a malformed `HEALTH` is still answered at once.
- Older Consoles applied each `HEALTH` before reading the next message and acknowledged every accepted one; both behaviours fit this contract. The Java SDK does not act on `HEALTH_ACK`.

### 4.7 CANCEL

**[CURRENT]** The Console sends `CANCEL` (once) when it stops waiting: timeout, deadline, client cancellation of a stream, or a broken stream sequence. A Node SHOULD stop the work. `CANCEL` is idempotent and a `CANCEL` for an unknown or finished `requestId` MUST be ignored. Replies after `CANCEL`:
- non-streaming: the Java SDK answers `ERROR` with code `CANCELLED` once the handler, and the work it declared (§4.5.2), has actually stopped; the Console uses that only to know the Worker finished;
- streaming: the Java SDK sends nothing further, except the answer of §4.5.2 where `inframesh.request-ended.v2` was selected.

### 4.8 Closing and reconnecting

| Close code | Sent by | Meaning |
|---|---|---|
| `1000` / `1001` | either | Normal close / going away |
| `1009` | Console | A message from the Node exceeded the Console's receive limit (§4.10) |
| `1011` | Console | Unexpected server error while handling a message |
| `4000` | Console | Replaced by a newer connection of the same Node |
| `4001` | Console | Heartbeat timeout |
| `4002` | Console | Credential revoked - also sent when the node itself is deleted (Console 0.4.0; the deletion removes its credentials) |
| `4003` | Console | Credential expired |
| `4004` | Console | This Console is not (or no longer) the active instance - reconnect, a load balancer may route to the active one |

When a connection closes, every request still waiting on it fails on the Console (`WORKER_CONNECTION_FAILED`); streams are not retried. The Console keeps the Worker's capacity for a non-streaming request whose reply never arrived, and for a marked stream (§4.5.2), until the Worker reports the end (a late `RESPONSE` / `ERROR`, or the report of §4.5.1 after a reconnect) or a grace period without a confirmation that it still runs (§4.5.3) expires (Console-internal policy, default 300 s).

**[CURRENT, up to 0.1.14]** The Java SDK reconnects after any close, with random backoff between 1 s and min(1 s × 2ⁿ, 30 s), resetting after a successful connect. It does not distinguish close codes (it also retries after `401` / `4002` / `4003`).

**[0.1.15 - unpublished]** The Java SDK distinguishes the signal (client behaviour only - no message or code changes): `4002` / `4003` / handshake `401` retry only after a long delay (default 5 min + 0-10% jitter); `4000` stops reconnecting (another process holds the Node identity); handshake `429` waits at least a valid `Retry-After` (seconds or HTTP date, capped at the long delay, never below the backoff); `4004`, handshake `503` and everything else keep the backoff. Only the current connection's close counts - a late close of an older connection is ignored. The first reconnect after a loss is jittered too: random between `initial-delay` and min(2 × `initial-delay`, `max-delay`) - 1-2 s with the defaults - instead of exactly 1 s; later attempts keep the backoff above.

### 4.9 Errors sent by the Console

**[CURRENT]** The Console answers a rejected `HEALTH` with `ERROR`, `requestId: null` and a `NodeError` payload: `MALFORMED_PAYLOAD` for an unreadable payload (including a missing `status`), `REQUEST_FAILED` for an unknown Node or a failure applying it - Console (S3a). Older Consoles sent `{"message": "..."}` without a `code`, so Nodes MUST accept a missing `code`. The Java SDK `0.1.14` only logs this `ERROR` at debug level; `0.1.15` logs it as a WARN with the code and message (control characters removed, length capped), once per rejected message.

### 4.10 Message size

**[CURRENT]**
- The Console accepts messages from a Node up to **16 MiB** each by default, counted as the **UTF-8 byte length of the whole JSON message** (all WebSocket fragments together). Fragmented (partial) messages are supported. The limit is a Console setting (`inframesh.node.outbound.max-text-message-size`, environment `NODE_OUTBOUND_MAX_TEXT_MESSAGE_SIZE`), so a given Console may use a different value. A larger message makes the Console close the connection with `1009`; requests on it fail as in §4.8.
- This is a limit of the Console's receiver, **not a protocol-wide limit**: the Java SDK sends and receives without a size limit, and the Console sends requests to Nodes without a size limit (the Console's own inference API accepts request bodies up to 10 MB by default).
- Before Console versions with this change, the effective Console limit was 8,192 characters (a servlet-container default) and larger replies broke the connection.

## 5. Common data format

### 5.1 Encoding rules

- JSON, UTF-8. Field names are exactly as listed (camelCase). The Java implementations always write every field, including `null` ones; a receiver MUST NOT require that.
- Enum values are their upper-case names as strings (e.g. `"USER"`). Senders MUST send the names. **Receivers read names only**: a JSON number, a numeric string (`"1"`, `"-1"`), a negative or an out-of-range number is rejected - the Console (`400`), the Java SDK `0.1.15`+ (`MismatchedInputException` - the message fails as for any unreadable payload, also on fields that read unknown names as `null`: a number is never read as `null` or as a value) and the Python example Router (`400`). The Java SDK `0.1.14` and the first `0.1.15` builds before this change (Jackson default) read a number - or a numeric string - that is the position of a known value as that value (e.g. `dataRoutingPolicy: 1` = `INTERNAL_ONLY`); positions were never part of the contract. Rejecting them in `0.1.15` is a wire input compatibility change (§8) for senders that relied on it. An unknown value never becomes a more permissive one.
- UUIDs are canonical strings. Instants are ISO-8601 UTC strings. Decimal metrics are JSON numbers.
- **[CURRENT] Receivers ignore unknown fields** (both Java implementations; the Python example uses `extra="ignore"`). A Node MUST do the same.
- A missing field is read as `null`. Lists that are `null` or missing are read as empty lists where noted below.
- **Booleans `privateData` (in `WorkerRequest` and `RoutingHints`) and `strict` (in `JsonSchema`)**: `null`, missing and `false` all mean `false`. The Java implementations write `false` when the value is unset.
- The only fields that MUST be present as numbers are `sequence` and `chunkCount` (§4.3); both are non-negative integers.

### 5.2 Messages and tools

`ChatMessage`

| Field | Type | Notes |
|---|---|---|
| `role` | `SYSTEM` \| `USER` \| `ASSISTANT` \| `TOOL` | required |
| `content` | string \| null | text; `null` for an assistant turn that only calls tools |
| `toolCalls` | `ToolCall[]` | assistant tool calls; `[]` when none |
| `toolCallId` | string \| null | on a `TOOL` message: the call it answers |

`ToolCall` = `{"id": string, "name": string, "arguments": <any JSON value>}`. `ToolDefinition` = `{"name": string, "description": string|null, "parameters": <JSON Schema object>}`. `ToolChoice` = `{"mode": "AUTO"|"NONE"|"REQUIRED"|"TOOL", "toolName": string|null}` (`toolName` only with `TOOL`). `ChatOptions` = `{"temperature": number|null, "maxTokens": integer|null, "topP": number|null}`. `Usage` = `{"promptTokens", "completionTokens", "totalTokens"}` (integers or `null`).

```json
{"role":"ASSISTANT","content":null,"toolCalls":[{"id":"call_1","name":"get_weather","arguments":{"city":"Seoul"}}],"toolCallId":null}
{"role":"TOOL","content":"{\"temp\":3}","toolCalls":[],"toolCallId":"call_1"}
```

### 5.3 Worker request and responses

`WorkerRequest`

| Field | Type | Notes |
|---|---|---|
| `sessionId` | string \| null | Conversation id chosen by the Console. Session affinity is the Console's job, not the Node's. |
| `messages` | `ChatMessage[]` | the conversation |
| `options` | `ChatOptions` \| null | |
| `tools` | `ToolDefinition[]` | `[]` when none |
| `toolChoice` | `ToolChoice` \| null | `null` = automatic |
| `privateData` | boolean | see §5.1; `true` = the request must stay on local execution |
| `teamUuid`, `memberUuid` | string (UUID) \| null | Who the request is for, taken from the client's authentication by the Console. **Not credentials** - never use them to authenticate or authorize anything. |
| `responseFormat` | `ResponseFormat` \| null | §5.4 |
| `timeoutMillis` | integer \| null | **[0.1.15 - unpublished]** Remaining time budget of the whole client request in milliseconds, computed by the Console right before sending; `null` / missing = unknown (older Console, or a streaming request). Positive = the most the Node should spend; `0` or negative = already expired, do not run. Not a clock time (no clock-skew dependence); does not include the network transfer time. The Console's own deadline remains the final limit. Receivers that do not know the field ignore it. |

There is no "stream" flag: streaming is chosen by the path (DIRECT) or message type (OUTBOUND).

`ChatResponse` = `{"message": string|null, "toolCalls": ToolCall[], "finishReason": FinishReason|null, "usage": Usage|null}`.
`ChatStreamResponse` = `{"content": string|null, "toolCallDeltas": ToolCallDelta[], "finishReason": FinishReason|null, "usage": Usage|null}`; `ToolCallDelta` = `{"index": integer, "id": string|null, "name": string|null, "argumentsDelta": string|null}` (argument text fragments to concatenate per `index`).
`FinishReason`: `STOP`, `TOOL_CALLS`, `LENGTH`, `CONTENT_FILTER`, `ERROR` (`ERROR` = the Worker reports that the model run failed).

```json
{"sessionId":"sess-1","messages":[{"role":"USER","content":"Weather?","toolCalls":[],"toolCallId":null}],"options":{"temperature":0.2,"maxTokens":256,"topP":null},"tools":[{"name":"get_weather","description":"Get weather","parameters":{"type":"object"}}],"toolChoice":{"mode":"AUTO","toolName":null},"privateData":false,"teamUuid":"00000000-0000-4000-8000-0000000000aa","memberUuid":"00000000-0000-4000-8000-0000000000bb","responseFormat":null}
{"message":"Hi there","toolCalls":[],"finishReason":"STOP","usage":{"promptTokens":10,"completionTokens":3,"totalTokens":13}}
{"content":null,"toolCallDeltas":[{"index":0,"id":"call_1","name":"get_weather","argumentsDelta":"{\"city\":"}],"finishReason":null,"usage":null}
```

### 5.4 Structured output

`ResponseFormat` = `{"type": "TEXT"|"JSON_OBJECT"|"JSON_SCHEMA", "jsonSchema": JsonSchema|null}`; `JsonSchema` = `{"name": string, "description": string|null, "schema": <JSON Schema>, "strict": boolean}` (required with `JSON_SCHEMA`).

```json
{"type":"JSON_SCHEMA","jsonSchema":{"name":"answer","description":null,"schema":{"type":"object","properties":{"answer":{"type":"string"}}},"strict":true}}
```

A Worker MUST refuse a format it cannot honour rather than ignore it (DIRECT: an error status; OUTBOUND: `ERROR` with `UNSUPPORTED_RESPONSE_FORMAT`). The Console only sends a format to Workers that declared the matching capability (§6.1).

### 5.5 Routing request

`RoutingRequest` = `{sessionId, messages, options, routing: RoutingHints|null, tools, toolChoice, workers: WorkerCandidate[], teamUuid, memberUuid, dataRoutingPolicy, responseFormat, timeoutMillis}` - the first fields have the same meaning as in `WorkerRequest`.

| Field | Notes |
|---|---|
| `routing` | `RoutingHints` = `{preferredModel, requiredProvider, requiredCapabilities: string[], gpuRequired, minimumVramBytes, privateData}`. **[CURRENT]** The Console fills `preferredModel`, `requiredProvider` and `privateData`; the others are always `null` / `[]`. |
| `workers` | The candidates the Router may choose from (§5.6). Only these. |
| `dataRoutingPolicy` | `AUTO` \| `INTERNAL_ONLY` \| `EXTERNAL_ALLOWED` (team setting; missing = `AUTO`). A Router MUST NOT pick a Worker the policy forbids; it refuses instead (§3.5). |
| `responseFormat` | Only sent to Routers that declare `ROUTING_RESPONSE_SCHEMA_SENSITIVITY`; otherwise `null`. |
| `timeoutMillis` | **[0.1.15 - unpublished]** As in `WorkerRequest` (§5.3): the Router should decide within it. |

`RoutingResponse` = `{"workerId": integer}`. The Console checks the answer: `null` / missing `workerId` → Router error; a `workerId` not in `workers`, or a non-local Worker for a `privateData` request → the request fails (`WORKER_NOT_AVAILABLE`). The Console then sends the request to that Worker itself; there is no fallback to another Router or strategy.

### 5.6 WorkerCandidate

All fields except `workerId` MAY be `null`. A Router MUST NOT treat a missing metric as `0` or as "idle".

| Field | Type | Meaning |
|---|---|---|
| `workerId` | integer | The id to return in `RoutingResponse`. |
| `nodeId` | string (UUID) \| null | The Worker's Node id. |
| `name`, `description` | string \| null | |
| `models` | `ModelInfo[]` | `{provider, modelName, executionLocation: "LOCAL"|"EXTERNAL"|null}`. A `null` location is unknown and MUST be treated as not local (unsafe for private data). |
| `provider`, `framework`, `frameworkVersion` | string \| null | |
| `currentRequestCount` | integer \| null | Requests the Console has assigned to the Worker and not finished, read from the Console's capacity store at routing time. `0` is a real observed value; `null` = could not be read. |
| `queueSize` | integer \| null | **Not supported - always `null`.** |
| `averageLatency` | number \| null | Milliseconds. Mean time from the Console calling the Worker to the full response, over successful **non-streaming** requests in the last ~60 s (50-60 s window). The same value is sent for streaming requests. `null` = no such request in the window. |
| `throughput` | number \| null | Successful requests (non-streaming and streaming) per second over the same window. Not tokens per second. `null` = no request ended in the window, or the Console has observed the Worker for less than the window. |
| `errorCount` | integer \| null | Failures caused by the Worker in the window (connection / response error, Worker timeout, a Worker-reported error). Not a lifetime total; client cancellations, deadline overruns, capacity rejections and Router errors are not counted. `null` = no request ended in the window. |
| `cpu`, `memory`, `gpu`, `vram` | string \| null | Descriptions from the Worker's last health report. |
| `cpuUsage`, `memoryUsage`, `gpuUsage`, `vramUsage` | number \| null | Percent, from the last health report. |

There is no capability or concurrency field. The metrics are observations by one Console, not guarantees.

```json
{"workerId":7,"name":"worker-a","description":null,"models":[{"provider":"ollama","modelName":"llama3","executionLocation":"LOCAL"}],"provider":"ollama","framework":"ollama","frameworkVersion":"0.5.0","currentRequestCount":0,"queueSize":null,"averageLatency":812.5,"throughput":0.4,"errorCount":0,"cpu":null,"cpuUsage":null,"memory":null,"memoryUsage":null,"gpu":null,"gpuUsage":null,"vram":null,"vramUsage":null,"nodeId":"00000000-0000-4000-8000-000000000001"}
```

### 5.7 Health

`NodeHealthResponse`

| Field | Type | Notes |
|---|---|---|
| `status` | `UP` \| `DOWN` | Nodes MUST send it. A report without a known value never counts as `UP` (see §7) |
| `system` | object \| null | `{cpu: {name, usage}, memory: {total, used, available}, gpus: [{index, name, usage, totalMemory, usedMemory, availableMemory}]}` (bytes / percent) |
| `runtime` | object \| null | `{activeRequests: integer|null}` - inference calls running on the Node now (not a queue). Informational. |
| `capabilities` | string[] \| null | §6.1 |
| `capabilityRevision` | integer \| null | §6.2 |

```json
{"status":"UP","system":null,"runtime":{"activeRequests":1},"capabilities":["TOOL_CALLING","DIRECT_PROTOCOL_V3"],"capabilityRevision":2}
```

### 5.8 Registration

```json
{"registrationToken":"example-registration-token","name":"worker-a","nodeType":"WORKER"}
{"nodeId":"00000000-0000-4000-8000-000000000001","credential":"example-credential-not-real"}
```

`nodeType` is `WORKER` or `ROUTER` and must match the token.

### 5.9 NodeError

`{"code": string, "message": string|null}`. `code` is an open string set; receivers MUST handle codes they do not know as a generic failure.

| Code | Used when |
|---|---|
| `MALFORMED_PAYLOAD` | The request could not be read (including an unknown enum value in it). |
| `UNSUPPORTED_REQUEST` | The Node has no handler for this request type. |
| `REQUEST_FAILED` | Any other failure. |
| `CANCELLED` | The request was cancelled (§4.7). |
| `UNSUPPORTED_RESPONSE_FORMAT`, `UNSUPPORTED_TOOL_CALLING`, `UNSUPPORTED_TOOL_CHOICE` | The Node refused a format / tool feature it does not support. |
| Router refusal codes (§3.5) | A Router refuses to choose (OUTBOUND: `ERROR`; DIRECT: `422`). |

**[CURRENT]** The Console maps only the Router refusal codes to specific client errors; every other code becomes `WORKER_RESPONSE_ERROR` (or a Router error). The code of a `STREAM_ERROR` (or an `ERROR` for a stream) is kept like a non-streaming one - Console (S3a); older Consoles dropped it. The client-facing result is the same either way.

## 6. Capabilities

### 6.1 Capability names

Declared in Health `capabilities` (both modes). **Unknown names are ignored by the Console** - a Node MAY declare names from newer versions.

| Name | Meaning |
|---|---|
| `STRUCTURED_OUTPUT_JSON_OBJECT`, `STRUCTURED_OUTPUT_JSON_SCHEMA`, `STRUCTURED_OUTPUT_JSON_SCHEMA_STRICT` | Worker honours that `responseFormat` |
| `STRUCTURED_OUTPUT_WITH_TOOLS` | format and tools in the same request |
| `TOOL_CALLING`, `TOOL_CHOICE_REQUIRED`, `TOOL_CHOICE_NAMED` | Worker tool support (see §6.2) |
| `DIRECT_PROTOCOL_V2`, `DIRECT_PROTOCOL_V3` | Worker serves the DIRECT v2 / v3 paths (§3.3) |
| `ROUTING_RESPONSE_SCHEMA_SENSITIVITY` | Router wants `responseFormat` to judge sensitivity |
| `DIRECT_ROUTE_CANCEL` | Router serves `/api/v1/route/cancel` (§3.5) |
| `DIRECT_WORKER_CALL_STATUS` | Worker tracks DIRECT calls and serves `GET /api/v1/calls/{callId}` (§3.6). DIRECT only |
| `OUTBOUND_WORKER_REQUEST_STATUS` | Worker answers `REQUEST_STATUS` (§4.5.3). OUTBOUND only |

### 6.2 Capability revision

**[CURRENT]** Revision `2` means: the `capabilities` list is the **complete** statement of the tool features (`TOOL_CALLING`, `TOOL_CHOICE_REQUIRED`, `TOOL_CHOICE_NAMED`) - listed = supported, absent = not supported - and (DIRECT) the Worker may receive tool requests on v3. Any other value, including missing or `null`, is "legacy": the Console assumes `TOOL_CALLING` is supported, assumes `REQUIRED` / named tool choice are not, and never uses v3. Format capabilities mean the same under every revision. The Java SDK `0.1.10`+ reports `2`.

**[CURRENT]** A higher revision is a **compatible extension** of revision 2: everything revision 2 means stays true, and a higher revision may only add meaning. A change that would break revision 2's meaning is not a revision bump. The Console reads a revision above the highest it knows as the highest it knows (today: `2`); missing, `null` and values below `2` are legacy - Console (S3a). Older Consoles treated every value other than exactly `2` as legacy, so a Node SHOULD keep reporting `2` until a newer revision is published here.

## 7. Receiving unexpected values

| Situation | [CURRENT] behaviour |
|---|---|
| Unknown JSON field | Ignored (both sides). |
| Unknown capability name | Ignored by the Console. |
| Unknown `NodeError.code` | Generic failure. |
| Unknown envelope `type` | The whole message is dropped by the receiver (Console: logged with the type name and `requestId`, never the body; SDK: debug log). A request whose reply was dropped waits for its timeout. **Do not send types the peer has not declared support for.** |
| Missing envelope `type` | Console (S3a): dropped as a malformed message and logged; the connection and other requests are not affected. Older Consoles hit an internal error and closed the connection with `1011`, failing every request on it. |
| Missing / mismatched envelope `nodeId` | Dropped by the Console. |
| A number instead of an enum name (`1`, `"1"`, `-1`) | Rejected like an unreadable payload, on every enum field - also those that read unknown names as `null` (§5.1). Java SDK `0.1.14`: read as the value at that position if in range. |
| Unknown enum value in a request (Console → Node): `role`, `toolChoice.mode`, `responseFormat.type`, `dataRoutingPolicy` | Java SDK: the request fails with `MALFORMED_PAYLOAD` (DIRECT examples: `400`). |
| Unknown `executionLocation` in a `RoutingRequest` candidate (Console → Router) | Java SDK `0.1.15`+: read as `null` = unknown, treated as not local (below). Java SDK `0.1.14`: the request fails with `MALFORMED_PAYLOAD`. |
| Unreadable reply payload (Node → Console), e.g. a wrong type (an unknown `finishReason` only for a Console built on Java SDK `0.1.14` or older - a `0.1.15`+ receiver reads it as `null`, below) | The request fails with `WORKER_RESPONSE_ERROR` (Router: Router error), in DIRECT and OUTBOUND, streaming and not - Console (S3a). Older Consoles answered OUTBOUND clients with an internal error (`500`). |
| Missing or unknown `status` in Health | Never read as `UP`. Console (S3b) with a receiver that reads unknown values as `null` (Java SDK `0.1.15`+): the Node is marked offline (not offered for new requests) and the rest of the report - capabilities, runtime, system - is applied; OUTBOUND answers `HEALTH_ACK` and keeps the connection; a later `UP` report brings it back. A missing `status` is handled this way by every Console with S3b. Otherwise (older Console, or the SDK `0.1.14` reader with an unknown value): OUTBOUND rejects the HEALTH (`ERROR`, nothing applied), DIRECT marks the Node unreachable. An unreadable Health (not an object, wrong field types) is always rejected. |

**[CURRENT in `0.1.15`, part of the 1.0 contract]** Unknown values are handled per meaning instead of failing everywhere. **Implemented in the Java SDK `0.1.15`**: an unknown `finishReason` (in `ChatResponse` / `ChatStreamResponse`), `status` (Health) or `executionLocation` (`ModelInfo`) is read as `null` - no finish reason / not `UP` / not local - and the rest of the message is kept. Values that change what a request does or who may do it (`role`, `toolChoice.mode`, `responseFormat.type`, `dataRoutingPolicy`, `nodeType`) stay rejected. This is a per-field rule, not a relaxed mapper. It applies only where the **receiver** uses `0.1.15` or later: the Console once it is built against it, a Router built against it; receivers on `0.1.14` or older still reject unknown values. Until 1.0, senders MUST NOT send enum values the receiver may not know; new values will be introduced behind capabilities.

## 8. Compatibility rules

For Node implementers, within wire protocol v1:

- Ignore unknown fields; treat missing fields as `null`; accept `null` for every field except `type`, `nodeId`, `sequence` and `chunkCount`.
- Echo `requestId` exactly; send exactly one terminal reply per request.
- Declare capabilities honestly and refuse features you have not declared.
- Do not send reserved message types or values the Console cannot know.

What may change within v1 (1.x): new optional fields, new error codes, new capabilities, new message types and enum values that are only used with peers that declared support. What is not allowed within v1: removing or renaming fields, making an optional field required, changing the meaning or unit of a field, an error code or a capability.

**[1.x CANDIDATE]** extensions under consideration (none designed or implemented): a stream flag in `RoutingRequest`; `queueSize`; stopping Runtime work on cancel; aligning DIRECT error bodies with `NodeError`. (Passing the request deadline to Nodes - `timeoutMillis`, §5.3 - and the reconnect policy by close code moved into **[0.1.15 - unpublished]**.)

## 9. Not covered / not verified

- The behaviour marked "code analysis" has not been run.
- Non-Java Nodes: the only one in the InfraMesh repositories is the Python Laya Router example (DIRECT only, written against an older contract); no non-Java Worker exists. Nothing in this document has been run against a third-party implementation.
