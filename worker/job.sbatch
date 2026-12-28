#!/bin/bash
# The batch part of worker/submit.sh; submit with that script rather than directly.
#   job.sbatch <ollama-module, or none> <repo> [worker options...]
# `module load` is a shell function, so it runs in a login shell on the node.
set -euo pipefail
module="$1"; repo="$2"; shift 2
# What the job got (cores, memory), for the log.
scontrol show job "$SLURM_JOB_ID" | grep TRES || true
# exec-worker.sh makes Java the task itself, so Slurm's TERM reaches the worker (see that script).
exec srun -n 1 --cpus-per-task="${SLURM_CPUS_PER_TASK:-8}" bash -lc '{ [[ "$1" == none ]] || module load "$1"; } && cd "$2" && shift 2 && exec worker/exec-worker.sh "$@"' \
  worker "$module" "$repo" "$@"
