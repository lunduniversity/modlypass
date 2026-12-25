package loadtest

/** The rootless Podman container one session runs in: no network, no capabilities, a read-only root,
  * limits on memory, CPU and processes; from the host only its own work folder, its socket, and
  * (read-only) the agent's binary and the forwarder. */
object Sandbox {
  val Image = "docker.io/library/eclipse-temurin:21-jdk"
  val Port = 8080

  def runCommand(name: String, dir: os.Path, opencode: os.Path): Seq[String] = Seq(
    "podman", "run", "--detach", "--rm", "--name", name, "--network", "none", "--read-only", "--cap-drop", "ALL",
    "--security-opt", "no-new-privileges", "--userns=keep-id", "--memory", "3g", "--cpus", "2", "--pids-limit", "512",
    "--tmpfs", "/tmp:exec", "--tmpfs", "/home/sandbox:mode=1777", "--env", "HOME=/home/sandbox",
    "--volume", s"$opencode:/opt/opencode:ro", "--volume", s"${dir / "in"}:/in:ro",
    "--volume", s"${dir / "sock"}:/sock", "--volume", s"${dir / "work"}:/work", "--workdir", "/work",
    Image, "java", "-Xmx128m", "/in/Forward.java", Port.toString, "/sock/s")

  /** One prompt in the container. `task` is a folder under /work; opencode reads the folder from PWD. */
  def agentCommand(name: String, task: String, model: String, prompt: String, continue: Boolean): Seq[String] =
    Seq("podman", "exec", "--workdir", s"/work/$task", "--env", s"PWD=/work/$task",
      "--env", "OPENCODE_CONFIG=/in/opencode.json", "--env", "OPENCODE_DISABLE_AUTOUPDATE=1", "--env", "OPENCODE_DISABLE_MODELS_FETCH=1",
      name, "/opt/opencode", "run", "--standalone", "--auto", "--format", "json", "--model", s"modlypass/$model")
      ++ Option.when(continue)("--continue") ++ Seq(prompt)

  def config(baseUrl: String, model: String, context: Int): String = ujson.Obj(
    "$schema" -> "https://opencode.ai/config.json", "autoupdate" -> false, "share" -> "disabled",
    "model" -> s"modlypass/$model", "small_model" -> s"modlypass/$model", "enabled_providers" -> ujson.Arr("modlypass"),
    "provider" -> ujson.Obj("modlypass" -> ujson.Obj("npm" -> "@ai-sdk/openai-compatible", "name" -> "modlypass",
      "options" -> ujson.Obj("baseURL" -> baseUrl, "apiKey" -> "none"),
      "models" -> ujson.Obj(model -> ujson.Obj("name" -> model, "tool_call" -> true,
        "limit" -> ujson.Obj("context" -> context, "output" -> 8192)))))
  ).render(indent = 2)
}
