#!/bin/bash
# Run the worker with Java as THIS process (exec), not as a child of the `scala` launcher.
# Used by start-interactive.sh and job.sbatch; run after `module load ollama/...`.
#
#   worker/exec-worker.sh [worker options...]
#
# Why: the `scala` launcher is a bash script that starts Java as a child and traps TERM, and bash
# runs a trap only after the child has ended. So when Slurm sends TERM before the time limit (or on
# scancel), it reaches the launcher, not Java: the worker never hears it and is killed later
# without closing its gateway connection. `scala run --command` prints the Java command line, one
# argument per line, after compiling if needed; exec-ing it makes Java the process Slurm signals.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cmd="$(scala run "$here" --command -- "$@")"
mapfile -t argv <<< "$cmd"
exec "${argv[@]}"
