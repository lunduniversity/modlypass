class ProtocolTest extends munit.FunSuite {
  import Protocol.*
  import ToWorker.*, ToGateway.*

  // The examples from PROTOCOL.md, written out here on purpose (not built from the code),
  // so that the code is checked against the spec. Keep them for as long as version 1 is supported.
  val toWorkerExamples: List[(ToWorker, String)] = List(
    Welcome("w1", 1) -> """{"type":"welcome","workerId":"w1","protocol":1}""",
    Request(17, "POST", "/v1/chat/completions",
      ujson.Obj("model" -> "qwen3-coder:30b", "stream" -> true,
        "messages" -> ujson.Arr(ujson.Obj("role" -> "user", "content" -> "Hi")))) ->
      """{"type":"request","id":17,"method":"POST","path":"/v1/chat/completions","body":{"model":"qwen3-coder:30b","stream":true,"messages":[{"role":"user","content":"Hi"}]}}""",
    Request(18, "GET", "/v1/models") -> """{"type":"request","id":18,"method":"GET","path":"/v1/models","body":null}""",
    Cancel(17) -> """{"type":"cancel","id":17}""",
  )

  val toGatewayExamples: List[(ToGateway, String)] = List(
    Hello(1, "qwen3-coder:30b", "gpu07", "NVIDIA A100-PCIE-40GB", 4) ->
      """{"type":"hello","protocol":1,"model":"qwen3-coder:30b","node":"gpu07","gpu":"NVIDIA A100-PCIE-40GB","slots":4}""",
    Start(17, 200, "text/event-stream") -> """{"type":"start","id":17,"status":200,"contentType":"text/event-stream"}""",
    Chunk(17, "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n") ->
      """{"type":"chunk","id":17,"data":"data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n"}""",
    End(17) -> """{"type":"end","id":17}""",
    Failed(17, "model server unreachable") -> """{"type":"failed","id":17,"message":"model server unreachable"}""",
  )

  test("gateway → worker examples encode to exactly the JSON in PROTOCOL.md") {
    for (m, json) <- toWorkerExamples do assertEquals(encode(m), json)
  }

  test("gateway → worker examples decode back to the same message") {
    for (m, json) <- toWorkerExamples do assertEquals(decodeToWorker(json), Right(m))
  }

  test("worker → gateway examples encode to exactly the JSON in PROTOCOL.md") {
    for (m, json) <- toGatewayExamples do assertEquals(encode(m), json)
  }

  test("worker → gateway examples decode back to the same message") {
    for (m, json) <- toGatewayExamples do assertEquals(decodeToGateway(json), Right(m))
  }

  test("fields with their default value are still written (rule 5)") {
    assertEquals(encode(Hello(1, "m", "n", "g")),
      """{"type":"hello","protocol":1,"model":"m","node":"n","gpu":"g","slots":1}""")
  }

  test("a missing field with a default gets the default (rule 2)") {
    assertEquals(decodeToGateway("""{"type":"hello","protocol":1,"model":"m","node":"n","gpu":"g"}"""),
      Right(Hello(1, "m", "n", "g", 1)))
    assertEquals(decodeToWorker("""{"type":"request","id":5,"method":"GET","path":"/v1/models"}"""),
      Right(Request(5, "GET", "/v1/models", ujson.Null)))
  }

  test("a missing required field is an error") {
    assert(decodeToGateway("""{"type":"chunk","data":"x"}""").isLeft)
  }

  test("unknown fields are ignored (rule 4)") {
    assertEquals(decodeToGateway("""{"type":"end","id":3,"addedLater":true}"""), Right(End(3)))
  }

  test("unknown types, the other direction's types and garbage are errors (rule 4)") {
    assert(decodeToGateway("""{"type":"stats","id":1}""").isLeft)
    assert(decodeToGateway("""{"type":"cancel","id":1}""").isLeft)
    assert(decodeToWorker("""{"type":"chunk","id":1,"data":"x"}""").isLeft)
    assert(decodeToWorker("not json").isLeft)
  }

  test("decode errors do not echo the message content") {
    val secret = "student prompt text"
    val err = decodeToGateway(s"""{"type":"chunk","data":"$secret"}""").left.getOrElse("")
    assert(!err.contains(secret), err)
  }

  // Version 2 adds one message type, status (worker → gateway). Its example from PROTOCOL.md:
  val statusExample: (ToGateway, String) =
    Status(37, 24680, 46068, "qwen3-coder:30b", 65536, "4445774", "2026-11-30T21:32:11Z",
      List(QueuedJob("4445774", "RUNNING", "gpua40", "2026-11-30T19:32:11Z"), QueuedJob("4445801", "PENDING", "gpua100i", "")),
      12, 3600) ->
      ("""{"type":"status","gpuUtilPercent":37,"gpuMemUsedMiB":24680,"gpuMemTotalMiB":46068,"model":"qwen3-coder:30b",""" +
        """"contextLength":65536,"jobId":"4445774","jobEnds":"2026-11-30T21:32:11Z","queue":[""" +
        """{"id":"4445774","state":"RUNNING","partition":"gpua40","start":"2026-11-30T19:32:11Z"},""" +
        """{"id":"4445801","state":"PENDING","partition":"gpua100i","start":""}],"served":12,"uptimeSeconds":3600}""")

  test("version 2: the status example encodes and decodes as in PROTOCOL.md") {
    val (m, json) = statusExample
    assertEquals(encode(m), json)
    assertEquals(decodeToGateway(json), Right(m))
  }

  test("version 2: a status with nothing known writes every field with its default (rule 5)") {
    assertEquals(encode(Status()),
      """{"type":"status","gpuUtilPercent":-1,"gpuMemUsedMiB":-1,"gpuMemTotalMiB":-1,"model":"","contextLength":-1,""" +
        """"jobId":"","jobEnds":"","queue":[],"served":0,"uptimeSeconds":0}""")
  }

  test("status may be sent only once version 2 is agreed; the version 1 messages in every version") {
    assert(!allowedIn(1, Status()))
    assert(allowedIn(2, Status()))
    for (m, _) <- toGatewayExamples do assert(allowedIn(1, m) && allowedIn(2, m))
  }

  // Version 3 adds one message type, ready (worker → gateway).
  test("version 3: the ready example encodes and decodes as in PROTOCOL.md, and is sent only from version 3") {
    assertEquals(encode(Ready()), """{"type":"ready"}""")
    assertEquals(decodeToGateway("""{"type":"ready"}"""), Right(Ready()))
    assert(!allowedIn(1, Ready()) && !allowedIn(2, Ready()) && allowedIn(3, Ready()))
    for m <- Status() :: toGatewayExamples.map(_._1) do assert(allowedIn(3, m))
  }

  test("version negotiation picks the highest common version") {
    assertEquals(negotiate(workerHighest = 1, gatewayLowest = 1, gatewayHighest = 1), Some(1))
    assertEquals(negotiate(workerHighest = 3, gatewayLowest = 1, gatewayHighest = 2), Some(2))
    assertEquals(negotiate(workerHighest = 1, gatewayLowest = 2, gatewayHighest = 3), None)
  }
}
