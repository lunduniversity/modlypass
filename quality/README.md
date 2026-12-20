# quality: ask a model server a task set and score the answers

A small harness for comparing models (or settings of one model) behind an OpenAI-compatible API,
such as vLLM. Used by `worker/vllm-trial.sh` when `QUALITY_TASKS` is set.

- **Task sets live outside this repository** (they are research material). A task set is one
  Scala file with `TaskSet` values and an `@main` that calls `quality.Cli.main`, plus the files it
  names (attachments, guidance texts, hidden tests, answer keys, reference answers).
- **Kinds of scoring:** compile and run code against expected output (`Runs`); a test file whose
  own tests and a hidden test file must pass (`Tests`); a multi-step tool loop with
  `read_file`/`write_file`/`run` (`ToolLoop`); a reqT model parsed with `tt parsereqt parse`
  (`ReqT`); a release plan against capacity, dependencies and the optimum (`ReleasePlan`); and
  answers for a human to judge with a key (`Manual`, collected in `judge.md`).
- **Seeds:** answer k of a task and guidance level is asked with seed k.
- **Sandbox:** model-written code runs with scala-cli inside an Apptainer image (a plain JDK) that
  sees only its work folder and a dedicated cache: `--containall --no-home --cleanenv`, launched
  from a minimal environment (Apptainer passes `APPTAINERENV_*` variables in even with
  `--cleanenv`), optionally `--net --network none`. Without `--sif`, code runs directly: only for
  trusted answers, such as the self-test.
- **Self-test:** `selftest` scores the task set's reference answers (`reference/<task>.good.md`
  must get full points, `<task>.bad.md` less), so the checker is checked before it is trusted.

```
scala-cli run quality <tasks>.scala -- run      --tasks <dir> --out <dir> --label <name> --url <base> --model <name> [--thinking on] [--answers n] [--only C1,R3] [--corpus <dir>] --sif <image> --cache <dir>
scala-cli run quality <tasks>.scala -- check    --tasks <dir> --out <dir> --sif <image> --cache <dir> [--tt <path>]
scala-cli run quality <tasks>.scala -- selftest --tasks <dir>
scala-cli run quality <tasks>.scala -- warm     --sif <image> --cache <dir>
```

The API key is read from the environment variable `VLLM_API_KEY`, never from the command line.
Output: `answers/` (one JSON file per answer), `long/`, `scores.tsv`, `report.md`, `judge.md`,
`work/` (the compiled answers).
