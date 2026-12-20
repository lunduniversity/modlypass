//> using scala 3.10.1
//> using jvm 25
//> using javaOpt --sun-misc-unsafe-memory-access=allow
//> using dep com.lihaoyi::os-lib:0.11.10
//> using dep com.lihaoyi::ujson:4.4.3
//> using test.dep org.scalameta::munit:1.3.6

// quality: a small harness that asks an OpenAI-compatible model server (vLLM) a set of tasks and
// scores the answers (compile and run generated Scala, hidden tests, reqT parsing, ...).
// The library has no @main: a task set (kept elsewhere) supplies one that calls quality.Cli.main.
//   scala-cli run quality <tasks>.scala -- run   --tasks <dir> --out <dir> --label <name> ...
//   scala-cli run quality <tasks>.scala -- check --tasks <dir> --out <dir>
//   scala-cli run quality <tasks>.scala -- selftest --tasks <dir>
// See quality/README.md.
