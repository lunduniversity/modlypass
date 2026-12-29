//> using scala 3.10.1
//> using jvm 25
//> using options -experimental
//> using javaOpt --sun-misc-unsafe-memory-access=allow
//> using file ../common/src/Keys.scala
//> using test.dep org.scalameta::munit:1.3.6

// slips: a LaTeX document from keys.csv, with one sheet to print for each student. It runs on the admin's
// computer and has nothing to do with the gateway. See README.md, "Keys for a class".
//   scala run slips -- keys.csv slips/slip-sv.tex https://<public-host>/modlypass/v1 <e-mail> <course page> <last day>
