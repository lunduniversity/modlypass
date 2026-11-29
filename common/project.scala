// Shared code for worker, gateway and client. Consumers include it with
//   //> using file ../common/src
// and must also declare the dependencies below. The tests in src/ then run in
// each consumer's tests as well.
//> using scala 3.10.1
//> using jvm 25
//> using options -experimental
//> using javaOpt --sun-misc-unsafe-memory-access=allow
//> using dep com.lihaoyi::upickle:4.4.3
//> using test.dep org.scalameta::munit:1.3.6
