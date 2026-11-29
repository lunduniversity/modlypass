#!/bin/bash
# The batch part of worker/submit.sh; submit with that script rather than directly.
#   job.sbatch <ollama-module> <repo> [worker options...]
# `module load` is a shell function, so it runs in a login shell on the node.
set -euo pipefail
module="$1"; repo="$2"; shift 2
exec srun -n 1 --cpus-per-task=8 bash -lc 'module load "$1" && cd "$2" && shift 2 && exec scala run worker -- "$@"' \
  worker "$module" "$repo" "$@"
