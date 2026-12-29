# modlypass requirements

This is the requirements document for modlypass, written in [reqT-lang](https://github.com/reqT/reqT-lang),
a parseable markdown subset. The design overview is in [README.md](README.md) and the worker
protocol in [PROTOCOL.md](PROTOCOL.md).

Work is planned in small iterations, each ending with something that works end to end.
Iterations 0 to 2 involve only the teacher and need no answers from the HPC centre. Iteration 3
lets other people in, and starts when the HPC centre has answered our policy and access questions.

## Roadmap

Versions follow [semantic versioning](https://semver.org). Before 1.0.0 nothing is promised to
users; 1.0.0 is the version students get. Each version release below contains the iterations
listed under it, which are specified further down. Dates are targets, not promises.

* Release: devVersions has
  * Gist: Versions 0.0.x, for the teacher only, while the parts are built and proven one by one.
  * Release: iteration0
  * Release: iteration1
  * Release: iteration2

* Release: alphaVersion has
  * Gist: Version 0.1.0-alpha, the first version that other people can test: the worker connects out, personal API keys, fair sharing between keys, reachable over HTTPS.
  * Release: iteration3
  * Comment: Target: before 14 December 2026 at 13:15, for a live demo from the teacher's laptop at a meeting with the HPC centre. Using it with students needs the HPC centre's answer on indirect use (Risk: studentUseNotAllowed).

* Release: testedVersions has
  * Gist: Versions 0.2.0, 0.3.0 and so on, one per round of testing with colleagues and volunteers, adding what the course needs and fixing what the tests find.
  * Release: coursePilot
  * Comment: Target: from 14 December 2026 to 8 January 2027 (Christmas holidays in between), including at least one test with about ten people at once.

* Release: stableVersion has
  * Gist: Version 1.0.0, ready for the students of the course: tested under load, with a fair queue, keys on paper and a getting-started page.
  * Comment: Target: 11 January 2027. The course starts on Monday 18 January 2027; students get their keys on paper at the first lecture at 15:00 that day, before the project kickoff later that week.
  * Issue: contrib has
    * Spec: Before students see the repository: a CONTRIBUTING.md telling students how to report problems and contribute (issues, pull requests, how to build and test with build.scala), a code of conduct, and a CONTRIBUTORS.md listing who has contributed.
    * Why: Students in the course may want to improve the tool they use, which is good for them and for the project.

* Release: devVersions precedes Release: alphaVersion
* Release: alphaVersion precedes Release: testedVersions
* Release: testedVersions precedes Release: stableVersion
* Release: stableVersion precedes Release: later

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

## Use cases

Steps are numbered in order, each with who does it. A step marked "not built" is a plan.

* Actor: admin has
  * Gist: The person who runs modlypass for a course; here the teacher.

* Actor: studyRegistry has
  * Gist: The university's registry of who takes a course (in Sweden Ladok). An external system with no connection to modlypass: only the admin uses it.

* Actor: courseStudent has
  * Gist: A student who takes part and gets a key.

* Data: studentList has
  * Spec: The admin's own file students.csv, with a student and an id on each row. Readable only by the admin, never in a repository or a synchronised folder, and never read by modlypass.

* Data: keyList has
  * Spec: The file keys.csv, with an id and a key on each row, as printed by modlypass. Readable only by the admin, and deleted when the sheets are printed.

* Data: keyHashes has
  * Spec: The key store of modlypass: ids and hashes of keys, active and revoked. No keys and no names.

* UseCase: createStudentKeys has
  * Title: Create student keys in bulk at course start
  * Spec: 1. Admin: exports the list of students from the study registry, and keeps those who are to have a key.
  * Spec: 2. Admin: asks modlypass for as many keys as there are students (api-key new-students 25) and saves the output as keys.csv.
  * Spec: 3. modlypass: takes the next free ids, makes a key for each, stores the ids and the hashes, and prints id and key as CSV. The keys work at once.
  * Spec: 4. Admin: adds the ids to the list of students, one per row, and saves it as students.csv.
  * Spec: 5. Admin: prints one sheet for each student (Feature: keySlips), and hands each student the sheet with their id.
  * Spec: 6. Admin: deletes keys.csv and the files that the sheets were printed from.
  * Example: A student who comes later: the same steps with new-students 1, and a new row in students.csv.
  * Example: A student who leaves: the admin finds the id in students.csv and revokes it (api-key revoke s007). The id is not given to anyone else.
  * Example: The next time the course is given: the same steps. The ids go on where they ended, for example from s026, since the key store is kept (UseCase: endCourse).
  * Why: modlypass needs to know how many, not who. So no personal data from the registry passes through a program on a host that can be reached from the internet.

* UseCase: rotateStudentKey has
  * Title: Rotate one student key
  * Spec: 1. Student: tells the admin that the key is lost, or that someone else may have seen it.
  * Spec: 2. Admin: makes sure that it is the right student, and finds the id in students.csv.
  * Spec: 3. Admin: asks modlypass for a new key for the id (api-key rotate s007).
  * Spec: 4. modlypass: makes a new key, marks the old one as revoked, and prints the new key once. The old key stops working at once; a request that is already running or queued finishes.
  * Spec: 5. Admin: gives the student the new key. No file has to be changed: the id is the same, and so is the usage per id.
  * Example: A key that is found in public: the admin rotates it at once, and contacts the student afterwards.
  * Example: An id whose key is revoked: rotate refuses, since that may have been done on purpose. The admin gives it a key again with api-key new s007.

* UseCase: endCourse has
  * Title: End course
  * Spec: 1. Admin: saves what is needed for the report, as sums per id without names (usage --since DATE).
  * Spec: 2. Admin: sees how many keys would be revoked (api-key revoke-students), and then revokes them (api-key revoke-students --yes).
  * Spec: 3. modlypass: marks the keys of all students as revoked, and keeps a copy of the store as it was. The API keys of teachers and assistants, the worker keys and the admin keys still work. From now on a student's request gets 401.
  * Spec: 4. Admin: stops the worker's job at the HPC centre.
  * Spec: 5. Admin: deletes students.csv three months after the course (Issue: courseEnd). After that nobody can tell which student an id was.
  * Spec: 6. Admin: deletes the usage log at the same time, since it has the students' network addresses. Not built: today this is done by hand.
  * Spec: 7. Admin: keeps the key store, also if the gateway is moved to another host, so that no id is used again the next time.
  * Why: Keys that nobody looks after are a risk, and personal data is not to be kept longer than it is needed.

* Actor: admin interactsWith
  * Actor: studyRegistry
  * Actor: courseStudent
  * Product: modlypass

* UseCase: createStudentKeys requires
  * Feature: adminKeyCommand
  * Data: studentList
  * Data: keyList
  * Data: keyHashes
* UseCase: rotateStudentKey requires
  * Feature: adminKeyCommand
  * Data: studentList
  * Data: keyHashes
* UseCase: endCourse requires
  * Feature: adminKeyCommand
  * Feature: perKeyUsage
  * Data: studentList
  * Data: keyHashes
* UseCase: createStudentKeys precedes UseCase: rotateStudentKey
* UseCase: rotateStudentKey precedes UseCase: endCourse
* UseCase: createStudentKeys helps Goal: privacy
* UseCase: rotateStudentKey helps Goal: lowOperatingEffort
* UseCase: endCourse helps Goal: privacy

## Design decisions

* Comment: Convention for decisions that compare options against our goals: QOC (Questions, Options, Criteria; MacLean et al., Design Space Analysis, 1991). The Design is the question, each option is a Variant sub-entity, the Goals are the criteria, and Variant helps or hurts Goal relations are the assessments. Candidates: Ollama or vLLM, and backend adapters if the worker supports both. serverLib below predates the convention and keeps its pros and cons as text.

* Design: clientApi has
  * Gist: The pilot supports the OpenAI Chat Completions API, with OpenCode as the reference client, and is designed so that other client APIs can be added later without redesign.
  * Spec: To keep that door open, the code keeps four points from the start:
    * The worker protocol is a neutral envelope that never interprets request bodies or reply chunks (PROTOCOL.md, Relation to client APIs), so a new API needs no protocol change.
    * The gateway reads the client's key in one replaceable function. First: the Authorization header with a Bearer key.
    * Token usage is read from replies by one function per API format. First: Chat Completions.
    * The paths the gateway relays are a configured list. First: /v1/chat/completions and /v1/models.
  * Why: Chat Completions is the most widely supported API: OpenCode and Pi use it, and both Ollama and vLLM serve it. One API during the pilot means one format to test, log and support.
  * Variant: chatCompletions has
    * Spec: OpenAI Chat Completions (/v1/chat/completions), used by OpenCode and Pi. (chosen for the pilot)
  * Variant: anthropicMessages has
    * Spec: Anthropic Messages (/v1/messages), used by Claude Code. Served by Ollama (a subset, from version 0.14) and by vLLM.
  * Variant: openAIResponses has
    * Spec: OpenAI Responses (/v1/responses), the only API Codex CLI uses with custom providers.
  * Variant: allClientApis has
    * Spec: All three, so students can choose their coding agent.
  * Comment: API documentation:
    * OpenAI Chat Completions reference: https://platform.openai.com/docs/api-reference/chat
    * OpenAI streaming format: https://platform.openai.com/docs/api-reference/chat-streaming
    * OpenAI API as OpenAPI description: https://github.com/openai/openai-openapi
    * Ollama, OpenAI compatibility: https://docs.ollama.com/api/openai-compatibility
    * Ollama, Anthropic compatibility: https://docs.ollama.com/api/anthropic-compatibility
    * vLLM, OpenAI-compatible server: https://docs.vllm.ai/en/latest/serving/openai_compatible_server.html
    * Pi, custom models and providers: https://pi.dev/docs/latest/models
    * Server-sent events (WHATWG HTML standard): https://html.spec.whatwg.org/multipage/server-sent-events.html

* Variant: chatCompletions helps Goal: lowOperatingEffort
* Variant: chatCompletions helps Goal: studentsUseCodingModels
* Variant: anthropicMessages helps Goal: studentsUseCodingModels
* Variant: anthropicMessages hurts Goal: lowOperatingEffort
* Variant: openAIResponses helps Goal: studentsUseCodingModels
* Variant: openAIResponses hurts Goal: lowOperatingEffort
* Variant: allClientApis helps Goal: studentsUseCodingModels
* Variant: allClientApis hurts Goal: lowOperatingEffort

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
    * JDK built-in HTTP server (com.sun.net.httpserver, used in iterations 0 and 1)
      * pro: No dependencies; simple; works with virtual threads; streaming proven in iteration 0.
      * con: No WebSocket support, so a second server would be needed for workers.
      * con: Minimal features and limited control over connections and timeouts; aimed at simple use cases.
    * Java-WebSocket (org.java-websocket), next to the JDK server
      * pro: One small jar; very simple callback API.
      * con: Essentially one maintainer and irregular releases, a concern for a service exposed to the network.
      * con: Always its own port and server next to the HTTP server: two servers to run, configure and secure.
      * con: WebSocket only; does not replace the HTTP server.
  * Comment: If less code matters more than control, a short spike with cask (a streaming relay plus one WebSocket endpoint, checking that chunks arrive unbuffered) could revisit this choice.
  * Comment: Jetty is used only behind a thin Scala facade (Feature: serverFacade), so the rest of the gateway reads as plain Scala and a change of server means rewriting one file.

* Design: serverLib helps Goal: lowOperatingEffort
* Design: serverLib helps Goal: studentsUseCodingModels

* Design: buildTool has
  * Gist: The projects are plain scala-cli projects, built and tested by our own small script build.scala, run with scala-cli; no sbt or Mill.
  * Why: Four small projects need compile, test and clean, and later a runnable jar, which scala-cli already provides (package --assembly). A Scala script keeps argument and error handling testable, unlike bash, and stays in the toolchain the projects already use, also on the HPC login node.
  * Variant: bashScript has
    * Spec: build.sh with arguments for parts or all.
    * Comment: Instant start, but argument and error handling grow messy, and bash complexity is what we want to avoid.
  * Variant: scalaCliScript has
    * Spec: build.scala, a scala-cli program using os-lib, with commands clean, compile and test and optional project names. (chosen)
    * Comment: Named build.scala, not build.sc, which Mill and Metals take for a Mill build file. Neither sbt (build.sbt, project/) nor Mill (build.mill) reads build.scala.
  * Variant: sbt has
    * Spec: An sbt multi-project build with plugins for packaging.
    * Comment: Strongest packaging and plugin ecosystem, but slow to start, needs a project/ directory and plugins, and would move dependencies out of the scala-cli projects. Worth it only for published libraries, a Scala.js front end or many interdependent modules.
  * Variant: mill has
    * Spec: A Mill build.
    * Comment: Not familiar to the teacher.

* Variant: scalaCliScript helps Goal: lowOperatingEffort
* Variant: bashScript hurts Goal: lowOperatingEffort
* Variant: sbt hurts Goal: lowOperatingEffort
* Variant: mill hurts Goal: lowOperatingEffort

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

* Design: platform has
  * Gist: Java 25 and stable Scala 3 with experimental features turned on, so that the compiler can check that pure code stays pure.
  * Why: The gateway runs everything on virtual threads, and much of the code is written by a coding agent, whose mistakes are more likely late in a long session. A check by the compiler is more reliable than a convention.
  * Variant: java21 has
    * Spec: Java 21 LTS, as in iterations 0 and 1.
    * Comment: A virtual thread inside a synchronized block ties up its carrier thread; the gateway has such blocks.
  * Variant: java25 has
    * Spec: Java 25 LTS in all projects (using jvm 25); scala-cli downloads it, so no manual install is needed on any host. (chosen)
    * Comment: Since Java 24, synchronized no longer pins virtual threads.
  * Variant: scalaStable has
    * Spec: The latest stable Scala 3 release, with the -experimental compiler option. (chosen)
    * Comment: Checked 2026-11-29 that safe mode and spec strings work on 3.10.1 with -experimental.
  * Variant: scalaNightly has
    * Spec: Scala 3 nightly builds.
    * Comment: Some bug fixes earlier, but changes every day; only worth it, pinned to one build, if a specific bug affects us.
  * Spec: Safe mode (import language.experimental.safe) in files with pure code from iteration 2 on, such as choosing a worker, the queue rules and the key check; then try it on the protocol messages, where the JSON library may need to be marked as safe. If it costs too much in a file, remove the import there and write down why.
  * Spec: A small trial with spec strings (import language.experimental.magic) on a few functions, such as the server facade and the queue rules, to judge whether they document intent for a coding agent better than ordinary comments.

* Variant: java25 helps Goal: studentsUseCodingModels
* Variant: scalaNightly hurts Goal: lowOperatingEffort

* Design: testWithoutGpu has
  * Gist: Queues and fair sharing are tested against a fake model server that runs as its own program, behind the real gateway and the real worker.
  * Why: GPU time is scarce and arrives at unpredictable hours, and a fair queue shows its effect only under load. The fake gives the same load at any time, on any machine.
  * Variant: fakeModelProgram has
    * Spec: A separate model server without a model; the worker attaches to it (--attach) as to any model server that already runs. (chosen)
    * Comment: The gateway and the worker run exactly the code used in production, and the whole chain is tested.
  * Variant: testModeInGateway has
    * Spec: A setting in the gateway that makes it answer by itself with invented replies.
    * Comment: Less to start, but production code would carry a mode that must never be on for students, and the worker, the protocol and the slots would not be tested.
  * Comment: Decided 2026-12-26. Results from the fake show that a rule works, not how fast a real GPU is.

* Variant: fakeModelProgram helps Goal: fairSharing
* Variant: fakeModelProgram helps Goal: honestAvailability
* Variant: testModeInGateway hurts Goal: honestAvailability

## Investigations and ideas

Open questions we investigate with measurements before anything is decided. The first ones assumed Ollama; the course uses vLLM (Issue: vllmIntegration).

* Issue: contextSize has
  * Spec: Investigate how long a conversation each user can have, and how many conversations one GPU can hold at once, with Ollama on a 48 GB A40.
  * Why: Besides how smart the model is, context size is what limits agentic coding most: a coding agent sends the whole conversation, files and tool output included, on every turn.
  * Comment: What we know so far: qwen3-coder:30b supports 256k; we run it at 64k, which used about 25 GB in total (measured 2026-11-27). Ollama reserves GPU memory for every parallel slot at the full context length. Estimated from the model's layout, not yet measured: weights about 19 GB, each 64k slot about 6 GB with a 16-bit KV cache, so about 29 GB is left for slots.
  * Idea: ctx128kQuantized has
    * Spec: 128k context with an 8-bit KV cache (OLLAMA_FLASH_ATTENTION=1, OLLAMA_KV_CACHE_TYPE=q8_0), which halves the cache, and 2 to 4 parallel slots.
    * Comment: About 6 GB per slot if the estimate holds. The quality loss of an 8-bit KV cache is said to be small; to be checked with real coding tasks.
  * Idea: ctx256kOneSlot has
    * Spec: The model's full 256k context in one slot.
    * Comment: Might fit at 8-bit, but one long conversation would block everyone else, and a very long prompt takes long before the first token.
  * Idea: vllmPool has
    * Spec: If vLLM becomes available: one memory pool for all requests, where each request takes only what its tokens use, so a high maximum per request and many short conversations can share the GPU.
  * Idea: kvOffloadToRam has
    * Spec: Let vLLM keep a second, larger KV cache in the GPU node's memory (its OffloadingConnector), so that a conversation pushed out of GPU memory is copied back instead of computed again. This uses the node's memory rather than its cores.
    * Why: Load test on one A40, 2026-12-26: the KV cache (271k tokens) held 8 busy coding-agent sessions, just barely; with 12 and 16 it filled within minutes and the time to first token grew to 10 to 20 s, partly because evicted conversations were computed again. A prompt of 59k tokens took about 10 s to its first token. By estimate, copying a 35k conversation back from memory takes well under a second, and 100 GB holds at least 20 times what the GPU does.
    * Comment: Limit: requests that generate at the moment still need their cache on the GPU. So this gives room for more open conversations, not for more active ones, and a slot limit is still needed. Students pause to read and think, so it should help them more than it helps load test sessions without pauses.
    * Comment: To find out before there is a dedicated GPU, in ordinary short jobs: (1) does the qwen4 image start with the connector, given the model's mixed layer types and FP8 cache; (2) is the first token fast when an evicted conversation comes back; (3) stages of 8, 12 and 16 sessions with pauses, with and without the memory cache. (1) and (2) fit in one job of about half an hour. The job must ask Slurm for the memory; the options for that in submit.sh are on the branch submit-memory, not yet tried. vLLM already holds about 32 GB of the model in the node's memory.

* Issue: vllmIntegration has
  * Spec: Investigate what it takes to run the worker with vLLM instead of Ollama (Feature: vllmTrial), now that the HPC centre has vLLM.
  * Comment: Sketch 2026-12-14. The gateway relays /v1/* unchanged and vLLM serves the same /v1/chat/completions and /v1/models, so protocol, gateway and client settings stay almost as they are. The Ollama-specific parts are all in the worker: starting ollama serve with OLLAMA_* settings, the model check (/api/tags), the GPU check (/api/ps), the start wait (/api/version), the preload (/api/generate with keep_alive), and the Ollama module in the job scripts.
  * Idea: engineOption has
    * Spec: A worker option --engine ollama|vllm. For vLLM: start vllm serve with the model, bound to 127.0.0.1, a random --api-key that the worker sends on each request, --max-model-len and --gpu-memory-utilization; health via /health and /v1/models; no preload, since vLLM loads the model at start. The job scripts load a vLLM module (or the official image via Apptainer).
    * Comment: Built 2026-12-25: --engine vllm (Apptainer image, random key in the environment, /health), and --slots N, sent in hello, so the gateway sends N requests at once (it was always 1). The most tokens per request is vLLM's --max-model-len (the worker's --ctx); a cap in the gateway is not built. Run on a GPU node since 2026-12-26 (the load test with up to 20 slots).
  * Comment: 2026-12-25: loadtest/ measures concurrency along the students' path: N OpenCode sessions at once, each in its own rootless container without network, through the gateway. Run against vLLM on one A40 2026-12-26: 8 busy sessions go well, from 12 the KV cache fills.
  * Idea: vllmToolParser has
    * Spec: Start vLLM with --enable-auto-tool-choice --tool-call-parser qwen3_coder and test file edits first, since edits fail with Ollama (Issue: toolCallParsing, Idea: vllmParsers).
  * Idea: vllmModelFormat has
    * Spec: vLLM uses Hugging Face weights, not Ollama's GGUF; in 16 bits the 30B model is about 60 GB and does not fit a 48 GB A40, so use an FP8 or 4-bit (AWQ or GPTQ) variant. Its name is a Hugging Face id, not qwen3-coder:30b: either change the default model in the client settings and setup, or let the worker announce an alias. Keep the cache (HF_HOME) on project storage and download on a login node, as with Ollama.
  * Idea: vllmStartTime has
    * Spec: vLLM takes minutes to start (loading and CUDA graphs): adapt the start timeout and the waiting-for-worker message.
  * Idea: vllmConcurrency has
    * Spec: vLLM's gain is many requests at once (continuous batching, Idea: vllmPool). Check how many requests the gateway sends to one worker at a time and tune perKeyConcurrency and fairQueue to it; measure parallel requests and tokens per second against Ollama on the same A40.
  * Comment: Order: first vllm serve by hand in an interactive job, tested with curl and a coding agent (edits especially); then the engine option in the worker with tests; then the measurements. The --api-key also closes the gap of other jobs on a shared node reaching the model server.
  * Comment: 2026-12-19: the HPC centre provides vLLM 0.35.0 as an Apptainer image with a module. Its wrapper listens on the node's network address without a key and takes no extra options, so worker/vllm-trial.sh runs the image directly (127.0.0.1, random key in the environment) and does the first step as a batch job with a scripted smoke test. Qwen4 needs vLLM 0.36.0 or newer according to the vLLM recipe, and its documented targets do not include Ampere GPUs; the trial starts with a Qwen3 coder model.

* Issue: fairMeasure has
  * Spec: Investigate what a student's use should be measured in when the model server works on many requests at once: turns, tokens, or GPU-seconds (Feature: gpuSecondBudgets).
  * Why: GPU-seconds were chosen for a model server that handles one request at a time, where holding the slot is the cost. With continuous batching (vLLM) a request takes longer when others run, so its time also measures the other students' load.
  * Comment: For the queue, tokens with weights are used since 2026-12-29 (Feature: tokenFairQueue). Open for budgets.
  * Idea: weightedTokens has
    * Spec: Count tokens with weights: new prompt tokens, prompt tokens the server reuses from its prefix cache (cheap), and reply tokens (expensive).
    * Comment: Plain token counts are misleading with coding agents, which resend the whole conversation on every turn; the weight for reused tokens is meant to fix that. It needs the model server to report reused tokens; to check with vLLM.
  * Comment: Order: first turns between keys (Feature: fairQueue), then the measure, once the concurrency test on a real GPU has given numbers for the weights. The fake model server can then compare the measures without GPU time.

* Issue: fairMeasure relatesTo Feature: gpuSecondBudgets
* Issue: fairMeasure relatesTo Feature: tokenFairQueue
* Issue: fairMeasure relatesTo Feature: fairQueue
* Idea: weightedTokens helps Goal: fairSharing

* Issue: cpuExpertOffload has
  * Spec: Investigate running the mixture-of-experts layers of the model on the GPU node's CPU and system memory while attention and the shared layers stay on the GPU, to free GPU memory for KV cache and so serve more concurrent sessions.
  * Why: On one GPU, all active sessions share one KV cache: about 295k tokens for qwen4 FP8, an estimated 5 to 10 full agent sessions at once (from the HPC feasibility trial). The expert weights are most of the model but only a few billion parameters are active per token, so they suit the CPU better than the rest.
  * Comment: Engines that do this split: KTransformers (attention on GPU, experts on CPU; fastest on CPUs with Intel AMX), llama.cpp and the ik_llama.cpp fork (--n-cpu-moe, or -ot to override where tensors go). vLLM's --cpu-offload-gb is a different thing: it streams weights over PCIe on every step and is much slower.
  * Comment: To check first: (1) whether any of these engines supports qwen4 (its architecture is new: sparse attention, an n-gram table, a custom tokenizer; today it runs only in our vLLM image); (2) the GPU node's memory bandwidth: the course node has 2 Intel Ice Lake sockets, 32 cores and 512 GB RAM, so the experts fit easily in RAM, but Ice Lake has AVX-512 and no AMX, so KTransformers' fastest path does not apply. Expected limits: the gain is largest for one user and shrinks with many, since different tokens hit different experts and the CPU then reads far more memory per step, so the batched throughput that serves many students may drop; and a second engine to build, sandbox and maintain.
  * Comment: Order (decided 2026-12-20): only after concurrent OpenCode sessions served by modlypass have been tested on a local network (Idea: researchViaGateway), so that the real number of active sessions and their context sizes are known and show whether more KV room is needed at all.

* Issue: cpuExpertOffload relatesTo Issue: contextSize
* Issue: cpuExpertOffload relatesTo Idea: vllmConcurrency
* Issue: cpuExpertOffload requires Idea: researchViaGateway
* Idea: kvOffloadToRam helps Goal: fairSharing
* Idea: ctx256kOneSlot hurts Goal: fairSharing
* Idea: vllmPool helps Goal: fairSharing
* Idea: qwen38Dense hurts Goal: fairSharing

* Issue: smarterModel has
  * Spec: Investigate whether a newer open coding model gives a better trade-off than qwen3-coder:30b on a 48 GB A40 with Ollama: better at agentic coding with tool calls, at least as long a usable context, and fast enough for many users at once.
  * Why: How smart the model is limits what students can do with a coding agent.
  * Comment: Models where only a few billion parameters are active per token (mixture of experts) are much faster for many users than dense models of the same size. A clearly larger model probably needs an 80 GB GPU.
  * Comment: Candidates from a survey of the Ollama library and Hugging Face on 2026-11-28. Sizes and context lengths are from the Ollama library pages; benchmark numbers are each vendor's own, from different test setups, so they are only a rough guide. Nothing is measured yet. Baseline: qwen3-coder:30b, 30B with 3B active, 19 GB, 256k, SWE-bench Verified about 52 (third-party run).
  * Idea: qwen36Coding has
    * Spec: qwen3.6:35b-a3b-coding: 35B with 3B active, about 23 GB at 4-bit, 256k context, tool calls in Ollama, Apache-2.0. Reports SWE-bench Verified 73.4.
    * Comment: The safest step up: same speed profile as today and the same model family, so tool calls should work as before. Hybrid attention may also make long contexts cheaper (to measure).
    * Comment: First try 2026-11-29 on an A100 40 GB with the HPC centre's Ollama module: loads and runs. GPU memory 24.7 GB at 64k, about the same as qwen3-coder although its weights are larger, so its KV cache is small. Load 52.9 s from cold files; the warm-up was slow (233 tokens/s), but in OpenCode later turns had their first token after about 1 s at 9k to 15k tokens and it generated about 100 to 125 tokens/s. It is a thinking model: 3,046 hidden tokens just for OpenCode's session title, so check how to limit thinking. Tool calls worked. On the greet task (see agentSkills) it reported the real error and the real output instead of inventing them, though it blamed scala-cli rather than the @main rule; 1 min 23 s. The same in Pi: kept the using directive, showed both real outputs, the same wrong explanation and weak workarounds; turns had their first token after 0.7 to 0.9 s. Pi shows the model's reasoning while it works; OpenCode hides it.
  * Idea: flint40b has
    * Spec: flint:40b: about 40B with 2.5B active, about 23 GB, 256k context, tool calls, Apache-2.0. Reports SWE-bench Verified 74.2.
    * Comment: Released October 2026; no independent results yet.
  * Idea: inkling2Mini has
    * Spec: inkling-2-mini:26b-a5b: 26B with about 5B active, about 20 GB, 1M context, tool calls, Apache-2.0. Reports SWE-bench Verified 79.2.
    * Comment: Very new. Built for 4-bit floating-point hardware that the A40 lacks, so check speed and quality of the Ollama build on an A40. Needs Ollama 0.40.18 or later according to Ollama's announcement; the HPC centre's module is older, so a newer module must be requested.
  * Idea: qwen38Dense has
    * Spec: qwen3.8:27b: 27B dense, about 18 GB, 256k context, tool calls, Apache-2.0. Reports the highest coding scores of the candidates that fit (Terminal-Bench 2.1 73.0).
    * Comment: Dense, so about nine times more work per token than a 3B-active model: likely too slow for a whole class, but perhaps a smart option with few slots.
  * Comment: Also seen: nemotron-3.5-lightning:30b (3B active, 1M context, but about the same SWE-bench score as the baseline), muse-glimmer:30b and ornith:35b (too little information). Too large for an A40: qwen3-coder-next (52 GB) and the larger flagship models.

* Issue: toolCallParsing has
  * Spec: When the model writes a tool call that the model server cannot parse, the reply stream ends without its closing piece (no finish_reason, no token counts), and the coding agent reports an error such as Pi's "Stream ended without finish_reason" and retries in vain. Investigate how often this happens and how to make it rarer and visible.
  * Comment: Seen 2026-11-30 with qwen3-coder:30b in Pi through the worker path: every attempt to rewrite a whole file failed, while short tool calls worked. Ollama 0.32.14 logged "qwen tool call parsing failed ... element parameter closed by function" at the same moments and still answered 200; the gateway passed the stream on unchanged and logged it without token counts. So the model loses its XML-like tool-call format in long outputs, and this Ollama ends the stream instead of returning the text.
  * Idea: newerOllama has
    * Spec: A newer Ollama with a more forgiving tool-call parser for qwen3-coder (requested from the HPC centre on 2026-11-30, together with inkling2Mini's need).
    * Comment: Tried 2026-12-01 with Ollama 0.40.19 (installed by the HPC centre the next morning). Better but not fixed: a whole new 137-line Scala file was written in one tool call, but three edits of that file in a row failed the same way, now logged as "qwen tool call parsing failed: XML syntax error on line 79: unexpected EOF". Hypothesis to check: the parser reads the tool call as XML, so code containing XML-special characters (in Scala for instance `<-`, `<` and `&&`) can break it; the first file may simply have had fewer of them. Also measured: about 5300 prompt tokens/s and 140 generated tokens/s on an A40 once warm, but the first request after start takes about 45 s (the worker's warm-up absorbs it).
  * Idea: otherToolFormat has
    * Spec: Models with another tool-call format (qwen3.6, inkling-2-mini) may fail less; record tool-call failures per model in Test: modelComparison.
  * Idea: vllmParsers has
    * Spec: vLLM has its own tool-call parsers for these models (Feature: vllmTrial).
  * Idea: markCutStreams has
    * Spec: The gateway notices a stream that ends without a closing piece and marks it in the metadata log (for example end=cut); the admin page counts such model errors in the last hour, so the teacher sees them when a class hits them.

* Issue: toolCallParsing relatesTo Issue: smarterModel

* Issue: noWorkerError has
  * Comment: noModelMessage built 2026-12-26: with no worker and nothing listening at the fallback backend, every model request gets 503 and a plain sentence that no model is running and to try again later. Open: dropTunnelFallback and workerUpHint.
  * Spec: When no worker is connected, the gateway relays the request to the fallback backend URL (the teacher's old SSH tunnel), nothing listens there, and the student gets 500 with only the text "ConnectException", which says nothing about what is wrong or what to do. Investigate what a student should see when no model is running, and whether the fallback backend should stay.
  * Why: The worker runs as a batch job and is not always up (it may wait hours in the queue), so this is a normal situation for students, not a rare fault.
  * Comment: Seen 2026-12-13 in OpenCode on the demo laptop while the worker job waited in the queue: the model was listed, then "ConnectException: null". The health page said 0 workers.
  * Idea: noModelMessage has
    * Spec: With no worker connected and no reachable fallback backend, answer 503 with a plain message such as "no model is running right now; try again later", which coding agents show to the user.
  * Idea: dropTunnelFallback has
    * Spec: Use the fallback backend URL only when it is set explicitly (development with an SSH tunnel), not by default in production.
  * Idea: workerUpHint has
    * Spec: The message (or the info page) says when a worker is expected, for example the queue's estimated start, once the gateway knows it (relates to Idea: startFromAdmin).

* Issue: stopGuessesJob has
  * Spec: worker/stop.sh with no argument cancels the job last submitted by worker/submit.sh. When a job for later has been submitted after the running one (for example tomorrow's worker held to a start time), stop.sh with no argument cancels the waiting job, not the running one. Investigate how stop.sh should choose when more than one worker job is in the queue.
  * Why: Stopping tonight's worker must not silently cancel tomorrow's, which then has to be submitted again and starts queueing late.
  * Comment: Noticed 2026-12-13 before stopping an evening worker while the next morning's job waited with Reason=BeginTime; avoided by giving the job id explicitly.
  * Idea: refuseWhenSeveral has
    * Spec: With no argument and more than one worker job in the queue, stop.sh cancels nothing, lists the jobs with state and start time (as show-queue.sh) and asks for a job id.
  * Idea: stopRunningOnly has
    * Spec: With no argument, stop.sh picks the one running worker job and never a pending one; a pending job is cancelled only by its id.

* Issue: workerOutsideHpc has
  * Spec: Investigate whether a worker can also run on a machine outside the HPC centre, for example the teacher's laptop with a 6 GB GPU and Ollama, connecting out over wss like a worker in a batch job. Even if slow, it could serve demos when no GPU job is running.
  * Why: Shows that the gateway is not tied to one HPC centre, and gives a fallback for demos.
  * Comment: Noted 2026-12-13, not before the 0.1.0-alpha demo (that demo is about HPC for students). The worker has nothing HPC-specific apart from the Slurm scripts, so the existing worker can probably run there as is.
  * Idea: perKeyNetworks has
    * Spec: Today workers are accepted only from the HPC centre's networks. Allow a named worker key to connect from other addresses (a home connection has a changing address), as an explicit setting per key, and describe it in the security model.
  * Idea: modelRouting has
    * Spec: The worker announces its model in hello; the gateway sends each request only to a worker that serves the requested model and lists only available models, so a request for a large model never lands on a small one. Useful also for two models at the HPC centre (Issue: smarterModel) and for vLLM.
  * Idea: smallGpuMeasure has
    * Spec: Measure on a 6 GB GPU: which small coding model (about 4 to 8B at 4-bit) handles tool calls in OpenCode and Pi, and how a 3B-active mixture-of-experts model (qwen3-coder:30b, qwen4:35b-a3b) performs with most of it offloaded to the CPU.
    * Comment: Expected: small models manage short tasks but tool calls are unreliable; offloaded models give a few tokens per second and slow prompt processing, too slow for agent turns with long context.
  * Idea: cpuOnlyWorker has
    * Spec: Investigate running qwen4:35b-a3b (3B active parameters) on a machine with no GPU, only a many-core CPU and 64 GB RAM, as a worker. Compare model engines (Ollama, llama.cpp, ik_llama.cpp with its faster CPU kernels for mixture-of-experts models) and quantized GGUF files (for example Q4_K_M, IQ4_XS, smaller if needed); measure tokens per second and prompt processing time at agent-sized contexts (10 to 30 thousand tokens), and whether tool calls still work.
    * Why: A machine without a GPU is easy to come by; if it gives usable speed it is a fallback when no HPC job runs, and it tests how far the gateway can be from GPUs.
    * Comment: Noted 2026-12-15 as a TODO, not measured. A 3B-active model is much cheaper per token than its 35B size suggests, but prompt processing on CPU is the expected bottleneck for coding agents.

* Issue: workerOutsideHpc relatesTo Issue: smarterModel

* Issue: keyHandout has
  * Comment: Decided and built 2026-12-29: ids for students are numbers that only grow, s001, s002 and so on (the command new-students), and are never used again. The gateway knows an id and the hashes of all its keys, of which at most one is active. The teacher alone knows which student has which id, in a list outside the gateway. The command rotate gives an id a new key and revokes the old one. Of the ideas below, keyBatch is built, as CSV, with printing as a program of its own (Feature: keySlips), and shorterStudentKeys is built, with the check done by the gateway.
  * Spec: Investigate how API keys reach the students. The steps are in UseCase: createStudentKeys. Step 5: printed slips handed to each student in a lecture (Feature: keySlips).
  * Why: No digital copy of a key in mail or a learning platform, and the usage log names only slip numbers.
  * Comment: A list of names and ids, also on paper, is personal data under GDPR (a structured manual filing system), so keep it minimal, inform the students, and delete it after the course.
  * Idea: groupedKeyInput has
    * Spec: Print the key in groups of 4 to 5 characters in a font where 0/O and l/1 are easy to tell apart; the client setup removes spaces, and may show the input while typing from a slip.
    * Why: A 47-character key typed blind from paper gives typos that only show as a 401.
  * Idea: keyBatch has
    * Spec: The key tool creates N API keys named s01..sN in one run and writes them to a file for printing; print on a printer the teacher controls, then delete the file.
  * Idea: shorterStudentKeys has
    * Spec: Student API keys of 80 random bits written as 16 characters in Crockford base32 (digits and capitals without I, L, O, U; case-insensitive; O read as 0, I and L as 1), printed in four groups of four, for example `mpk_7K3D-9QXA-...`. The slip shows only the 16 characters; the client setup adds the mpk_ prefix and removes dashes and spaces. Plus a Crockford check character (modulo 37) at the end, so the client setup detects a mistyped key before any request: it catches every single-character error and every swap of two adjacent characters, but does not say where the error is, and adds no security (anyone can compute it). Worker and admin keys keep the current format.
    * Why: About a third of today's 43 characters to type, with no mixed case and no look-alike characters. 80 bits is enough even if the stored hashes leak (offline guessing at billions per second would take far longer than the course), and online guessing is stopped by Feature: failBan. Keys live only for the course and are revoked afterwards. With the check character, typos never reach the gateway, so they do not count towards Feature: failBan when many students behind one address type their slips at once.

* Issue: keyHandout relatesTo Feature: apiKeys
* Issue: keyHandout relatesTo Feature: keySlips

* Feature: keySlips has
  * Spec: A program on the admin's computer, without the gateway, makes a LaTeX document from keys.csv with one sheet for each student, to print on both sides and fold. Inside: id, key, the day of printing, the last day the key is to work, and rules of use. Outside: id, how to set up OpenCode, whom to write to when a key is lost, and links to the course page and to modlypass. The text is a LaTeX file that the admin can change; a Swedish one comes with it.
  * Spec: Each student begins on a new sheet, also when the text is longer, so that no key is on the back of another student's sheet.
  * Spec: It refuses keys.csv if others can read it, if an id or a key is there twice, or if a key is mistyped, and an address that is not HTTPS. The document is readable only by the admin, and no message shows a key.
  * Why: A key on paper leaves no copy in mail or a learning platform. The sheets have no names, so the program never sees who the students are, and a sheet that is found does not tell whose it is.
  * Comment: The last day is only printed. The gateway has no end date for keys: they work until the admin revokes them (UseCase: endCourse).
  * Comment: Built 2026-12-29 as slips/. A shared printer may keep a copy of what it prints.

* Feature: keySlips requires Feature: adminKeyCommand
* Feature: keySlips requires Data: keyList
* Feature: keySlips helps Goal: studentsUseCodingModels
* Issue: keyHandout relatesTo UseCase: createStudentKeys

* Issue: courseEnd has
  * Spec: What is missing for UseCase: endCourse, and what must be decided before the first course ends.
  * Comment: Decided 2026-12-29 by the teacher, who is responsible for the students' use towards the HPC centre: the list of students and ids, and the usage log, are kept for three months after the course and then deleted. To be able to answer for the use speaks for keeping it a while; privacy speaks for deleting it early.
  * Idea: revokeStudents has
    * Spec: Revoke only the keys whose ids are student ids, so that the keys of teachers and assistants still work; revoke-all takes every API key.
    * Comment: Built 2026-12-29 as api-key revoke-students.
  * Idea: logRetention has
    * Spec: A command, or a setting with a number of days, that removes old lines from the usage log, or only their network addresses.
    * Why: The log grows without limit, and an address is personal data also when the list of students is deleted.

* Issue: courseEnd relatesTo UseCase: endCourse

* Feature: failBan has
  * Spec: The gateway counts failed key checks (401) per client address. After too many in a short time (for example 10 in 10 minutes) the address is banned for a while (for example 1 hour, doubling for repeat offenders), answered with 429 without checking any key. Bans and their end times are logged; the admin page lists them and an admin can lift one. The rule is a pure function with unit tests, like the other access rules.
  * Why: Makes online guessing of keys useless and keeps scanners off the queue, so shorter student keys (Idea: shorterStudentKeys) stay safe.
  * Comment: Students behind one NAT share an address, so thresholds must tolerate a few typos from several students at once; a correct key from that address does not reset other addresses' counts. Could also be done outside the gateway with fail2ban on the gateway host reading the usage log.

* Feature: failBan requires Feature: apiKeys

* Issue: misuse has
  * Spec: Investigate how to discourage and handle unethical use of the model by a student, for example help with attacking systems or writing malware. The gateway does not log prompts, so content cannot be inspected; only metadata (key name, times, tokens, request counts) is seen.
  * Why: The service runs on HPC centre resources under their acceptable-use rules, and the teacher is responsible for the students' indirect use.
  * Comment: The risk is limited: the model is an open model anyone can download and run without restrictions, so the service adds free GPU time, not new capability; and the model runs without tools on the GPU node, so anything it suggests runs on the student's own machine. No content filtering (a model reading prompts) is planned: it would break the promise not to read prompts.
  * Idea: usageRules has
    * Comment: 2026-12-29: a first version is on the slips (Feature: keySlips), without a reference to the HPC centre's rules.
    * Spec: Short rules of use on the key slip and in the student setup repo's README, accepted when the key is received: course work only, key is personal, no attempts to attack or misuse systems, what is logged, and that breaking the rules revokes the key and may be reported under the university's rules; refer to the HPC centre's acceptable-use rules.
  * Idea: revokeAsSanction has
    * Spec: Revoking the key at once is the sanction, with the reason noted outside any repo.
  * Idea: usageAlerts has
    * Spec: The admin page flags unusual use per key from metadata only, for example far more requests or tokens than others, or steady use around the clock (a script or a shared key).
  * Idea: normativeSystemNote has
    * Spec: The gateway adds a short system message to each request stating that the service is for course work and must not be used to attack systems. Normative only, easy to bypass; adopt only if tests show it does not hurt the coding agents' tool calls or cost too much context.

* Issue: misuse relatesTo Feature: apiKeys
* Issue: misuse relatesTo Issue: toolCallParsing

* Issue: researchJobFeedback has
  * Spec: Investigate how the logs and results of research jobs at the HPC centre (model trials and quality tests with worker/vllm-trial.sh) reach the admin, and an agent helping the admin, without copying them by hand from a terminal.
  * Why: Today the admin logs in with two-factor authentication, submits each job and pastes its log back to the agent piece by piece. The submitting is short; the pasting is slow and loses lines, and a long run cannot be followed while the admin is away.
  * Comment: Decided 2026-12-20: logs flow one way only, from the job out to the gateway; nothing new may reach into the HPC centre. Considered and rejected, to keep the trust the HPC centre has given the project: (1) an agent reusing the admin's authenticated SSH session (a tmux session or an SSH control socket on the gateway host) to submit and watch jobs, which would let automation act on the admin's two-factor login and would give a compromised gateway host access to the HPC centre; (2) the gateway submitting jobs through a worker (admin page to websocket to worker to sbatch), which would turn a public web service into a way to run commands at the HPC centre. Jobs are still submitted only by the admin, by hand.
  * Idea: jobLogShipping has
    * Spec: A research job runs a small log shipper next to its work (for example the worker binary in a ship-log mode) that follows the job's log file and sends its lines over the worker's outbound websocket, authenticated with a worker key. The gateway appends them to one file per worker and job under its state directory and the admin page lists the logs and shows the end of each. The message type is send-only: the gateway answers with acknowledgements and never sends commands on this path.
    * Why: Removes the manual pasting without any new way into the HPC centre: the job already connects out, the same way a worker does.
    * Comment: Constraints: only authenticated workers may send, each into its own namespace; a size limit per log, a rate limit and a retention time (for example 30 days), so a runaway log cannot fill the gateway host; only research and operations logs are shipped, never conversation content (Goal: privacy), and the shipper sends only the file it is given; anything that looks like a key is masked before sending, in case a key ever reaches a log.
  * Idea: logReadOnlyKey has
    * Spec: The admin's workstation reads the shipped logs over SSH with a dedicated key that the gateway host accepts only with restrict and a forced command: a small script that allows only "list" and "tail <job id> [lines]", checks the job id against a strict pattern, reads only the log directory and runs as a user that can only read it. On the workstation, one fetch command uses that key, and an agent is allowed to run that command and not SSH in general.
    * Why: The restriction sits where the key is accepted, so even a confused or compromised agent holding the key can only read job logs; an admin reviewing it reads one short script.
  * Idea: researchViaGateway has
    * Spec: Run research on models as an ordinary client: the quality harness on the admin's workstation sends its requests with its own API key through the public path (web server, gateway, websocket, a worker with the vLLM engine at the HPC centre) and scores the answers on the workstation. The admin only starts the worker job, or nothing during a reservation when a worker runs anyway.
    * Why: Needs no new channel of any kind, since it is exactly the path students use, traceable to a key; every research run also tests that path under load; results are on the workstation at once, with no logs to copy.
    * Comment: Prerequisites: (1) the worker's vLLM engine (Idea: engineOption) and a per-request context cap in the gateway; (2) long requests through the web server and the gateway: a thinking answer can take minutes, so the timeouts must allow it or the harness streams; (3) model-written code runs on the workstation, so it needs a sandbox there as strong as at the HPC centre: decided rootless Podman (no root daemon; no network, read-only root, all capabilities dropped, memory, CPU and process limits), with the agent's own container commands denied in its settings (a guardrail; the boundary is the rootless container), and a coding agent such as OpenCode run only inside that sandbox, never directly on the workstation, because by default it writes files and runs commands without asking; (4) a research API key created and placed by the admin. Quality scores do not depend on the path; timings then include the web server, the gateway and the internet, so they are reported apart from timings measured on the GPU node. Research load competes with students during a course: a separate key, outside lab hours. With this, jobLogShipping is needed mainly for the worker's own start-up logs.

* Idea: jobLogShipping helps Goal: lowOperatingEffort
* Idea: logReadOnlyKey helps Goal: lowOperatingEffort
* Idea: researchViaGateway helps Goal: lowOperatingEffort
* Idea: researchViaGateway requires Idea: engineOption
* Issue: researchJobFeedback relatesTo Issue: vllmIntegration

## Releases

* Release: iteration0 has
  * Gist: Minimal viable gateway: a plain chat client on the teacher's laptop gets streamed answers from a coding model on an HPC GPU node through the gateway.
  * Constraints: Only the teacher uses it. No API keys, so the relay accepts requests from loopback only. SSH tunnels are opened by hand with the normal 2FA login.
  * Comment: Done 2026-11-27.
  * Feature: manualModelServer
  * Feature: personalTunnel
  * Feature: streamingRelay
  * Feature: probingHealth
  * Feature: loopbackOnlyRelay
  * Feature: backendConfig
  * Feature: chatClient
  * Test: chatRoundTrip

* Release: iteration1 has
  * Gist: One user with a real coding agent: the teacher's OpenCode on their own laptop does coding work with tool calls through the gateway.
  * Constraints: Only the teacher uses it. The laptop reaches the loopback-only gateway through an SSH tunnel to the gateway host. The connection to the HPC centre is unchanged from iteration 0.
  * Comment: Done 2026-11-29. The stretch goal vllmTrial moved to the course pilot, since it waits for vLLM to become available.
  * Feature: clientTunnel
  * Feature: metadataLog
  * Feature: infoPage
  * Feature: buildScript
  * Feature: sharedCode
  * Feature: warmUpRequest
  * Test: opencodeEndToEnd
  * Test: piEndToEnd
  * Test: baselineMeasurements
  * Test: nodeReachesGateway
  * Test: longContextLatency
  * Test: quantizedKvCache

* Release: iteration2 has
  * Gist: The worker connects out: the worker in the GPU job connects to the gateway over WebSocket as specified in PROTOCOL.md, so the gateway no longer needs an SSH tunnel into the HPC centre.
  * Constraints: Only the teacher uses it. The worker's connection carries prompts and the worker key, so it uses TLS. Exception until the HTTPS mapping exists: the worker may connect over plain HTTP directly to the gateway's port, with only the teacher's test prompts, a worker key that is replaced when HTTPS works, connections accepted only from the HPC centre's address range (checked by the gateway and by the gateway host's firewall), and the relay still loopback-only. After that, unencrypted worker connections from outside are refused.
  * Comment: Steps, in order: (1) concurrencyUtils, keyStore and Java 25; (2) serverFacade with the current HTTP relay moved onto it, all existing tests passing; (3) the WebSocket endpoint, the worker's WebSocket client, workerRouting and requestCancel, with gatewayWithFakeWorker and localOllamaWorker; (4) workerKeys and the address check; (5) webSocketSpike and workerReconnects from the HPC centre; (6) jobScript, then release 0.0.3 as a pre-release. Steps 1 to 4 need neither a GPU nor the reverse proxy. The protocol stays at version 1.
  * Feature: reverseWorker
  * Feature: workerProtocol
  * Feature: concurrencyUtils
  * Feature: serverFacade
  * Feature: workerRouting
  * Feature: requestCancel
  * Feature: keyStore
  * Feature: workerKeys
  * Feature: httpsExposure
  * Feature: jobScript
  * Test: gatewayWithFakeWorker
  * Test: localOllamaWorker
  * Test: webSocketSpike
  * Test: workerReconnects

* Release: iteration3 has
  * Gist: Several users: API keys, per-key limits and usage, tested with at least two OpenCode clients at the same time.
  * Constraints: Starts when the HPC centre has answered the policy and access questions (see Risks). Keys never travel over plain HTTP.
  * Feature: apiKeys
  * Feature: adminKeyCommand
  * Feature: perKeyConcurrency
  * Feature: fairQueue
  * Feature: tokenFairQueue
  * Feature: perKeyUsage
  * Feature: ollamaTuning
  * Feature: workerStatus
  * Feature: adminPage
  * Feature: keyOnLoopback
  * Feature: slotLimit
  * Feature: thinkingSetting
  * Feature: fakeModelServer
  * Test: twoClientsConcurrently
  * Test: greedyKey
  * Test: parallelSlots
  * Test: modelComparison

* Release: coursePilot has
  * Gist: Ready for about 25 students in study period 3 (January to March 2027).
  * Feature: offlineMessage
  * Feature: gettingStartedPage
  * Feature: keySlips
  * Feature: clientSettings
  * Feature: agentSkills
  * Feature: vllmTrial
  * Feature: keeper

* Release: later has
  * Gist: Ideas kept for after the pilot, not scheduled.
  * Comment: Decided 2026-12-29: the pilot does without budgets, key tiers, GET /me, messages to students and several workers, and keys are revoked in a terminal (Feature: adminKeyCommand), not on the admin page.
  * Feature: gpuSecondBudgets
  * Feature: keyTiers
  * Feature: meEndpoint
  * Feature: studentMessages
  * Feature: multiBackend
  * Feature: stickyRouting
  * Feature: adminActions
  * Feature: moreClientApis
  * Feature: decisionModels

* Release: iteration0 precedes Release: iteration1
* Release: iteration1 precedes Release: iteration2
* Release: iteration2 precedes Release: iteration3
* Release: iteration3 precedes Release: coursePilot
* Release: coursePilot precedes Release: later

## Iteration 0: minimal viable gateway

* Feature: manualModelServer has
  * Spec: Ollama with qwen3-coder:30b runs on an HPC GPU node in an interactive job, with a context length of at least 64k tokens, and reports 100% GPU in `ollama ps`.
  * Comment: Started by worker/start-interactive.sh. At LUNARC the pilot runs on the A40 nodes (gpua40).
  * Issue: misleadingExitCode has
    * Spec: After Ctrl-C the worker prints "ollama exited with code 137" and Slurm reports exit code 127 for the task, which looks like an error although the worker was stopped on purpose. The worker should recognise a requested stop, end Ollama cleanly and exit with 0 (or the conventional 130 for Ctrl-C).
    * Comment: Seen 2026-11-29. Cosmetic; nothing is lost.
    * Comment: 2026-11-30: the 127 came from the scala launcher script (Issue: signalLostInLauncher); with worker/exec-worker.sh Java is the task, so Slurm now reports the JVM's own code (143 after TERM, 130 after Ctrl-C, the conventional codes for a stop by signal). The worker now says "stopped; Ollama stopped too" after a wanted stop and reports Ollama's exit code only when Ollama ends by itself, then exits with 1.
  * Issue: javaHomeWarning has
    * Spec: Starting the worker on the HPC centre prints "JAVA_HOME environment variable is not set". Harmless now, because scala-cli chooses the JVM from the using jvm directive, but other tools may need JAVA_HOME, so set it properly. Do not point it into scala-cli's download cache, whose layout is internal and may change.
    * Comment: Options: load the centre's Java module in the start scripts (at LUNARC 2026-11-29: Java/21 and Java/27, the default, but no 25; scala-cli still runs our code on 25), or ask coursier for the path with cs java-home, which needs cs installed.
    * Comment: 2026-12-26: not harmless after all. The scala launcher prints the warning on stdout, where worker/exec-worker.sh reads the Java command line, so a job with the vLLM engine (which loads no module) ended at once with exit code 127. The script now skips lines before the path to java.
    * Idea: workerJar has
      * Spec: Build the worker to a jar in advance, on the login node, and start it in the job with java -jar. Then the job needs neither the scala launcher nor worker/exec-worker.sh, compiles and downloads nothing on the GPU node, and runs exactly the version that was built and tried.
      * Comment: Needs Java 25 or later at a stable path on the HPC centre, not scala-cli's download cache. The java command on LUNARC's login node is 27.0.1.1 (2026-12-26), which should run a jar built for 25 (not tried); check that the GPU nodes have the same. Otherwise a JDK unpacked in the user's home. To be looked at after the concurrency test.

* Feature: personalTunnel has
  * Spec: From the gateway host, an SSH tunnel through the HPC login node makes the model server reachable on a local port. The teacher enters the 2FA code once; SSH connection reuse (ControlMaster) keeps it open.
  * Comment: Iterations 0 and 1 only. Replaced by reverseWorker in iteration 2.

* Feature: streamingRelay has
  * Spec: A minimal Scala 3 server on the JDK (built-in HTTP server and HttpClient, virtual threads, no web framework) that forwards every request under /modlypass/v1/ to the configured backend and passes streamed replies back chunk by chunk, unbuffered and unchanged.
  * Why: The relay is the core of the gateway. Proving that streaming and tool calls pass through unchanged is the main feasibility question.

* Feature: probingHealth has
  * Spec: GET /modlypass/health probes the backend's model list and answers 200 with what it found, or 503 with the reason. It also reports version and uptime. It is public, so it reveals no internal details such as node names.

* Feature: loopbackOnlyRelay has
  * Spec: Until API keys exist, requests under /modlypass/v1/ are served only if they come from a loopback address; all others get 403.
  * Why: The gateway host has ports open to the internet. An open relay would let anyone spend the HPC allocation and would break the HPC centre's rules.

* Feature: backendConfig has
  * Spec: The backend base URL and the server's PORT are given on the command line or in a small config file, with a sensible default port. All endpoints live under the path prefix /modlypass so that a reverse proxy can map it without rewriting.

* Feature: chatClient has
  * Spec: A plain Scala command-line client that reads lines from standard input, sends the conversation to the gateway, and prints the streamed reply with time to first token and total time.
  * Why: Tests the whole chain without a coding agent in the way.

* Feature: streamingRelay requires Feature: backendConfig
* Feature: probingHealth requires Feature: backendConfig
* Feature: streamingRelay requires Feature: personalTunnel
* Feature: personalTunnel requires Feature: manualModelServer

* Feature: streamingRelay helps Goal: studentsUseCodingModels
* Feature: probingHealth helps Goal: honestAvailability
* Feature: loopbackOnlyRelay helps Goal: policyCompliance

* Test: chatRoundTrip has
  * Spec: The chat client on the teacher's laptop gets a streamed answer from the model on an HPC GPU node through the gateway.
  * Comment: Passed 2026-11-27: 47 tokens per second on the node, about 75 through the chain.

* Test: chatRoundTrip verifies Feature: streamingRelay

## Iteration 1: one user with OpenCode

* Feature: clientTunnel has
  * Spec: The teacher's laptop reaches the gateway, which accepts relay requests from loopback only, through an SSH tunnel to the gateway host, so the coding agent uses baseURL http://localhost:PORT/modlypass/v1.

* Feature: metadataLog has
  * Spec: One line per request in an append-only log: time, path, model, HTTP status, duration, time to first byte, and token counts when the backend reports them. No prompt or reply content.
  * Comment: Implemented 2026-11-28: key=value lines to the console and to ~/.local/state/modlypass/gateway.log (LOG, --log). Client-supplied values are reduced to safe characters so log lines cannot be forged. Token counts are read from the end of the reply. Open: for streamed replies, Ollama sends token counts only if the client asks for them (stream_options include_usage); whether the gateway should add that to requests is undecided, since it changes the client's request.
  * Comment: Checked 2026-11-29: both OpenCode and Pi ask for usage in streamed replies, so every logged request has token counts. The gateway does not need to change requests for these clients; perKeyUsage should still handle a reply without counts.

* Feature: infoPage has
  * Spec: GET /modlypass/ serves a public static page explaining what modlypass is, with a link to the repository.
  * Comment: Implemented 2026-11-28; names no hosts, nodes or users.

* Feature: buildScript has
  * Spec: build.scala in the repository root, run with scala-cli from anywhere inside or outside the repository, checks that Java 21 or later and scala-cli are installed, then runs the commands clean, compile and test (in that order) for all or the named projects, and prints a summary. Without commands it compiles and tests; `scala build.scala -- clean test` builds and tests from a clean state. The exit code is 1 if any step fails. Its argument handling has its own tests.
  * Comment: Later: a package command for runnable jars (scala-cli package --assembly). See Design: buildTool.

* Feature: sharedCode has
  * Spec: Code used by more than one of worker, gateway and client lives in common/src. A project includes it with `//> using file ../common/src` and also declares its dependencies. The tests in common/src run in every including project's tests. First content: the protocol messages of PROTOCOL.md.

* Feature: warmUpRequest has
  * Spec: After loading the model, the worker sends one real chat request with a prompt of a few thousand tokens and discards the reply, before it reports ready. It logs how long the warm-up took.
  * Why: On 2026-11-28 the first real request after loading took 25 s to the first token, while later requests, also fresh ones of 5,000 to 9,000 tokens, took under a second. Loading with an empty request is not enough.
  * Comment: Implemented (worker option --warm-up-tokens, default 4000, 0 turns it off; a failed warm-up stops the worker). Verified 2026-11-29 on an A100 40 GB: warm-up 1.9 s for 4,077 tokens; then the first request of a fresh OpenCode session had its first token after 0.8 s and the first real request (8,261 tokens) after 2.5 s, instead of 25 s.

* Feature: warmUpRequest helps Goal: studentsUseCodingModels

* Feature: vllmTrial has
  * Spec: vLLM serves the same model on a GPU node, and the relay works against it unchanged.
  * Comment: Stretch goal, whenever vLLM is available. Needed before the course to judge capacity. A vLLM module has been requested from the HPC centre; the official image via Apptainer is the fallback. On a 48 GB A40 the model must be quantized (FP8, or 4-bit AWQ or GPTQ); 16 bits do not fit. What is needed: Issue: vllmIntegration.

* Feature: ollamaTuning has
  * Spec: Worker options for the Ollama settings the context tests vary: number of parallel slots (OLLAMA_NUM_PARALLEL), KV cache type (OLLAMA_KV_CACHE_TYPE, which needs OLLAMA_FLASH_ATTENTION=1), next to the existing --ctx and --model. The worker prints the settings and the GPU memory in use after the warm-up.
  * Why: The investigation Issue: contextSize needs several settings per GPU job without editing code.
  * Comment: Not needed for the first measurements: environment variables set before the job starts reach Ollama (e.g. export OLLAMA_FLASH_ATTENTION=1 OLLAMA_KV_CACHE_TYPE=q8_0). Moved to iteration 3, where parallelSlots needs it.

* Feature: ollamaTuning relatesTo Issue: contextSize
* Feature: clientTunnel requires Feature: loopbackOnlyRelay
* Feature: metadataLog helps Goal: privacy
* Feature: metadataLog helps Goal: fairSharing
* Feature: buildScript helps Goal: lowOperatingEffort

* Test: opencodeEndToEnd has
  * Spec: OpenCode on the teacher's laptop, configured through clientTunnel as an OpenAI-compatible provider, completes a small coding task that needs tool calls (read a file, edit it, run a command), with replies streaming visibly.
  * Comment: Passed 2026-11-28 on an A40: file, edit and shell tools worked. First request of a session 25 s to first token (large system prompt and tool definitions), later turns about 0.4 s. Set the model's context limit in OpenCode's config to the model server's context length, or OpenCode assumes a much larger one.

* Test: piEndToEnd has
  * Spec: The same task with the Pi coding agent, configured as a custom provider with api openai-completions, as a second client of the same API.
  * Comment: Passed 2026-11-28 on an A40: write and bash tools, all instructions followed. First request (about 5,000 tokens) had its first token after 0.7 s, so OpenCode's slow first request was most likely a cold start, not prompt size. Set contextWindow and maxTokens for the model in Pi's models.json.

* Test: baselineMeasurements has
  * Spec: Record time to first token and tokens per second for a short prompt and for a prompt near 32k tokens, GPU memory use, and model load time. These numbers set the capacity assumptions for later iterations.
  * Comment: Short-prompt numbers and load time were recorded in iteration 0. The long-prompt numbers are in longContextLatency.

* Test: nodeReachesGateway has
  * Spec: From a GPU node in a running job, a plain HTTP request to a throwaway server on an open port of the gateway host gets an answer. A timeout means something blocks connections from GPU nodes to the gateway host.
  * Why: Iteration 2 assumes that GPU nodes can open connections to the gateway host; nothing has tested that yet.
  * Comment: Passed 2026-11-28 from an A40 node at LUNARC.

* Test: longContextLatency has
  * Spec: With --ctx 131072, measure time to first token and tokens per second for prompts of about 8k, 32k, 64k and 100k tokens, for the first request and for a follow-up that repeats the same conversation plus one turn. Record GPU memory with nvidia-smi.
  * Why: Shows whether long contexts are usable for students in practice, and how much Ollama's reuse of a computed prefix saves on the next turn of an agent.
  * Comment: Measured 2026-11-29 on an A100 40 GB with qwen3-coder:30b, using the warm-up as a 64,845-token prompt: 23.5 s from scratch (about 2,760 tokens/s), so about 12 s for 32k and 35 to 40 s for 100k. GPU memory 24.8 GB at 64k and 31.2 GB at 128k, so each 64k of 16-bit KV cache costs about 6.4 GB and the weights about 18.4 GB. In an ongoing agent session later turns took 0.4 to 0.8 s at 5k to 10k tokens, because Ollama reuses the computed prefix. Still to measure: follow-up turns near 100k.

* Test: quantizedKvCache has
  * Spec: Run longContextLatency again with OLLAMA_KV_CACHE_TYPE=q8_0, then do the opencodeEndToEnd task with a long conversation. Compare GPU memory, speed and whether the task still succeeds.
  * Comment: Measured 2026-11-29 on an A100 40 GB at 128k: GPU memory 25.5 GB instead of 31.2 GB (KV cache 6.5 GB), but the 64,845-token prompt took 30.2 s instead of 23.5 s (about 22% slower). On a 48 GB A40 that would mean about four 128k conversations at 8-bit against two at 16-bit. Quality with a long coding session is still to check, in modelComparison.

* Test: longContextLatency relatesTo Issue: contextSize
* Test: quantizedKvCache relatesTo Issue: contextSize
* Test: nodeReachesGateway verifies Feature: reverseWorker
* Test: opencodeEndToEnd verifies Goal: studentsUseCodingModels
* Test: piEndToEnd verifies Design: clientApi
* Test: baselineMeasurements verifies Goal: fairSharing

## Iteration 2: the worker connects out

* Feature: reverseWorker has
  * Spec: A worker in the GPU job opens a WebSocket connection from the HPC centre to the gateway and relays requests to the model server on the node's loopback. The gateway needs no login at the HPC centre and GPU nodes need no open ports. The worker reconnects with backoff when the connection is lost.
  * Why: The SSH tunnel needs the teacher's 2FA on every reconnect and dies when the job ends. Suggested by the HPC centre.

* Feature: workerProtocol has
  * Spec: JSON messages over WebSocket as specified in PROTOCOL.md: separate message types per direction, request ids, streamed chunks, cancel, heartbeat, close codes, negotiated version. Both sides use the messages in common/src.
  * Comment: The gateway moves from the JDK HTTP server to Jetty 12 (see Design: serverLib). The worker uses the JDK's own WebSocket and HTTP clients, so it needs no new library. The JDK WebSocket allows one send at a time, so one sender thread takes the worker's outgoing messages from a queue.

* Feature: concurrencyUtils has
  * Spec: Thin Scala wrappers in common/src/Concurrent.scala around the JDK's concurrency classes, only those the gateway and worker use: start a virtual thread; a first-in-first-out queue with a maximum size (an add that can be refused) and a take with a time limit; a concurrent key-value map; a counter. The JDK objects stay private inside the wrappers.
  * Comment: Adapted from an earlier Apache-2.0 project, credited in the source file. The fair queue of iteration 3 is one such queue per key, served in turn, rather than a priority heap, because a key's share changes while its requests wait.

* Feature: serverFacade has
  * Spec: A thin Scala facade in gateway/src/Server.scala over Jetty 12 with only what the gateway uses: routes for GET and POST, a reply that can be streamed in pieces, a WebSocket endpoint with handlers for open, text and close, the client's address and the request headers as plain Scala values, start and stop. Handlers run on virtual threads. No Jetty types outside this file.
  * Why: The gateway code stays easy to read for a Scala programmer, tests can start the server in-process, and a different server would mean rewriting one file.

* Feature: workerRouting has
  * Spec: A request goes to a connected worker with a free slot, the least busy first; a worker gets at most as many requests at once as the slots in its hello. If no worker is connected, the backend URL (the SSH tunnel of iterations 0 and 1) is used as a fallback. Requests that find no free slot wait in a first-in-first-out queue in the gateway, at most about 20 requests and about 5 minutes, after which the client gets 503 with a clear message. If a worker is lost in the middle of a reply, that reply ends with an error (PROTOCOL.md, sequence 4); waiting requests wait for another worker. Health is ok when at least one worker is connected or the fallback works, and shows the number of workers and the queue length.
  * Why: Waiting in the gateway rather than in the model server makes waiting requests cheap to cancel, shows the queue length, and gives one place where the fair queue of iteration 3 replaces the first-in-first-out queue. Several workers from the start are the base for multiBackend.
  * Issue: modelSwitching has
    * Spec: A request for a model the worker has not loaded makes Ollama unload the loaded model and load the requested one, which takes 30 to 70 seconds on an A40, and every other request waits meanwhile. With a class sharing a few GPUs, one student choosing another model in the menu would stall everyone, twice: once to switch, once to switch back.
    * Comment: Seen 2026-11-30, the first test through the worker path: OpenCode asked for its last-used model (qwen3.6) for the session title while the worker had qwen3-coder loaded; first token after 71 s, then 36 s for the switch back. Two models of about 25 GB each do not fit together on a 48 GB GPU. Workaround on the client: set model and small_model in opencode.json.
    * Idea: routeByModel has
      * Spec: A worker serves only the model in its hello. The gateway sends a request only to a worker serving the requested model, and otherwise answers at once with a clear error naming the models that are served now. GET /v1/models lists only those models, so clients show only what works.
      * Comment: To investigate: whether OpenCode and Pi handle such an error well, and whether the worker should also refuse other models itself, in case a request reaches it another way.

* Feature: requestCancel has
  * Spec: When a client goes away during a reply, the gateway sends cancel for that request and frees the slot at once. The worker stops its request to the model server and answers with end or failed. A waiting request whose client goes away is removed from the queue.
  * Why: Otherwise the GPU keeps generating an answer nobody reads while others wait.
  * Comment: Improved 2026-12-26 after a review with failing tests: the web server does not tell a busy handler that its client has left, so a request whose user pressed stop stayed in the queue (up to 5 minutes) or kept its slot until the first token, and with a cap per key it blocked that user's next requests. The gateway now looks at the client's connection every second while it waits, in the queue and for the model, and then leaves the queue or cancels on the worker. To check behind the reverse proxy, which must close its connection to the gateway when the client leaves.

* Feature: keyStore has
  * Spec: One store for all secrets the gateway accepts, each with a kind (worker key or API key), a name and a creation date. Keys are 32 random bytes written as text with a prefix per kind (mpw_ for worker keys, mpk_ for API keys), shown once when created. The gateway stores only a SHA-256 hash, in a file readable only by its owner, compares in constant time, and reads the file again at each connection attempt so a revoked key stops working at the next reconnect. Admin commands create, list and revoke keys.
  * Why: Worker keys and the API keys of iteration 3 need the same handling. The word token is kept for model tokens.
  * Comment: SHA-256 is enough because keys are long and random; slow password hashing is only needed for secrets people choose.

* Feature: workerKeys has
  * Spec: A worker authenticates with its worker key in the Authorization header of the WebSocket upgrade. One long-lived key per worker identity, not per job. On the HPC side the key is in a file that the worker refuses to use if others can read it. The gateway checks, in order: TLS (or the plain-HTTP exception in iteration 2), that the address is in the HPC centre's ranges (a setting; behind the reverse proxy the forwarded address is used only when the connection comes from the proxy, also a setting), and the key. A failed check gets 403 (address) or 401 (key) without further details, as in PROTOCOL.md; the gateway logs time, address and which check failed, never the key.
  * Why: A fake worker would receive students' prompts.
  * Comment: Admin command on the gateway host: worker-key new, list and revoke.
  * Comment: Implemented 2026-11-29. A key is required always, also from loopback, because other users on the gateway host could otherwise register a worker and receive prompts. Gateway settings: KEYS (the key store), WORKER_NETS (networks besides loopback; empty means loopback only), TRUSTED_PROXY (the reverse proxy whose forwarded address and protocol are believed; only the last X-Forwarded-For entry counts), PLAIN_WORKERS (true only until HTTPS works). The rules are pure, in gateway/src/Access.scala, compiled in safe mode. The worker refuses a key file that others can read.

* Feature: httpsExposure has
  * Spec: The gateway is reachable over HTTPS through the department's nginx, with buffering off and long read timeouts so streaming works, for both coding agents and workers (WebSocket).
  * Comment: Planned mapping: its own host name to the gateway's port with the path unchanged, so public and tunnel URLs differ only in the host. The gateway listens on all interfaces with BIND 0.0.0.0 (the relay stays loopback-only), and redirects / to the info page. Requested 2026-11-28.
  * Comment: Done 2026-12-01 for both. Workers connect with wss:// through the reverse proxy (WebSocket upgrade passed without changes to the proxy; the gateway's pings every 20 s keep the connection under the proxy's idle timeout); plain workers are off and the gateway port is reachable only from the proxy. Checked end to end on an A40: a coding agent at home over HTTPS with its own API key, no tunnel, to the gateway, over wss to the worker, and back; and a gateway restart, after which the worker reconnected within 2 s.

* Feature: serviceSandbox has
  * Spec: In production the gateway runs as a systemd service under an unprivileged system user (no login, no password, no sudo), with no access to home directories, a read-only system, write access only to its own state directory, a memory cap, restart on failure and start at boot. Its code is owned by root. Key admin runs as that user against the service's key store.
  * Why: A hole in the gateway must not give the teacher's account or the other services on the gateway host.
  * Comment: Implemented 2026-12-01 in deploy/ (modlypass.service, setup-service.sh, deploy.sh, keys.sh); README section "Running the gateway as a service".

* Feature: jobScript has
  * Spec: A thin script that submits the worker as a batch job with sbatch, using the same settings file as the interactive start (account, partition, time, one GPU, 8 cores), plus the gateway URL and the worker key file. Output goes to a log file per job. Slurm signals the job two minutes before its time limit; the worker then closes its connection with close code 1000 (normal close at the end of a job, PROTOCOL.md) and the gateway stops sending it requests. The interactive start stays for debugging.
  * Comment: At LUNARC on the A40 nodes (gpua40), possibly on an A40 reserved for the course; the A100 nodes are busy with production jobs. Choosing the partition from the current queue can be done in Scala in the worker rather than in bash.
  * Comment: Written 2026-11-29: worker/submit.sh (settings, refuses to submit without an account or a gateway URL) and worker/job.sbatch (runs the worker as a job step with srun, so that the early SIGTERM reaches it). Checked on the teacher's machine with stand-ins for sbatch and srun (all arguments arrive unchanged) and by stopping a local worker with SIGTERM (the gateway saw close code 1000). Still to check on the HPC centre: that Slurm's signal reaches the worker in the job step. A worker without a key file stops at once with a hint, instead of retrying for the whole job.
  * Issue: signalLostInLauncher has
    * Spec: Slurm's early SIGTERM must reach the JVM that runs the worker, and the worker must close its connection normally before the time limit even if the signal is lost, so that the gateway never sends requests to a worker that is about to be killed.
    * Comment: Seen 2026-11-30 in a 6-minute test job on an A40: at the signal nothing happened; the worker kept its connection and answered pings until Slurm killed it at the time limit, and the gateway saw close code 1006 two and a half minutes late. Cause, reproduced on the teacher's machine: the scala launcher is a bash script that starts Java as a child process and traps TERM, and bash runs a trap only after the child has ended, so the signal stopped at the launcher. The same launcher exits with 127 when stopped, which also explains the exit code in Issue: misleadingExitCode. Ctrl-C works in the interactive job only because the terminal signals the whole process group.
    * Comment: Checked 2026-11-30 in a new 6-minute job: Slurm's TERM came at 19:45:41 (about 2 min 19 s before the limit), reached the JVM (task exit code 143, terminated by TERM) and the gateway saw close code 1000. The safety net was not needed that time; it had found the end time and would have stopped the worker 19 s later.
    * Comment: Fixed 2026-11-30: worker/exec-worker.sh asks scala-cli for the Java command line (scala run --command) and execs it, so Java is the process Slurm signals (checked locally: TERM ends the worker at once, through its shutdown hook). As a safety net the worker asks squeue for the job's end time and stops by itself two minutes before it.
  * Comment: Iteration 2: started by hand, default time 8 hours. Scheduled service hours, finishing replies before closing, and handing over to the next job without a gap belong to the course pilot. At 8 cores for 14 hours a day the service needs about 3,400 core-hours a month if jobs are charged per requested core; waiting in the queue is the bigger risk.

* Feature: keeper has
  * Spec: A script on the HPC login node (worker/keeper.sh) sees to it that one worker job runs and a next one waits in the queue until a given time, the end of the reservation. The next one starts when the present one ends or crashes (Slurm's dependency singleton, so never two at once). Between its looks at the queue nothing runs on the login node: it schedules its next run with the Unix command at.
  * Spec: Jobs are given time limits that make them end at a set time at night, since loading the model takes minutes, and that never go beyond the given time, since Slurm does not start a job that would outlast its reservation.
  * Spec: When squeue does not answer it does nothing. When jobs crash again and again it submits at most one an hour, after four in a day.
  * Why: Only the admin can submit jobs, with two factors. Without this a crash at night means no model until the admin is awake.
  * Why: With one GPU in the reservation a new job cannot connect before the old one ends, as Idea: startFromAdmin suggested. A waiting job also starts sooner after a crash than one submitted at the keeper's next run.
  * Comment: Built 2026-12-29. Tested with a fake Slurm with one GPU and a clock of its own (KeeperTest), through a whole course of ten weeks with a crash in the daytime and five hours when every job crashed. Not tried at the HPC centre.
  * Comment: Not built: it does not notice a job that runs with a worker that hangs, and it tells nobody when it gives up, except in its log and by the health page showing no worker.

* Feature: keeper requires Feature: reverseWorker
* Feature: keeper helps Goal: lowOperatingEffort

* Feature: reverseWorker requires
  * Feature: workerProtocol
  * Feature: workerKeys
  * Feature: workerRouting
  * Feature: httpsExposure
* Feature: workerProtocol requires
  * Feature: sharedCode
  * Feature: concurrencyUtils
* Feature: workerRouting requires
  * Feature: serverFacade
  * Feature: concurrencyUtils
* Feature: requestCancel requires Feature: workerRouting
* Feature: workerKeys requires Feature: keyStore
* Feature: apiKeys requires Feature: keyStore
* Feature: reverseWorker helps Goal: lowOperatingEffort
* Feature: reverseWorker helps Goal: honestAvailability
* Feature: reverseWorker helps Goal: policyCompliance
* Feature: workerKeys helps Goal: privacy
* Feature: requestCancel helps Goal: fairSharing
* Feature: workerRouting helps Goal: fairSharing

* Test: gatewayWithFakeWorker has
  * Spec: An automatic test that starts the gateway through the server facade and a fake worker in the same program. The fake worker connects over WebSocket and answers with a few fixed chunks. Checks: a streamed request goes through; a request is cancelled when its client goes away; a request waits when all slots are busy, and gets 503 when the queue is full; a wrong key gets 401. Runs with the build script, without a GPU or model server.
  * Comment: Passes (2026-11-29), including the key checks (no key, a wrong, revoked or API key gives 401; an unreadable key store gives 503; the log never holds a key): GatewayWorkerTest (a fake worker speaking the protocol by hand) and WorkerLinkTest (the real worker link against the real gateway and a fake model server: streaming, an error status passed on, model server down gives 502, cancel stops the model server's reply, reconnect after a gateway restart, pings answered, normal stop).

* Test: localOllamaWorker has
  * Spec: By hand on the teacher's machine: the real worker connects to a local gateway and relays to a local Ollama with a small model; OpenCode works through it as in iteration 1.
  * Comment: Passed 2026-11-29 with curl (OpenCode still to try): the worker in attach mode (--attach, using an Ollama that already runs) against a local gateway; a streamed reply with token counts; a long answer cut off by the client stopped in Ollama (the next request had its first token after 0.9 s); the worker retried until the gateway was up, and got 1001 and reconnected when the gateway stopped.

* Test: gatewayWithFakeWorker verifies Feature: workerRouting
* Test: gatewayWithFakeWorker verifies Feature: requestCancel
* Test: gatewayWithFakeWorker verifies Feature: workerKeys
* Test: localOllamaWorker verifies Feature: reverseWorker

* Test: webSocketSpike has
  * Spec: The first step of iteration 2: a minimal WebSocket client on a GPU node connects through the department's nginx to a minimal endpoint on the gateway host, exchanges messages, and stays connected through at least ten minutes without traffic other than pings.
  * Comment: Until the nginx mapping exists, over plain HTTP directly to the gateway host under the exception in the iteration 2 constraints.
  * Why: Firewalls and proxies may refuse the WebSocket upgrade or cut idle connections; better to know before building the real worker connection.

* Test: webSocketSpike verifies Feature: reverseWorker

* Test: workerReconnects has
  * Spec: With the worker connected out, a streamed request works as in iteration 1. After a gateway restart the worker reconnects by itself. When the job ends, health turns to 503 within a minute. A request the client cancels stops on the model server: start a long answer, cancel it in OpenCode, and check with nvidia-smi that GPU use drops within a few seconds.

* Test: workerReconnects verifies Feature: reverseWorker

## Iteration 3: several users

* Feature: apiKeys has
  * Spec: Every request must carry a valid key in the Authorization header. Only a hash of each key is stored. A key can be revoked.
  * Comment: Uses the keyStore of iteration 2 with the kind API key; a worker key is never accepted for API requests, nor an API key for the worker connection.
  * Comment: Implemented 2026-11-30. Through the trusted reverse proxy a request must have come in over HTTPS (X-Forwarded-Proto) and carry a valid API key (401 otherwise); plain HTTP from the network gets 403, so keys never travel unencrypted. On loopback (the teacher's SSH tunnel) no key is needed, but a text that looks like a key is checked, so a wrong key shows at once. The metadata log records the key's name (user=...) and the real client address. The rule is pure, Access.checkApiOrigin in safe mode.

* Feature: keyOnLoopback has
  * Spec: Require a valid API key also for requests on the gateway host's loopback, so that every model request is tied to a key name. The info page, health check and admin login are unchanged.
  * Why: Without it, any program or user on the gateway host can use the model without a key, unseen in the per-key log, and outside per-key limits and the fair queue.
  * Comment: Optional for iteration 3, after consideration (2026-12-01): a small change (drop the loopback exemption in Access.checkApiOrigin), but not a big risk while the gateway host has a single user and its other services are sandboxed. It matters once perKeyConcurrency and fairQueue exist, since a keyless route would bypass them. Cost: local clients and the SSH-tunnel route need a key file too.

* Feature: adminKeyCommand has
  * Spec: An admin command creates, lists, rotates and revokes keys, one active key per user. A revoked key stays in the store, marked with the time it was revoked.
  * Spec: One command revokes all keys of one kind (revoke-all), so that every student key can be stopped at once in an emergency while the workers and the admin page keep working. Without --yes it only tells how many keys it would revoke. The store as it was is kept in a copy, to undo a mistake.
  * Comment: revoke-all built 2026-12-26. The gateway reads the store at each request, so no restart is needed; requests already running or queued finish. The commands that change the store lock it, so a key made at the same moment is not lost and cannot bring revoked keys back.

* Feature: perKeyConcurrency has
  * Spec: At most a configurable number of requests in flight per key (MAX_PER_KEY, default 2), also when the model has free slots. Further requests wait, at most MAX_WAITING_PER_KEY (default 8) per key; beyond that a request is refused at once with 429, so that one key cannot fill the queue. A key with nothing in the queue may always join it, also when the queue as a whole is full (100), so that many greedy keys together cannot shut a student out.
  * Comment: Built 2026-12-26. The default was 1 in the plan; 2 because OpenCode sends two requests at once when a session starts (the first answer and the session title), seen in the load test's dry run.
  * Comment: Requests without a key (loopback only) have no cap and count as one key in the fair queue, so load tests over an SSH tunnel work as before (see Feature: keyOnLoopback). The model list (GET) is treated the same way, so that a coding agent can start while its user's requests run.

* Feature: fairQueue has
  * Spec: Waiting requests are served in turn between keys, not first come first served. A free slot goes to the key with the fewest requests in flight, then to the one whose last turn was longest ago; within a key the oldest request goes first.
  * Why: Measured with the fake model server before the change (4 slots, one greedy key and four keys with one request at a time): with 12 requests at once the greedy key got 75% of the reply tokens and the others waited 6 s for their first token; with 30 it filled the queue and one of the others got no answer at all.
  * Comment: Built 2026-12-26 as a pure rule, Routing.nextInLine, in safe mode. The same measurement after the change: about 20% of the tokens for each of the five keys, the ordinary keys' median wait for the first token 0.6 to 0.8 s, and as many tokens in total as before. A turn is one request, whatever its length, so a key with long prompts still got more of the GPU, until Feature: tokenFairQueue.

* Feature: tokenFairQueue has
  * Spec: Of the keys that wait with equally few requests in flight, the one that has used the least lately gets the free slot. What a request costs is counted in tokens with weights: a reply token 12, a new prompt token 1, a prompt token from the model server's prefix cache 0.1. What a key has used is half forgotten after each minute. If the reply has no token counts, for example since the student stopped it, the cost is guessed from the length of the request and the number of pieces in the reply.
  * Why: With turns only (Feature: fairQueue) a key with long replies or long prompts gets more of the GPU than the others.
  * Comment: Built 2026-12-29 as pure rules in safe mode (Cost, Routing.nextInLine). The weights come from a measurement with qwen4 on an A40: about 5900 new prompt tokens read per second, and about 490 reply tokens written per second. If the model server does not say how much was cached, 95% is assumed, as measured with OpenCode.
  * Comment: Measured with the fake model server, the real gateway and worker, 4 slots, 60 s: one key with 6 requests at once and replies of 500 tokens, and seven keys with one request at once and replies of 100. The greedy key's share went from 28% to 13% of the reply tokens, as much as each of the others, and the total was the same (10,900 and 11,200).
  * Comment: One minute was chosen by simulation (FairQueueSim): longer memory was no fairer, but a key that had worked alone then waited up to 14 minutes when the class came, against 2.5 minutes.
  * Comment: Nothing is held back: a slot that nobody else waits for goes to whoever asks, up to MAX_PER_KEY. So when few are active, a greedy key can still get more than the others. To try with vLLM on a GPU: that the cached tokens are reported (--enable-prompt-tokens-details, which the worker now sets).

* Feature: tokenFairQueue requires Feature: fairQueue
* Feature: tokenFairQueue helps Goal: fairSharing

* Feature: slotLimit has
  * Spec: A gateway setting (MAX_SLOTS) for the most requests one worker gets at once, also if the worker offers more.
  * Why: How many requests a model server handles well is known only after measuring, and the gateway can be restarted in seconds while a worker job may wait hours in the queue. It also makes requests queue in tests of the fair queue.

* Feature: thinkingSetting has
  * Spec: A gateway setting (THINKING) says whether the model may think before it answers. With off, thinking is turned off in every chat request, whatever the client asks for. With client (the default) each request decides. In both cases reasoning_effort is dropped from a request with thinking off.
  * Why: The coding agent OpenCode sends reasoning_effort on its own at the start of a session, and vLLM refuses that together with thinking turned off (HTTP 400, "conflict thinking settings"). Students would meet that error. With off, a student needs no setting for it, and nobody takes many times more GPU time than the others by letting the model think.
  * Comment: Built 2026-12-29. Tested with OpenCode itself and the fake model server, which refuses the same contradiction: one request in four got 400 before the change, and none after it, also without any setting for thinking in OpenCode. To try with vLLM in the next job on a GPU.

* Feature: fakeModelServer has
  * Spec: A program that answers like an OpenAI-compatible model server but has no model and needs no GPU: it lists one model, streams invented replies, and refuses, with the same kind of error as vLLM, a request longer than its context limit and one that turns thinking off but has reasoning_effort. Settings: tokens per second for one reply and for all replies together, prompt tokens read per second, requests worked on at once, reply length, context limit. It listens on loopback only.
  * Why: Lets the queue rules be tested with many clients before there is time on a GPU, and gives the same load every time.
  * Comment: Built 2026-12-26 as loadtest fake-model (Design: testWithoutGpu). The timing is a pure function with time as an argument (GpuSim), so its tests, and later tests of the queue rules, need no waiting. Tried locally with the real gateway and a worker with 4 slots: of 8 requests at once, 4 waited for the first 4 to finish.
  * Comment: The default speeds are guesses until measured on a real GPU. Not imitated yet: a shared KV cache that fills up, and reuse of an earlier prompt (prefix cache).

* Feature: perKeyUsage has
  * Spec: The metadata log records the key's owner and how long each request waited in the queue, and usage can be summed per user.
  * Comment: Built 2026-12-26: the command usage [--since DATE] prints one line per key name: answered, cut (stopped by the user, or ended too early), refused and failed requests, prompt and reply tokens, seconds a worker slot was held (without the wait), and median and longest wait. It reads only the metadata log. With a model server that works on many requests at once, slot seconds are not GPU-seconds (Issue: fairMeasure).

* Feature: workerStatus has
  * Spec: Each worker sends a status message over its gateway connection about every 30 seconds: GPU use and memory, the loaded model and context length, the Slurm job's id and end time, the project user's own jobs in the queue (running and waiting, with expected start), requests served and uptime. The gateway keeps the latest status per worker. Never prompt or reply content, never other users' jobs.
  * Why: The teacher sees the state without a terminal on the HPC centre, which needs a login with two-factor authentication.
  * Comment: A new message type needs a new protocol version (PROTOCOL.md rule 3, Design: protocolEvolution), so this is version 2; the gateway keeps accepting version 1 workers, which send no status. Pushed by the worker rather than asked for by the gateway, so no new request path is needed and the values are always fresh.
  * Comment: Implemented 2026-11-30. GPU use every 30 seconds; the Slurm queue at most every 5 minutes, to spare the Slurm controller. Compatibility tested both ways: a version 1 worker with the new gateway (welcomed as 1, requests work, a status from it is a protocol error), and a version 2 worker with a gateway that speaks only version 1 (welcomed as 1, sends no status). Still to check on the HPC centre with the next job.

* Feature: adminPage has
  * Spec: A read-only page on the gateway for the teacher, usable on a phone: connected workers with node, GPU, model, busy slots, job end time and latest status; the queue length; waiting jobs on the HPC centre; the latest requests from the metadata log (time, model, tokens, time to first token, never content); errors and refused workers.
  * Spec: Login with an admin key (kind admin, prefix mpa_, in the keyStore, only its hash stored). An ordinary, recognisable login form with a user name (the key's name) and a password (the key), so that browsers and password managers offer to save it and fill it in later, also on a phone; after login a session cookie (HttpOnly, Secure, SameSite=Strict) that expires; a limit on failed attempts per address; logout. The page never shows keys.
  * Why: The page becomes public through the reverse proxy, so it needs its own login, and the teacher must be able to check the service from anywhere during the course.
  * Comment: Implemented 2026-11-30 at /modlypass/admin: Admin.scala (sessions, attempts, key store), AdminAuth.scala (pure rules, safe mode), AdminPage.scala (pure HTML, every value escaped, no scripts; reloads itself every 30 seconds). Reachable like the API: on loopback, or through the reverse proxy over HTTPS. Revoking the admin key ends its sessions. Failed logins are logged without the typed user name, which might be a password typed into the wrong field. Sessions live in memory, so a gateway restart means logging in again.
  * Comment: Boundary: the gateway cannot start or cancel jobs on the HPC centre; that needs a login with two-factor authentication, and the gateway must not hold such credentials. An empty worker list means: start a job.

* Feature: adminActions has
  * Spec: Actions from the admin page: take a worker out of rotation (it finishes its replies, then gets no new requests), revoke a key, empty the queue. Each action needs a fresh form token against forged requests and is logged.
  * Comment: After adminPage has proven itself in read-only form.
  * Idea: workerControl has
    * Spec: Two more actions on a connected worker, sent over its existing link: stop its job (the worker closes with 1000 and exits, so the Slurm job ends), and switch its model (the worker restarts the model server with another model, warms it up and says hello again with the new model). Each is a new message from the gateway to the worker, so it needs a new protocol version (PROTOCOL.md rule 3); older workers do not get the buttons.
    * Why: Today stopping a job or changing model needs a terminal at the HPC centre; the teacher should be able to do it from the phone during a lab.
  * Idea: startFromAdmin has
    * Spec: Start a worker job from the admin page when none runs. Constraint: the gateway never holds a login at the HPC centre (logins there also need two factors). Possible way: a small keeper script on a login node, run with the Unix `at` command (it schedules its next run itself), asks the gateway every few minutes, over an outgoing HTTPS request with the worker key, whether a job is wanted and with which model and partition, and submits it if so. The admin page only sets the wish. The same script can resubmit the worker job before its time limit ends (e.g. a 7-day maximum in a reservation) or after a crash: start the new job, wait until it has connected, then cancel the old one.
    * Comment: The HPC centre prefers `at` to Slurm's scrontab for this (meeting 2026-12-14). An `at` job lives on one login node: note which, and what happens when it reboots. The same mechanism could start jobs at lab hours by a schedule.
  * Idea: jobProgress has
    * Spec: The gateway follows a worker job from submission to ready, so that nobody has to poll the queue: waiting (with the estimated start), started (on which node), loading the model, ready. While the job waits there is no worker to report, so a small script on a login node, preferably the keeper script of startFromAdmin, sends the state and the queue's estimated start every few minutes over an outgoing HTTPS request with the worker key. Once the job runs, the worker connects at once, before the model server is up, and reports its node and that the model is loading, and then that it is ready. The admin page shows the state, and the message that no model is running can say when one is expected.
    * Why: Today a person polls the queue in a terminal at the HPC centre, and a worker that loads its model for minutes looks the same as no worker.
    * Comment: Idea from 2026-12-28. A worker that is connected but not ready is a new state, so it needs a new protocol version (PROTOCOL.md rule 3), and the gateway must send it no requests. The estimated start is a guess by the queue and can move both ways. Only the project user's own jobs are reported, as in workerStatus.
    * Comment: The worker's part was built 2026-12-28 (protocol version 3, message ready): the worker connects when its job starts, health counts it as loading, the admin page shows it, and clients are told that the model is being loaded. Compatibility is tested with workers of version 1 and 2, and with a gateway that speaks only version 2: the worker then stays away until the model is ready. Not built: the script on the login node that reports the queue. Still to try in a short job on a GPU node.

* Feature: workerStatus helps Goal: lowOperatingEffort
* Feature: adminPage helps Goal: lowOperatingEffort
* Feature: adminPage requires
  * Feature: keyStore
  * Feature: workerStatus
* Feature: adminActions requires Feature: adminPage
* Feature: perKeyConcurrency requires Feature: apiKeys
* Feature: fairQueue requires Feature: perKeyConcurrency
* Feature: perKeyUsage requires Feature: apiKeys

* Feature: apiKeys helps Goal: policyCompliance
* Feature: fairQueue helps Goal: fairSharing
* Feature: fakeModelServer helps Goal: fairSharing
* Feature: perKeyConcurrency helps Goal: fairSharing
* Feature: perKeyUsage helps Goal: fairSharing

* Test: twoClientsConcurrently has
  * Spec: Two OpenCode instances with different keys work at the same time. Neither is blocked for long, a request without a valid key is refused with 401, and usage is reported per key.

* Test: greedyKey has
  * Spec: One key with many requests at once and several keys with one each ask for answers without pause (loadtest share). Every key gets about the same part of the reply tokens, no ordinary key is refused, and the total is no lower than without the fair queue.
  * Comment: Class-sized runs 2026-12-26 with the fake model server, 25 keys and 20 slots: with 3 greedy keys (10 requests at once each) no ordinary key was refused and their median wait was about 1 s. With 15 greedy keys the full queue shut out ordinary keys (one got no answer at all), which led to the rule that a key with nothing in the queue may always join it.
  * Comment: Passed 2026-12-26 with the fake model server. Run on one A40 the same day with 4 slots (Feature: slotLimit): the greedy key got 35 %, not the expected 20 %, before Feature: tokenFairQueue. To do again on the GPU with that queue.

* Test: twoClientsConcurrently verifies Goal: fairSharing
* Test: greedyKey verifies Goal: fairSharing
* Test: greedyKey requires Feature: fakeModelServer

* Test: parallelSlots has
  * Spec: With OLLAMA_NUM_PARALLEL 1, 2 and 4 at the context length chosen from longContextLatency, run 1 to 4 scripted agent-like clients at the same time and record GPU memory, time to first token, tokens per second per client, and how often a client's earlier prefix is still reused.
  * Why: Shows how many students one A40 serves well with Ollama, and gives the numbers for ollamaTooSlowForClass.

* Test: modelComparison has
  * Spec: Two or three candidate models from Issue: smarterModel and qwen3-coder:30b as the baseline do the same small set of OpenCode tasks with tool calls on an A40. Record whether each task succeeds, the number of turns, speed and GPU memory.
  * Spec: The tasks match what students do in the requirements engineering course: Scala programs run with scala-cli, and spec-driven development with reqT-lang (write and change a PRD.md, check it with the reqT parser, trace features to tests).
  * Comment: Of special interest: inkling2Mini against qwen38Dense, the two smartest candidates that fit.
  * Spec: The client is a second dimension: each model does the same tasks in both OpenCode and Pi, a few runs per combination. Record, besides success, the tokens per completed task from the gateway log (prompt and completion), extra requests such as session titles, and how much hidden reasoning a thinking model produces.
  * Why: On 2026-11-29 each model behaved about the same in both clients, but Pi used a smaller system prompt (about 2k to 4k tokens against 8k) and no title request, which matters when a class shares one GPU. OpenCode asks before running commands, which may matter for students. One run per combination is too little to recommend a client.
  * Comment: Can run as soon as there is a GPU job; it does not need keys. Listed here so the result is known before the course pilot.

* Test: parallelSlots relatesTo Issue: contextSize
* Test: parallelSlots relatesTo Risk: ollamaTooSlowForClass
* Test: modelComparison relatesTo Issue: smarterModel

## Course pilot (sketch)

* Feature: gpuSecondBudgets has
  * Spec: Each user has a budget in GPU-seconds per period. When it is used up, requests are refused with a clear message. The admin can top up a budget.

* Feature: keyTiers has
  * Spec: Each API key has a tier, set when the key is created (for example student, ta, teacher; default student). Each tier has a weight in the fair queue (a teacher key gets, say, three turns for every turn of a student key) and a factor on the GPU-second budget. Weights and factors are settings. A weight never shuts a key out: every key still gets its turn. The tier is shown on the admin page and in the metadata log.
  * Why: Teachers and teaching assistants need quick answers during labs and demos, and some work needs a larger budget, without taking the service away from the students.
  * Comment: Weighted rather than strict priority, so a busy teacher key cannot starve the students; easy to explain to the class.

* Feature: meEndpoint has
  * Spec: GET /me shows a user their own usage and remaining budget.

* Feature: offlineMessage has
  * Spec: When no backend is up, clients get a clear reply such as "model offline, back at 08:00" instead of a timeout.

* Feature: studentMessages has
  * Spec: From a course list (CSV with name and e-mail) the admin command writes one message per student with the key and a ready-to-paste opencode.json.
  * Comment: Not as planned (2026-12-29): modlypass is not to read names or e-mail addresses (UseCase: createStudentKeys). If messages are wanted, a program of its own on the admin's computer can put the two files together.

* Feature: multiBackend has
  * Spec: Requests are spread over several model servers, e.g. a second GPU during scheduled labs.

* Feature: stickyRouting has
  * Spec: With several workers, requests with the same key go to the same worker while it is up, so the model server can reuse the context it computed for that user's previous request (prefix caching).
  * Why: A coding agent's next request repeats the whole conversation so far. The protocol needs no session id, because each request carries the full conversation.

* Feature: gettingStartedPage has
  * Spec: A short page telling students how to install OpenCode and use their key.
  * Comment: 2026-12-29: the sheet with the key says it on paper (Feature: keySlips), and the settings are fetched from the gateway (Feature: clientSettings).

* Feature: clientSettings has
  * Spec: The gateway answers /modlypass/opencode.json with settings for OpenCode: a template in the repository (client/opencode/opencode.json) with the gateway's own address, PUBLIC_URL in its settings, filled in. They hold no key, so none is asked for. Only over HTTPS, since someone who could change the address on the way would get the keys.
  * Spec: The settings allow only this provider, and OpenCode reads the key from a file beside them.
  * Why: Nothing to type, so no typing errors, and the public repository names no host. A new model is changed in one place, and the printed sheets still hold.
  * Comment: 2026-12-29: tried with OpenCode 2.4.2 and 2.7.0 in a container without network. When the settings have an error, OpenCode can go to a free model in the cloud without a warning. With enabled_providers it stops instead, but a file that is not valid JSON is ignored altogether. So the student also checks the name of the model first.

* Feature: clientSettings helps Goal: studentsUseCodingModels
* Feature: keySlips requires Feature: clientSettings

* Feature: agentSkills has
  * Spec: Ready-made skill or instruction files for OpenCode and Pi that teach the model the course's tools: Scala with scala-cli (using directives first in the file, program arguments after --, @main does not use default parameter values, how to run tests) and reqT-lang for spec-driven development. Plus the client permission settings that let the agent run scala-cli.
  * Why: On 2026-11-29 qwen3-coder could not finish a small Scala task because @main ignores default arguments; it tried many commands, then claimed an output it had not seen. A smaller model needs this knowledge in its context.
  * Comment: Sources: the Scala CLI documentation (scala-cli.virtuslab.org) and the Scala 3 book on main methods. Try it in modelComparison, with and without the skill.

* Feature: gpuSecondBudgets requires Feature: perKeyUsage
* Feature: keyTiers requires
  * Feature: fairQueue
  * Feature: gpuSecondBudgets
* Feature: keyTiers helps Goal: fairSharing
* Feature: studentMessages requires Feature: adminKeyCommand
* Feature: stickyRouting requires
  * Feature: multiBackend
  * Feature: apiKeys

* Feature: gpuSecondBudgets helps Goal: fairSharing
* Feature: offlineMessage helps Goal: honestAvailability
* Feature: studentMessages helps Goal: lowOperatingEffort
* Feature: stickyRouting helps Goal: studentsUseCodingModels

## Later

* Feature: moreClientApis has
  * Spec: Support coding agents that use other APIs: Anthropic Messages for Claude Code (ANTHROPIC_BASE_URL set to the gateway's /modlypass URL; the key in x-api-key or as a Bearer token) and OpenAI Responses for Codex CLI (custom provider with wire_api responses). The gateway accepts the key in x-api-key as well, relays /v1/messages and /v1/responses, and reads token usage from their reply formats.
  * Comment: First check which of these Ollama and vLLM serve well enough with our model. See Design: clientApi.

* Feature: moreClientApis requires Feature: apiKeys

* Feature: decisionModels has
  * Spec: Students can also use an open decision model, which answers typed questions about JSON state (choose one option, yes or no, or a score, with probabilities) instead of chatting, for example to classify requirements. Open examples are listed in Pi's documentation as served by llama.cpp's System One endpoint (/v1/systemone), which Ollama and vLLM do not provide.
  * Comment: Probably fits on the same GPU next to the coding model, as a second model server (llama.cpp) on another port: an A40 has 48 GB and the coding model with 64k context uses about 25 GB. The worker then runs two model servers and sends each request to the right one by path or model name, and the gateway relays /v1/systemone. First check the open models' sizes and licences. Used by Pi through codemode scripts and extensions; OpenCode does not use them.
  * Why: Typed decisions with probabilities suit requirements engineering tasks such as classifying or prioritising requirements.
  * Comment: An option to investigate: run the small decision model on a separate machine, such as a laptop with a 6 GB GPU, and keep the HPC GPU for the coding model. Two models on one A40 is probably faster and simpler, but the A40's memory may be wanted for a coding model larger than qwen3-coder:30b.

* Feature: decisionModels requires Feature: apiKeys
* Feature: decisionModels helps Goal: studentsUseCodingModels

## Risks

* Risk: studentUseNotAllowed has
  * Spec: The HPC centre does not allow indirect use by students.
  * Comment: Blocks iteration 3 and the course pilot; iterations 0 to 2 involve only the teacher.

* Risk: twoFactorBlocksService has
  * Spec: The tunnel needs a 2FA code on every reconnect, so the service cannot stay up unattended.
  * Comment: Mitigation: reverseWorker, so only job submission needs 2FA.

* Risk: nodeCannotReachGateway has
  * Spec: The HPC centre's network or the department's firewall blocks connections from GPU nodes to the gateway host, or cuts idle WebSocket connections.
  * Comment: Found early by nodeReachesGateway and webSocketSpike. Mitigation: ask the HPC centre for an opening or a proxy, or keep the SSH tunnel from the gateway host and accept the 2FA cost.

* Risk: httpsSetupDelayed has
  * Spec: The department's nginx mapping for HTTPS is set up by others and may take time.
  * Comment: Ask early; iteration 2 needs it for the worker connection.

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
  * Comment: Mitigation: vllmTrial, multiBackend and stickyRouting.

* Risk: studentUseNotAllowed hurts Goal: policyCompliance
* Risk: twoFactorBlocksService hurts Goal: lowOperatingEffort
* Risk: nodeCannotReachGateway hurts Goal: lowOperatingEffort
* Risk: httpsSetupDelayed hurts Goal: lowOperatingEffort
* Risk: sharedNodeExposure hurts Goal: policyCompliance
* Risk: sharedNodeExposure hurts Goal: privacy
* Feature: reverseWorker hurts Risk: twoFactorBlocksService
* Risk: allocationTooSmall hurts Goal: fairSharing
* Risk: sharedGpuPreempted hurts Goal: honestAvailability
* Risk: sharedGpuPreempted hurts Goal: studentsUseCodingModels
* Risk: ollamaTooSlowForClass hurts Goal: studentsUseCodingModels
* Risk: projectEndsBeforeCourse hurts Goal: studentsUseCodingModels
