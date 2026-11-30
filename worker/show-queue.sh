#!/bin/bash
# Show your Slurm jobs, and for waiting jobs when Slurm expects to start them. Run on the HPC
# login node.
#
#   worker/show-queue.sh
set -euo pipefail
squeue -u "$USER"
if [[ -n "$(squeue -u "$USER" -t PENDING -h)" ]]; then
  echo
  squeue -u "$USER" -t PENDING --start
fi
