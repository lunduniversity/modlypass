#!/bin/bash
# Start a modlypass worker, or follow the one already queued or running. Run on the HPC login
# node. Meant to be linked from the home directory, so nothing needs remembering after login:
#
#   ln -s ~/modlypass/worker/start.sh ~/start-worker.sh     (once)
#   ~/start-worker.sh [--until HH:MM] [worker options...]
#   e.g. ~/start-worker.sh --until 15:00
#
# --until HH:MM sets TIME so that a job starting now serves until HH:MM today. A job that waits
# in the queue ends correspondingly later. Without --until, TIME comes from settings.conf
# (default 8 hours), as in submit.sh.
# If a worker job (name modlypass-worker) is already queued or running, nothing is submitted:
# the queue is shown and that job's log followed. Ctrl-C stops following the log; the job keeps
# running (stop it with worker/stop.sh). Does not git pull: upgrading stays a deliberate step.
set -euo pipefail
dir="$(dirname "$(readlink -f "$0")")"

until=""
args=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --until)
      if [[ $# -lt 2 ]]; then echo "[start] --until needs a time, e.g. --until 15:00" >&2; exit 1; fi
      until="$2"; shift 2 ;;
    *) args+=("$1"); shift ;;
  esac
done

existing="$(squeue -u "$USER" -n modlypass-worker -h -o '%i' | head -n 1)"
if [[ -n "$existing" ]]; then
  echo "[start] a worker job is already queued or running; not submitting another:"
  "$dir/show-queue.sh"
  exec "$dir/log.sh" "$existing"
fi

if [[ -n "$until" ]]; then
  if [[ ! "$until" =~ ^([01]?[0-9]|2[0-3]):[0-5][0-9]$ ]]; then
    echo "[start] --until wants HH:MM today, e.g. 15:00 (got: $until)" >&2; exit 1
  fi
  end="$(date -d "$until" +%s)"; now="$(date +%s)"
  if (( end <= now )); then echo "[start] $until has already passed today" >&2; exit 1; fi
  # +2 minutes: the worker stops itself 2 minutes before the time limit (see submit.sh).
  mins=$(( (end - now + 59) / 60 + 2 ))
  TIME="$(printf '%d:%02d:00' $(( mins / 60 )) $(( mins % 60 )))"
  export TIME
  echo "[start] --until $until: TIME=$TIME"
fi

"$dir/submit.sh" ${args[@]+"${args[@]}"}
exec "$dir/log.sh"
