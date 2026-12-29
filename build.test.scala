class BuildTest extends munit.FunSuite {
  import Build.*, Command.*

  def names(ps: List[Project]): List[String] = ps.map(_.name)

  test("no arguments: compile and test all projects") {
    val plan = parseArgs(Nil).toOption.get
    assertEquals(plan.commands, List(Compile, Test))
    assertEquals(names(plan.projects), List("common", "worker", "gateway", "client", "quality", "loadtest", "slips", "build"))
  }

  test("commands run in the order clean, compile, test, whatever the argument order") {
    assertEquals(parseArgs(Seq("test", "clean")).toOption.get.commands, List(Clean, Test))
  }

  test("project names select projects, in the repository order") {
    val plan = parseArgs(Seq("client", "test", "worker")).toOption.get
    assertEquals(plan.commands, List(Test))
    assertEquals(names(plan.projects), List("worker", "client"))
  }

  test("unknown arguments are refused, help gives the usage") {
    assert(parseArgs(Seq("tset")).left.exists(_.startsWith("unknown argument(s): tset")))
    assertEquals(parseArgs(Seq("help")), Left(usage))
    assertEquals(parseArgs(Seq("--help")), Left(usage))
  }

  test("java major version, new and old style") {
    assertEquals(javaMajor("""openjdk version "21.0.5" 2024-10-15"""), Some(21))
    assertEquals(javaMajor("""openjdk version "25" 2025-09-16"""), Some(25))
    assertEquals(javaMajor("""java version "1.8.0_402""""), Some(8))
    assertEquals(javaMajor("no version here"), None)
  }
}
