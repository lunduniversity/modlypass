#!/bin/bash
# Keep a worker job running: there is always a next job in the queue, which starts as soon as the
# present one ends or crashes. Run on the HPC login node.
#
#   worker/keeper.sh start [worker options...]   e.g. worker/keeper.sh start --slots 8 --ctx 65536
#   worker/keeper.sh status
#   worker/keeper.sh stop [--jobs]               no more jobs; with --jobs also cancel those there are
#
# It looks at the queue now and then (every 10 minutes) and submits with worker/submit.sh. In
# between nothing runs on the login node: each time it schedules its next run with `at`.
#
# Only one job runs at a time (Slurm's --dependency=singleton), so one GPU is enough. The next job
# has to load the model, which takes minutes. So a job is given a time limit that makes it end at
# KEEPER_HANDOVER, when few are working. After a crash the next one starts at once.
#
# Settings, in the same file as for submit.sh (~/.config/modlypass/settings.conf). Only the file
# counts, not environment variables, since later runs do not see them:
#   KEEPER_UNTIL=2027-03-21T00:00   required: no job runs after this, e.g. the end of the reservation
#   KEEPER_HOURS=72                 optional: the longest job that the partition allows
#   KEEPER_HANDOVER=04:30           optional
#   KEEPER_MINUTES=10               optional: how often it looks
# and those of submit.sh: ACCOUNTNAME, PARTITION, RESERVATION, ENGINE, GATEWAY_URL ...
#
# To restart the worker, e.g. after an upgrade: worker/stop.sh, and the next job takes over.
# Log: ~/.local/state/modlypass/keeper.log
set -euo pipefail

dir="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
conf="${MODLYPASS_SETTINGS:-$HOME/.config/modlypass/settings.conf}"
state="${XDG_STATE_HOME:-$HOME/.local/state}/modlypass"
job_name=modlypass-worker
token_file="$state/keeper.token"     # which chain of runs is the present one; missing when stopped
args_file="$state/keeper.args"       # worker options, one on each line
submitted_file="$state/keeper.submitted" # when jobs were submitted, in seconds
seen_file="$state/keeper.seen"       # when it last looked
log="$state/keeper.log"
now="${KEEPER_NOW:-$(date +%s)}"     # the variable is for tests

setting() { # KEY DEFAULT: from the settings file, without executing it
  local v=""
  if [[ -f "$conf" ]]; then
    v="$(sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/[[:space:]]*#.*$//; s/^["'\'']//; s/["'\'']$//')"
  fi
  echo "${v:-$2}"
}

at_time() { date -d "@$1" '+%F %H:%M'; }

say() { echo "[keeper] $*"; echo "$(at_time "$now") $*" >> "$log"; }

say_once() { # not again if it is already the last line in the log
  if [[ "$(tail -n 1 "$log" 2> /dev/null | cut -d' ' -f3-)" != "$*" ]]; then say "$*"; fi
}

read_settings() {
  local u; u="$(setting KEEPER_UNTIL "")"
  if ! until="$(date -d "${u:-none}" +%s 2> /dev/null)"; then
    echo "[keeper] put KEEPER_UNTIL=<date>T<time> in $conf, e.g. the end of the reservation (got: '$u')" >&2; exit 1
  fi
  hours="$(setting KEEPER_HOURS 72)"; handover="$(setting KEEPER_HANDOVER 04:30)"; minutes="$(setting KEEPER_MINUTES 10)"
  if [[ ! "$hours" =~ ^[1-9][0-9]*$ || ! "$minutes" =~ ^[1-9][0-9]*$ || ! "$handover" =~ ^([01][0-9]|2[0-3]):[0-5][0-9]$ ]]; then
    echo "[keeper] bad KEEPER_HOURS, KEEPER_MINUTES or KEEPER_HANDOVER (HH:MM) in $conf" >&2; exit 1
  fi
}

# Runs from `at` get few variables, and always the same. `at` would otherwise copy the shell
# functions of the login (module), which some versions of it cannot read back.
clean_env() {
  env -i HOME="$HOME" USER="$USER" LOGNAME="$USER" SHELL=/bin/bash PATH="$PATH" LANG="${LANG:-C.UTF-8}" \
    ${TZ:+TZ="$TZ"} ${XDG_STATE_HOME:+XDG_STATE_HOME="$XDG_STATE_HOME"} \
    ${MODLYPASS_SETTINGS:+MODLYPASS_SETTINGS="$MODLYPASS_SETTINGS"} ${KEEPER_NOW:+KEEPER_NOW="$KEEPER_NOW"} "$@"
}

# When a job that starts at $1 should end: at the last handover time that it can reach, and before
# KEEPER_UNTIL with a margin, since Slurm never starts a job that would outlast its reservation.
end_of_job() {
  local start="$1" limit=$(( $1 + hours * 3600 )) day end
  if (( limit > until - 900 )); then limit=$(( until - 900 )); fi
  day="$(date -d "@$limit" +%F)"
  end="$(date -d "$day $handover" +%s)"
  if (( end > limit )); then end="$(date -d "$(date -d "$day - 1 day" +%F) $handover" +%s)"; fi
  if (( end < start + 7200 )); then end="$limit"; fi
  echo "$end"
}

# A job that crashes at once must not be followed by hundreds: after 4 in a day, one an hour.
too_many() {
  local recent last
  recent="$(awk -v t=$(( now - 86400 )) '$1 > t' "$submitted_file" 2> /dev/null | wc -l)"
  last="$(tail -n 1 "$submitted_file" 2> /dev/null || true)"
  (( recent >= 4 && now - ${last:-0} < 3600 ))
}

submit() { # START: the time when the job is expected to start
  local start="$1" end mins id args=()
  end="$(end_of_job "$start")"
  mins=$(( (end - start) / 60 ))
  if (( mins < 30 )); then say_once "no more jobs: too little time is left before KEEPER_UNTIL"; return; fi
  if too_many; then say_once "many jobs in a day have ended early: now at most one an hour. See worker/log.sh"; return; fi
  if [[ -f "$args_file" ]]; then mapfile -t args < "$args_file"; fi
  if ! TIME="$(printf '%d:%02d:00' $(( mins / 60 )) $(( mins % 60 )))" DEPENDENCY=singleton \
      "$dir/submit.sh" ${args[@]+"${args[@]}"} > "$state/keeper-submit.out" 2>&1; then
    say_once "could not submit a job: $(tail -n 1 "$state/keeper-submit.out")"; return
  fi
  echo "$now" >> "$submitted_file"
  id="$(cat "$state/last-jobid")"
  say "submitted job $id, expected $(at_time "$start") to $(at_time "$end")"
}

run() { # TOKEN
  # Another token: a newer start, perhaps on another login node, or a stop. Then this chain ends here.
  if [[ "$(cat "$token_file" 2> /dev/null || true)" != "$1" ]]; then return; fi
  read_settings
  if (( now >= until )); then
    say "KEEPER_UNTIL has passed: the keeper stops"
    rm -f "$token_file"; return
  fi
  # First of all, so that an error below does not end the chain.
  if ! echo "'$dir/keeper.sh' run $1 > /dev/null 2>> '$log'" | clean_env at now + "$minutes" minutes 2> "$state/keeper-at.out"; then
    say "cannot schedule the next run with at: $(tail -n 1 "$state/keeper-at.out")"; return 1
  fi
  echo "$now" > "$seen_file"

  local queue id job_state end active="" waiting="" start="$now"
  if ! queue="$(squeue -h -u "$USER" -n "$job_name" -o '%i|%T|%e' 2> /dev/null)"; then
    say_once "squeue does not answer: nothing is done until it does"; return
  fi
  while IFS='|' read -r id job_state end; do
    if [[ -z "$id" ]]; then continue; fi
    if [[ "$job_state" == PENDING ]]; then waiting="$id"
    else
      active="$id"
      if end="$(date -d "$end" +%s 2> /dev/null)" && (( end > start )); then start="$end"; fi
    fi
  done <<< "$queue"
  if [[ -z "$waiting" ]]; then submit "$start"; fi
  # For worker/log.sh and worker/stop.sh: the job that runs, not the next one.
  if [[ -n "$active" ]]; then echo "$active" > "$state/last-jobid"; fi
}

start() {
  read_settings
  if (( now >= until )); then echo "[keeper] KEEPER_UNTIL has already passed" >&2; exit 1; fi
  command -v at > /dev/null || { echo "[keeper] there is no at command here" >&2; exit 1; }
  mkdir -p "$state"
  if (( $# > 0 )); then printf '%s\n' "$@" > "$args_file"; else rm -f "$args_file"; fi
  rm -f "$submitted_file"
  local token="$now-$RANDOM"
  echo "$token" > "$token_file"
  say "started on $(hostname -s), until $(at_time "$until"), worker options: ${*:-none}"
  clean_env "$dir/keeper.sh" run "$token"
}

status() {
  local seen
  read_settings
  seen="$(cat "$seen_file" 2> /dev/null || echo 0)"
  if [[ ! -f "$token_file" ]]; then echo "[keeper] stopped"
  elif (( now - seen > 3 * minutes * 60 )); then
    echo "[keeper] it should run every $minutes minutes but has not since $(at_time "$seen"): start it again"
  else echo "[keeper] running until $(at_time "$until"); looked at the queue $(at_time "$seen")"
  fi
  squeue -u "$USER" -n "$job_name" || true
  if [[ -f "$log" ]]; then echo; tail -n 8 "$log"; fi
}

stop() {
  mkdir -p "$state"
  rm -f "$token_file" # a run that is already scheduled then does nothing
  say "stopped"
  if [[ "${1:-}" == --jobs ]]; then
    # The waiting one first, or it would start when the other ends.
    scancel -u "$USER" -n "$job_name" -t PENDING
    scancel -u "$USER" -n "$job_name"
    say "cancelled the worker's jobs"
  else echo "[keeper] jobs in the queue stay, also the next one; cancel them with: worker/keeper.sh stop --jobs"
  fi
}

case "${1:-}" in
  start) shift; start "$@" ;;
  run) run "${2:-}" ;;
  status) status ;;
  stop) stop "${2:-}" ;;
  *) sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
