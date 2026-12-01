#!/bin/bash
# Stop a worker job cleanly: Slurm sends TERM, the worker closes its gateway connection (1000)
# and stops Ollama. Run on the HPC login node.
#
#   worker/stop.sh          the job last submitted by worker/submit.sh
#   worker/stop.sh JOBID    another job   (all your jobs: scancel -u $USER)
set -euo pipefail
logdir="${XDG_STATE_HOME:-$HOME/.local/state}/modlypass"
jobid="${1:-$(cat "$logdir/last-jobid" 2> /dev/null || true)}"
if [[ -z "$jobid" ]]; then
  echo "[stop] no job id given and none in $logdir/last-jobid; see worker/show-queue.sh" >&2
  exit 1
fi
if [[ -z "$(squeue -h -j "$jobid" 2> /dev/null || true)" ]]; then
  echo "[stop] job $jobid is not in the queue (already ended?)"
  exit 0
fi
scancel "$jobid"
echo "[stop] cancelled job $jobid; the log ends with the worker's stop: worker/log.sh $jobid"
