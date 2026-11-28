# modlypass requirements

This is the requirements document for modlypass, written in [reqT-lang](https://github.com/reqT/reqT-lang),
a parseable markdown subset. The design overview and rationale are in [README.md](README.md).

Work is planned in iterations. Iteration 0 is a bare-bones feasibility test that can be done before
LUNARC has answered our policy and access questions. Iteration 1 starts when those answers are in.

## Context

* Product: modlypass has
  * Gist: OpenAI-compatible gateway to coding models on shared GPUs, with per-user keys and fair-share budgets.

* Stakeholder: teacher has
  * Gist: Runs the gateway, holds the HPC account and is responsible for the service.
  * Goal: fairSharing
  * Goal: lowOperatingEffort

* Stakeholder: student has
  * Gist: Uses a coding agent such as OpenCode on their own computer, as an indirect user of the HPC centre.
  * Goal: studentsUseCodingModels

* Stakeholder: hpcCentre has
  * Gist: Provides the GPUs (first deployment: LUNARC COSMOS, via the NAISS project ICCIS).
  * Goal: policyCompliance

## Goals

* Goal: studentsUseCodingModels has
  * Spec: Every student in a course can use a capable open-weight coding model from a coding agent, with streaming replies and tool calls, without an HPC account.
  * Why: Open-weight coding models need large GPUs that students do not have.

* Goal: fairSharing has
  * Spec: GPU time is shared fairly between students, budgeted, and accounted for per student.
  * Why: The GPU allocation is limited and one student must not be able to crowd out the others.

* Goal: policyCompliance has
  * Spec: Use of the HPC centre follows its rules: every request is traceable to a student, students get no shell access, and the allocation is respected.
  * Why: The teacher is personally responsible towards the HPC centre.

* Goal: privacy has
  * Spec: Only metadata is logged (who, when, model, GPU time, tokens, status). Prompts, code and replies are never stored.

* Goal: honestAvailability has
  * Spec: When the model is unavailable, clients get a clear message and health checks report the backend state actually probed.
  * Why: Lesson from modly, whose health check said ok for five weeks while every backend call failed.

* Goal: lowOperatingEffort has
  * Spec: Day-to-day running needs little manual work from the teacher.

## Design decisions

* Comment: Convention for later decisions that compare options against our goals: QOC (Questions, Options, Criteria; MacLean et al., Design Space Analysis, 1991). The Design is the question, each option is a Variant sub-entity, the Goals are the criteria, and Variant helps or hurts Goal relations are the assessments. Candidates: Ollama or vLLM, and backend adapters if the worker supports both. serverLib below predates the convention and keeps its pros and cons as text.

* Design: serverLib has
  * Gist: We choose Jetty 12 for the gateway because it is well maintained and documented, has built-in support for virtual threads, lets us stream replies chunk by chunk with plain blocking code, and serves students' HTTP and workers' WebSocket on one port with flow control.
  * Spec: The gateway needs an HTTP server that streams replies to about 25 students and a WebSocket server for a few workers (see PROTOCOL.md), behind a reverse proxy that terminates TLS, maintained by a small team. Alternatives considered:
    * Jetty 12 (chosen)
      * pro: Eclipse Foundation project with many maintainers, frequent releases and a documented security process.
      * pro: Extensive, current documentation.
      * pro: Built-in virtual thread support; blocking code is fine, so the current pipe-and-flush relay carries over.
      * pro: Mature WebSocket server with explicit flow control, which protects gateway memory when a client reads slowly.
      * pro: HTTP and WebSocket on the same port.
      * con: About ten jars; a new API to learn (version 12 differs a lot from 9 to 11).
    * Undertow 2.3
      * pro: Few jars; simple WebSocket listener API; HTTP and WebSocket on the same port.
      * pro: Underlies the Scala framework cask, already used by the teacher in another project, which would mean less gateway code.
      * con: Smaller team, fewer releases; security fixes follow the Red Hat process.
      * con: Thin, partly dated documentation.
      * con: Non-blocking at its core; blocking or virtual-thread code needs an explicit dispatch, which is easy to get subtly wrong when streaming.
      * con: Long-term direction less clear than Jetty's.
    * JDK built-in HTTP server (com.sun.net.httpserver, used in iteration 0)
      * pro: No dependencies; simple; works with virtual threads; streaming proven in iteration 0.
      * con: No WebSocket support, so a second server would be needed for workers.
      * con: Minimal features and limited control over connections and timeouts; aimed at simple use cases.
    * Java-WebSocket (org.java-websocket), next to the JDK server
      * pro: One small jar; very simple callback API.
      * con: Essentially one maintainer and irregular releases, a concern for a service exposed to the network.
      * con: Always its own port and server next to the HTTP server: two servers to run, configure and secure.
      * con: WebSocket only; does not replace the HTTP server.
  * Comment: If less code matters more than control, a short spike with cask (a streaming relay plus one WebSocket endpoint, checking that chunks arrive unbuffered) could revisit this choice.

* Design: serverLib helps Goal: lowOperatingEffort
* Design: serverLib helps Goal: studentsUseCodingModels

* Design: protocolEvolution has
  * Gist: The worker protocol has a version that gateway and worker negotiate when they connect; fields may be added with safe defaults without a new version. The rules are in PROTOCOL.md (Versioning and evolution).
  * Why: The gateway and the workers are upgraded at different times. A worker in a batch job may run an older version for a day after the gateway has been upgraded, and restarting jobs costs queue time.
  * Variant: negotiatedVersion has
    * Spec: hello carries the worker's highest version, welcome the version both use. Additive fields with defaults need no new version; anything else does. Unknown message types are errors. (chosen)
  * Variant: capabilityList has
    * Spec: hello lists named features and each side only uses features both have.
    * Comment: More flexible but more to test; with one teacher deploying both sides a single number is enough.
  * Variant: ignoreUnknownTypes has
    * Spec: No version; receivers skip message types they do not know.
    * Comment: A worker that ignores a message it must obey, such as cancel, would fail silently.
  * Variant: lockstep has
    * Spec: No version; gateway and workers are always upgraded together.
    * Comment: Forces restarting every running job at each gateway upgrade.

* Variant: negotiatedVersion helps Goal: lowOperatingEffort
* Variant: negotiatedVersion helps Goal: honestAvailability
* Variant: capabilityList hurts Goal: lowOperatingEffort
* Variant: ignoreUnknownTypes hurts Goal: honestAvailability
* Variant: lockstep hurts Goal: lowOperatingEffort
* Variant: lockstep hurts Goal: honestAvailability

## Releases

* Release: iteration0 has
  * Gist: Bare-bones feasibility test: the teacher's own OpenCode on the gateway host talks to a coding model on an HPC GPU node through a minimal relay.
  * Constraints: Only the teacher uses it. No API keys, so the relay endpoints accept requests from the gateway host itself (loopback) only. The SSH tunnel to the HPC centre is opened by hand with the normal 2FA login. Nothing needs answers from the HPC centre.
  * Feature: infoPage
  * Feature: loopbackOnlyRelay
  * Feature: manualModelServer
  * Feature: personalTunnel
  * Feature: streamingRelay
  * Feature: probingHealth
  * Feature: metadataLog
  * Feature: backendConfig
  * Feature: jobScript
  * Feature: vllmTrial
  * Test: opencodeEndToEnd
  * Test: baselineMeasurements

* Release: iteration1 has
  * Gist: Several users: API keys, per-key limits and usage, tested with at least two OpenCode clients at the same time.
  * Constraints: Starts when the HPC centre has answered the policy and access questions (see Risks). Keys must not travel over plain HTTP: clients on other machines connect through HTTPS (httpsExposure) or an SSH tunnel.
  * Feature: apiKeys
  * Feature: adminKeyCommand
  * Feature: perKeyConcurrency
  * Feature: fairQueue
  * Feature: perKeyUsage
  * Feature: reverseWorker
  * Feature: workerProtocol
  * Feature: workerTokens
  * Feature: httpsExposure
  * Test: twoClientsConcurrently

* Release: coursePilot has
  * Gist: Ready for about 25 students in study period 3 (January to March 2027).
  * Feature: gpuSecondBudgets
  * Feature: meEndpoint
  * Feature: offlineMessage
  * Feature: studentMessages
  * Feature: multiBackend
  * Feature: gettingStartedPage

* Release: iteration0 precedes Release: iteration1
* Release: iteration1 precedes Release: coursePilot

## Iteration 0: feasibility

* Feature: manualModelServer has
  * Spec: Ollama with qwen3-coder:30b runs on an HPC GPU node in an interactive job, with a context length of at least 64k tokens, and reports 100% GPU in `ollama ps`.
  * Comment: An interactive session on a GPU partition meant for interactive use (gpua40 at LUNARC) is fine for this test.

* Feature: personalTunnel has
  * Spec: From the gateway host, an SSH tunnel through the HPC login node makes the model server reachable on a local port. The teacher enters the 2FA code once; SSH connection reuse (ControlMaster) keeps it open.
  * Comment: For iteration 0 only. Replaced by reverseWorker in iteration 1.

* Feature: streamingRelay has
  * Spec: A minimal Scala 3 server on the JDK (built-in HTTP server and HttpClient, virtual threads, no web framework) that forwards every request under /modlypass/v1/ to the configured backend and passes streamed replies back chunk by chunk, unbuffered and unchanged.
  * Why: The relay is the core of the gateway. Proving that streaming and tool calls pass through unchanged is the main feasibility question.

* Feature: probingHealth has
  * Spec: GET /modlypass/health probes the backend's model list and answers 200 with what it found, or 503 with the reason. It also reports version, build time and uptime. It is public, so it reveals no internal details such as node names.

* Feature: infoPage has
  * Spec: GET /modlypass/ serves a public static page explaining what modlypass is, with a link to the repository.

* Feature: loopbackOnlyRelay has
  * Spec: Until API keys exist, requests under /modlypass/v1/ are served only if they come from a loopback address; all others get 403.
  * Why: The gateway host has ports open to the internet. An open relay would let anyone spend the HPC allocation and would break the HPC centre's rules.

* Feature: metadataLog has
  * Spec: One line per request in an append-only log: time, path, model, HTTP status, duration, time to first byte, and token counts when the backend reports them. No prompt or reply content.

* Feature: backendConfig has
  * Spec: The backend base URL and the server's PORT are given on the command line or in a small config file, with a sensible default port. All endpoints live under the path prefix /modlypass so that a reverse proxy can map it without rewriting.

* Feature: jobScript has
  * Spec: An sbatch script that starts the model server and the worker on a GPU node.
  * Comment: Stretch goal for iteration 0. At LUNARC the pilot runs on the A40 nodes (gpua40), possibly on an A40 reserved for the course; the A100 nodes are busy with production jobs. Choosing the partition from the current queue can be done in Scala in the worker rather than in bash.

* Feature: vllmTrial has
  * Spec: vLLM serves the same model on a GPU node, and the relay works against it unchanged.
  * Comment: Stretch goal for iteration 0. Needed before the course to judge capacity. A vLLM module has been requested from the HPC centre; the official image via Apptainer is the fallback. On a 48 GB A40 the model must be 4-bit quantized (AWQ or GPTQ); full precision does not fit.

* Feature: streamingRelay requires Feature: backendConfig
* Feature: probingHealth requires Feature: backendConfig
* Feature: streamingRelay requires Feature: personalTunnel
* Feature: personalTunnel requires Feature: manualModelServer

* Feature: streamingRelay helps Goal: studentsUseCodingModels
* Feature: probingHealth helps Goal: honestAvailability
* Feature: loopbackOnlyRelay helps Goal: policyCompliance
* Feature: metadataLog helps Goal: privacy
* Feature: metadataLog helps Goal: fairSharing

* Test: opencodeEndToEnd has
  * Spec: OpenCode on the gateway host, configured with baseURL http://localhost:PORT/modlypass/v1 as an OpenAI-compatible provider, completes a small coding task that needs tool calls (read a file, edit it, run a command), with replies streaming visibly.

* Test: baselineMeasurements has
  * Spec: Record time to first token and tokens per second for a short prompt and for a prompt near 32k tokens, GPU memory use, and model load time. These numbers set the capacity assumptions for later iterations.

* Test: opencodeEndToEnd verifies Feature: streamingRelay
* Test: baselineMeasurements verifies Goal: fairSharing

## Iteration 1: several users

* Feature: apiKeys has
  * Spec: Every request must carry a valid key in the Authorization header. Only a hash of each key is stored. A key can be revoked.

* Feature: adminKeyCommand has
  * Spec: An admin command creates, lists and revokes keys, one per user.

* Feature: perKeyConcurrency has
  * Spec: At most a configurable number of requests in flight per key (default 1). Further requests wait.

* Feature: fairQueue has
  * Spec: Waiting requests are served in turn between keys, not first come first served.

* Feature: perKeyUsage has
  * Spec: The metadata log records the key's owner, and usage can be summed per user.

* Feature: reverseWorker has
  * Spec: A worker in the GPU job opens a WebSocket connection from the HPC centre to the gateway and relays requests to the model server on the node's loopback. The gateway needs no login at the HPC centre and GPU nodes need no open ports. The worker reconnects with backoff when the connection is lost.
  * Why: The SSH tunnel needs the teacher's 2FA on every reconnect and dies when the job ends. Suggested by the HPC centre.

* Feature: workerProtocol has
  * Spec: JSON messages over WebSocket as specified in PROTOCOL.md: separate message types per direction, request ids, streamed chunks, cancel, heartbeat, close codes, negotiated version. Both sides share one Scala source for the messages.
  * Comment: The gateway moves from the JDK HTTP server to Jetty 12 so that students' HTTP and workers' WebSocket share one server and one port.

* Feature: workerTokens has
  * Spec: A worker authenticates with a secret token in the Authorization header of the WebSocket upgrade. Only a hash is stored on the gateway. Workers are accepted only from the HPC centre's address ranges, and only over TLS.
  * Why: A fake worker would receive students' prompts.

* Feature: reverseWorker requires
  * Feature: workerProtocol
  * Feature: workerTokens
  * Feature: httpsExposure
* Feature: reverseWorker helps Goal: lowOperatingEffort
* Feature: reverseWorker helps Goal: honestAvailability
* Feature: reverseWorker helps Goal: policyCompliance
* Feature: workerTokens helps Goal: privacy

* Feature: perKeyConcurrency requires Feature: apiKeys
* Feature: fairQueue requires Feature: perKeyConcurrency
* Feature: perKeyUsage requires Feature: apiKeys

* Feature: apiKeys helps Goal: policyCompliance
* Feature: fairQueue helps Goal: fairSharing
* Feature: perKeyUsage helps Goal: fairSharing

* Test: twoClientsConcurrently has
  * Spec: Two OpenCode instances with different keys work at the same time. Neither is blocked for long, a request without a valid key is refused with 401, and usage is reported per key.

* Test: twoClientsConcurrently verifies Goal: fairSharing

## Course pilot (sketch)

* Feature: gpuSecondBudgets has
  * Spec: Each user has a budget in GPU-seconds per period. When it is used up, requests are refused with a clear message. The admin can top up a budget.

* Feature: meEndpoint has
  * Spec: GET /me shows a user their own usage and remaining budget.

* Feature: offlineMessage has
  * Spec: When no backend is up, clients get a clear reply such as "model offline, back at 08:00" instead of a timeout.

* Feature: httpsExposure has
  * Spec: The gateway is reachable over HTTPS through the department's nginx, with buffering off and long read timeouts so streaming works.

* Feature: studentMessages has
  * Spec: From a course list (CSV with name and e-mail) the admin command writes one message per student with the key and a ready-to-paste opencode.json.

* Feature: multiBackend has
  * Spec: Requests are spread over several model servers, e.g. a second GPU during scheduled labs.

* Feature: gettingStartedPage has
  * Spec: A short page telling students how to install OpenCode and use their key.

* Feature: gpuSecondBudgets requires Feature: perKeyUsage
* Feature: studentMessages requires Feature: adminKeyCommand

* Feature: gpuSecondBudgets helps Goal: fairSharing
* Feature: offlineMessage helps Goal: honestAvailability
* Feature: studentMessages helps Goal: lowOperatingEffort

## Risks

* Risk: studentUseNotAllowed has
  * Spec: The HPC centre does not allow indirect use by students.
  * Comment: Blocks iteration 1 for real students; iteration 0 is unaffected.

* Risk: twoFactorBlocksService has
  * Spec: The tunnel needs a 2FA code on every reconnect, so the service cannot stay up unattended.
  * Comment: Mitigation: reverseWorker, so only job submission needs 2FA.

* Risk: sharedNodeExposure has
  * Spec: On a GPU node shared with other users' jobs, other users can reach the model server on the node's loopback, because Ollama has no authentication.
  * Comment: Mitigation to discuss with the HPC centre: an exclusive node, or vLLM with an API key.

* Risk: allocationTooSmall has
  * Spec: The allocation in core-hours may not cover service hours plus labs, depending on how GPU jobs are charged (per requested core or per whole node).

* Risk: sharedGpuPreempted has
  * Spec: Without a GPU reserved for the course, service jobs compete with other users' jobs and may wait in the queue or be ended early.
  * Comment: Mitigation under discussion with the HPC centre: an A40 reserved for the course period.

* Risk: projectEndsBeforeCourse has
  * Spec: The current allocation appears to end in February 2027, before the course ends in March.

* Risk: ollamaTooSlowForClass has
  * Spec: Ollama on one GPU cannot serve 10 to 15 simultaneous coding-agent users with large contexts.
  * Comment: Mitigation: vllmTrial and multiBackend.

* Risk: studentUseNotAllowed hurts Goal: policyCompliance
* Risk: twoFactorBlocksService hurts Goal: lowOperatingEffort
* Risk: sharedNodeExposure hurts Goal: policyCompliance
* Risk: sharedNodeExposure hurts Goal: privacy
* Feature: reverseWorker hurts Risk: twoFactorBlocksService
* Risk: allocationTooSmall hurts Goal: fairSharing
* Risk: sharedGpuPreempted hurts Goal: honestAvailability
* Risk: sharedGpuPreempted hurts Goal: studentsUseCodingModels
* Risk: ollamaTooSlowForClass hurts Goal: studentsUseCodingModels
* Risk: projectEndsBeforeCourse hurts Goal: studentsUseCodingModels
