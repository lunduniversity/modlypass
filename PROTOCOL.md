# modlypass worker protocol

**Status: protocol version 3 (2026-12-28); version 1 reviewed 2026-11-28.** Implemented and
tested in [`common/src/Protocol.scala`](common/src/Protocol.scala), over WebSocket since
iteration 2 ([`PRD.md`](PRD.md)). Version 2 adds the message `status`, and version 3 the
message `ready`; the gateway still accepts workers of version 1 and 2 (rule 6). Comments from colleagues are welcome.

This is how a **worker** (running in a batch job on an HPC GPU node, next to the model server)
talks to the **gateway** (where students' coding agents connect). The worker opens the
connection, from the HPC centre to the gateway, so the gateway needs no login at the HPC centre
and the GPU nodes need no open ports.

```
coding agent ──HTTPS──▶ gateway ◀──WebSocket (wss)── worker ──HTTP──▶ model server (Ollama, vLLM)
  (student)                         opened by the worker     loopback on the GPU node
```

## Relation to client APIs

The protocol is a **transport envelope** around the HTTP requests that coding agents send to an
OpenAI-compatible API. It does not interpret them: the gateway puts the client's method, path
and JSON body in a `request`, the worker sends them unchanged to the model server, and the
model server's reply comes back unchanged as `start` (status and content type), `chunk`s (the
body, for streaming the server-sent-event lines) and `end`.

| Client sends to the gateway | Protocol message | Worker sends to the model server |
|---|---|---|
| `POST /modlypass/v1/chat/completions` + JSON body | `request {method, path: "/v1/chat/completions", body}` | `POST /v1/chat/completions` + the same body |

| Model server answers the worker | Protocol messages | Gateway answers the client |
|---|---|---|
| status line and `Content-Type` | `start {status, contentType}` | the same status and `Content-Type` |
| each piece of the body, e.g. `data: {...}\n\n` | `chunk {data}` | the same piece, flushed at once |
| end of body | `end` | end of body |

The pilot uses OpenAI **Chat Completions** with OpenCode as the reference client. Because the
envelope does not depend on the API, other client APIs (Anthropic Messages for Claude Code,
OpenAI Responses for Codex) need no protocol change, only gateway support and a model server
that serves them. Why we chose this, and links to the API documentation: `Design: clientApi` in
[`PRD.md`](PRD.md).

## Transport

- The worker connects to `wss://<gateway>/modlypass/worker` (WebSocket, RFC 6455), normally
  through the department's reverse proxy, which terminates TLS. (Until that exists, iteration 2
  allows plain `ws://` directly to the gateway's port under the conditions in `PRD.md`.)
- **Authentication is done before the WebSocket opens:** the upgrade request carries
  `Authorization: Bearer <worker key>`. A source address outside the allowed ranges gives `403`,
  a missing or unknown key gives `401`, and no socket is opened. A worker key is a secret of the
  kind worker in the gateway's key store; an API key is never accepted here. ("Token" in this
  document means only model tokens.)
- Every message is one UTF-8 **text frame** holding one JSON object. The field `type` says which
  message it is. Binary frames are a protocol error.
- Unknown fields are ignored and an unknown `type` is a protocol error; see
  [Versioning and evolution](#versioning-and-evolution).

## Messages

Request ids are positive integers chosen by the gateway, unique within one connection.
Fields are required unless a default is given in the tables. Every field is always written,
also when it has its default value.

### Gateway → worker (`ToWorker`)

| `type` | Fields | Meaning |
|---|---|---|
| `welcome` | `workerId` (string), `protocol` (int) | The `hello` was accepted, and this is the protocol version both sides use from now on. In version 1 and 2 requests may follow at once, in version 3 after `ready`. |
| `request` | `id`, `method` (string), `path` (string), `body` (JSON, default `null` = no body) | Forward this request to the model server. `path` starts with `/v1/`. |
| `cancel` | `id` | The client went away. Stop the request and send nothing more for it. |

### Worker → gateway (`ToGateway`)

| `type` | Fields | Meaning |
|---|---|---|
| `hello` | `protocol` (int), `model` (string), `node` (string), `gpu` (string), `slots` (int, default 1) | First message. `protocol` is the highest version the worker speaks. `slots` is how many requests the worker takes at once. |
| `start` | `id`, `status` (int), `contentType` (string) | The model server answered with this status and content type. Sent once, before any `chunk`. |
| `chunk` | `id`, `data` (string) | The next piece of the response body, passed on unchanged (for streaming: server-sent-event lines). |
| `end` | `id` | The response body is complete. |
| `failed` | `id`, `message` (string) | The request could not be completed (model server unreachable, connection lost). |
| `status` (version 2) | `gpuUtilPercent` (int), `gpuMemUsedMiB`, `gpuMemTotalMiB` (long), `model` (string), `contextLength` (int), `jobId`, `jobEnds` (string, UTC instant), `queue` (list of `{id, state, partition, start}`), `served` (long), `uptimeSeconds` (long); all with defaults: -1, empty text or empty list for unknown, 0 for the counters | The worker's state, sent right after `welcome` and then about every 30 seconds. `queue` holds the project user's own jobs only, read from Slurm at most every 5 minutes. Never prompt or reply content. |
| `ready` (version 3) | none | The model server answers, so requests may follow. Sent once in each connection, after `welcome`. Until then the worker is loading its model. |

`node`, `gpu` and the `status` fields are for the admin's log and status view. The public health
endpoint does not show them.

### Examples

```json
{"type":"hello","protocol":1,"model":"qwen3-coder:30b","node":"gpu07","gpu":"NVIDIA A100-PCIE-40GB","slots":4}
{"type":"welcome","workerId":"w1","protocol":1}
{"type":"request","id":17,"method":"POST","path":"/v1/chat/completions","body":{"model":"qwen3-coder:30b","stream":true,"messages":[{"role":"user","content":"Hi"}]}}
{"type":"request","id":18,"method":"GET","path":"/v1/models","body":null}
{"type":"start","id":17,"status":200,"contentType":"text/event-stream"}
{"type":"chunk","id":17,"data":"data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n"}
{"type":"end","id":17}
{"type":"cancel","id":17}
{"type":"failed","id":17,"message":"model server unreachable"}
```

Version 2 (the example is in the test suite):

```json
{"type":"status","gpuUtilPercent":37,"gpuMemUsedMiB":24680,"gpuMemTotalMiB":46068,"model":"qwen3-coder:30b","contextLength":65536,"jobId":"4445774","jobEnds":"2026-11-30T21:32:11Z","queue":[{"id":"4445774","state":"RUNNING","partition":"gpua40","start":"2026-11-30T19:32:11Z"},{"id":"4445801","state":"PENDING","partition":"gpua100i","start":""}],"served":12,"uptimeSeconds":3600}
```

Version 3 (the example is in the test suite):

```json
{"type":"ready"}
```

### Version history

| Version | Change | Gateway accepts |
|---|---|---|
| 1 | The messages above except `status` (2026-11-28). | yes, until all workers run version 2 |
| 2 | New message `status`, worker → gateway (2026-11-30). A version 1 worker simply sends none; a `status` in a version 1 connection is a protocol error (1002). | yes |
| 3 | New message `ready`, worker → gateway (2026-12-28). The worker connects when its job starts, before the model is loaded, and gets no requests until `ready`. In version 1 and 2 `welcome` alone makes a worker available, so a version 3 worker that is welcomed as 1 or 2 while its model is loading closes with 1000, and connects again when the model is ready. | yes |

## Sequences

### 1. Connect

```mermaid
sequenceDiagram
    participant W as worker
    participant G as gateway
    W->>G: WebSocket upgrade, Authorization: Bearer worker key
    alt bad address or key
        G-->>W: 401 / 403, no socket
        Note over W: retry with backoff
    else accepted
        G-->>W: 101 Switching Protocols
        W->>G: hello {protocol, model, node, gpu, slots}
        alt no protocol version in common
            G-->>W: close 4000
        else ok
            G->>W: welcome {workerId, protocol}
            Note over G: version 1 and 2: worker counts as available
            Note over W: the model is loading, status is sent meanwhile
            W->>G: ready (version 3)
            Note over G: worker counts as available
        end
    end
```

### 2. A streamed request

```mermaid
sequenceDiagram
    participant C as coding agent
    participant G as gateway
    participant W as worker
    participant M as model server
    C->>G: POST /modlypass/v1/chat/completions (stream)
    Note over G: check key, queue fairly, pick a worker with a free slot
    G->>W: request {id 17, POST, /v1/chat/completions, body}
    W->>M: POST /v1/chat/completions
    M-->>W: 200 text/event-stream
    W->>G: start {id 17, 200, text/event-stream}
    G-->>C: 200 text/event-stream
    loop until the model is done
        M-->>W: data: {...}
        W->>G: chunk {id 17, data}
        G-->>C: data: {...}
    end
    M-->>W: data: [DONE], end of body
    W->>G: end {id 17}
    G-->>C: end of body
    Note over G: log metadata, charge GPU time, free the slot
```

Non-streamed requests and `GET /v1/models` follow the same sequence, usually with a single `chunk`.

### 3. The student cancels

```mermaid
sequenceDiagram
    participant C as coding agent
    participant G as gateway
    participant W as worker
    participant M as model server
    G->>W: request {id 17}
    W->>G: start, chunk, chunk ...
    C--xG: client closes the connection
    G->>W: cancel {id 17}
    Note over G: forget id 17, free the slot
    W--xM: abort the HTTP request
    W-->>G: chunk {id 17} already on the way
    Note over G: unknown id, ignored
```

### 4. The worker disappears (job ends, node fails)

```mermaid
sequenceDiagram
    participant C as coding agent
    participant G as gateway
    participant W as worker
    G->>W: request {id 17}
    W->>G: start, chunk ...
    W--xG: connection lost (or no pong in time)
    alt start already sent to the client
        G--xC: close the stream (truncated reply)
    else nothing sent yet
        G-->>C: 502 worker lost
    end
    Note over G: if no worker is left: health 503, clients get the offline message
```

### 5. The gateway restarts

```mermaid
sequenceDiagram
    participant G as gateway
    participant W as worker
    G--xW: close 1001 (going away), or connection lost
    Note over W: abort all requests in flight
    loop backoff 1, 2, 4 ... 60 s, with jitter
        W->>G: WebSocket upgrade
    end
    W->>G: hello
    G->>W: welcome
```

### 6. The model server fails

```mermaid
sequenceDiagram
    participant G as gateway
    participant W as worker
    participant M as model server
    G->>W: request {id 17}
    alt model server answers with an error status
        W->>M: POST
        M-->>W: 400 application/json {error}
        W->>G: start {id 17, 400, application/json}
        W->>G: chunk {id 17, error body}
        W->>G: end {id 17}
        Note over G: passed on to the client unchanged
    else model server unreachable
        W--xM: connection refused
        W->>G: failed {id 17, "model server unreachable"}
        Note over G: 502 to the client
    end
```

## Rules

1. The worker sends `hello` within 10 seconds of the socket opening, otherwise the gateway
   closes with 1008. The gateway sends no `request` before `welcome`, and in version 3 none
   before the worker's `ready`. A second `ready` in the same connection is a protocol error.
2. The gateway never has more than `slots` requests in flight on one worker.
3. For each id the worker sends `start`, then any number of `chunk`, then `end`; or `failed` at
   any point instead of `end`. After `start` the HTTP status is already on its way to the client,
   so a later `failed` can only cut the reply short.
4. After `cancel` the gateway forgets the id. Messages that arrive later for an unknown id are
   ignored, and so is `cancel` for an id the worker does not know.
5. Heartbeat: the gateway sends a WebSocket ping every 20 seconds. If the gateway gets no pong
   within 60 seconds it treats the worker as lost (sequence 4). If the worker sees no ping for
   60 seconds it closes and reconnects (sequence 5).
6. Size limit: 16 MiB per message (requests with a 64k-token context are a few hundred kB).
   Larger messages are closed with 1009.
7. Neither side logs message contents (prompts, code, replies). Logs hold ids, sizes, times and
   status codes only.

## Versioning and evolution

The gateway and the workers are upgraded at different times: a worker in a batch job may keep
running an older version for a day after the gateway has been upgraded. These rules let them
keep working together.

1. **Version negotiation.** `hello.protocol` is the highest version the worker speaks. The
   gateway supports a range of versions. It answers with `welcome.protocol`, the lower of the
   worker's version and its own highest, or closes with 4000 if the worker's version is below
   its range. A worker that cannot speak the version in `welcome` closes with 4000. Both sides
   then use only the messages and fields of that version.
2. **Compatible changes keep the version.** A new field may be added to an existing message
   without a new version, if it has a default value that is correct for a sender that does not
   know the field. An older receiver ignores the field; a newer receiver uses the default when
   the field is missing.
3. **Everything else needs a new version:** a new message type, removing or renaming a field,
   changing a field's type or meaning, or adding a field without a safe default.
4. **Unknown fields are ignored. Unknown message types are a protocol error** (close 1002).
   After negotiation neither side sends a type the other does not know, so an unknown type is a
   bug that should be visible.
5. **All fields are always written,** also when they have their default value, so the JSON on
   the wire shows everything and does not depend on both sides having the same defaults.
6. **Transition.** The gateway supports the current version and the one before, at least until
   all running workers have been restarted.
7. **Compatibility tests.** The examples of every version that the gateway still supports stay
   in the test suite and are decoded by the current code.

## Close codes

| Code | Meaning |
|---|---|
| 1000 | Normal close (worker shutting down at the end of its job). |
| 1001 | Going away (gateway restarting). |
| 1002 | Protocol error: bad JSON, unknown `type`, binary frame, message out of order. |
| 1008 | Policy violation, for example no `hello` in time. |
| 1009 | Message too big. |
| 4000 | No protocol version in common; the reason text names the versions the gateway accepts. |

## Scala data model

Both sides share one source file, [`common/src/Protocol.scala`](common/src/Protocol.scala)
(included by the worker and gateway projects with `//> using file ../common/src`), with one enum per direction so that
the compiler stops a side from sending the other side's messages. Wire names are given
explicitly with `@key`, so renaming a Scala case cannot change the protocol. Defaults in the
Scala code are exactly the defaults in the tables above, and the enums are configured to write
fields that have their default value (rule 5). Tests check every example above in both
directions.

```scala
import upickle.default.*
import upickle.implicits.key

object Protocol {
  type RequestId = Long
  val Version = 3        // highest spoken
  val LowestVersion = 1  // lowest the gateway accepts
  val StatusSince = 2
  val ReadySince = 3

  case class QueuedJob(id: String, state: String, partition: String = "", start: String = "") derives ReadWriter

  @key("type")
  enum ToWorker derives ReadWriter:
    @key("welcome") case Welcome(workerId: String, protocol: Int)
    @key("request") case Request(id: RequestId, method: String, path: String, body: ujson.Value = ujson.Null)
    @key("cancel")  case Cancel(id: RequestId)

  @key("type")
  enum ToGateway derives ReadWriter:
    @key("hello")  case Hello(protocol: Int, model: String, node: String, gpu: String, slots: Int = 1)
    @key("start")  case Start(id: RequestId, status: Int, contentType: String)
    @key("chunk")  case Chunk(id: RequestId, data: String)
    @key("end")    case End(id: RequestId)
    @key("failed") case Failed(id: RequestId, message: String)
    @key("status") case Status(gpuUtilPercent: Int = -1, gpuMemUsedMiB: Long = -1, gpuMemTotalMiB: Long = -1,
      model: String = "", contextLength: Int = -1, jobId: String = "", jobEnds: String = "",
      queue: List[QueuedJob] = Nil, served: Long = 0, uptimeSeconds: Long = 0)  // version 2
    @key("ready")  case Ready()  // version 3

  def allowedIn(version: Int, m: ToGateway): Boolean  // status only from version 2, ready from 3
}
```
