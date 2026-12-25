package loadtest

/** Small projects in several steps, each step a new prompt in the same session. Plain Java, since
  * the containers have a JDK and no network. The answers are not judged; they only make the load. */
object Tasks {
  private val Rules = "Use plain Java 21 without libraries, in this folder. Run your code with `java`. Do not ask me questions."
  private def task(name: String, what: String, more: String*): (name: String, prompts: List[String]) =
    (name = name, prompts = s"$what $Rules" :: more.toList)

  val all: List[(name: String, prompts: List[String])] = List(
    task("todo", "Write a command-line todo list (add, list, done, remove) that keeps its items in a text file.",
      "Write a test program that checks every command, also with wrong input, and run it until it passes.",
      "Read all the code again and refactor it into small classes with one responsibility each. Run the tests again.",
      "Add due dates and a command that lists overdue items, with tests."),
    task("calc", "Write an expression calculator with + - * / parentheses and unary minus: tokenizer, parser to a syntax tree, evaluator.",
      "Write at least 25 tests, including error cases with clear messages, and run them until they pass.",
      "Add variables with assignment, and the functions min, max and sqrt, with tests.",
      "Read all the code and write a README.md that explains the design and gives the grammar."),
    task("reqs", "Write a program that reads requirements from a text file (id, title, priority, cost, depends on) and plans releases with a cost limit, respecting the dependencies.",
      "Create an example file with 30 requirements and run the program on it. Check by hand that the plan is correct.",
      "Detect dependency cycles and missing ids, and report them clearly. Write tests and run them.",
      "Review your own code: list its five worst problems, then fix them and run the tests again."),
    task("life", "Write Conway's Game of Life for the terminal, with the rules separate from the printing, and a few known start patterns.",
      "Write tests of the rules with a blinker, a block and a glider, and run them.",
      "Add reading and writing of boards as text files, with tests.",
      "Make it handle an unbounded board with a sparse representation, and check that all the old tests still pass."))
}
