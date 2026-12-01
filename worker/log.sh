#!/bin/bash
# Follow a worker job's log (tail -f). Run on the HPC login node.
#
#   worker/log.sh           the job last submitted by worker/submit.sh
#   worker/log.sh JOBID     another job
set -euo pipefail
logdir="${XDG_STATE_HOME:-$HOME/.local/state}/modlypass"
jobid="${1:-$(cat "$logdir/last-jobid" 2> /dev/null || true)}"
if [[ -z "$jobid" ]]; then
  echo "[log] no job id given and none in $logdir/last-jobid (submit one with worker/submit.sh)" >&2
  exit 1
fi
log="$logdir/worker-$jobid.log"
if [[ ! -f "$log" ]]; then
  echo "[log] no $log yet; the job may still be waiting (worker/show-queue.sh). Waiting for it ..."
fi
exec tail -F "$log"
