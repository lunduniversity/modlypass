#!/bin/bash
# Submit the modlypass worker as a Slurm batch job (iteration 2). The worker connects out to the
# gateway, so the job needs no terminal and no SSH tunnel. Run on the HPC login node.
#
#   worker/submit.sh [worker options...]
#   e.g. worker/submit.sh --model qwen3-coder:30b
#
# Settings file (KEY=value lines): ~/.config/modlypass/settings.conf
#   ACCOUNTNAME=<account>          Slurm account (see: projinfo), required
#   PARTITION=gpua40               optional
#   TIME=8:00:00                   optional, default 8 hours
#   OLLAMA_MODULE=ollama/<version> optional, default ollama/0.40.19
#   RESERVATION=<name>             optional, a Slurm reservation
#   CPUS=8                         optional, cores for the worker and the model server
#   MEM=150G                       optional, memory for the job; without it Slurm's default for the partition
#   EXCLUSIVE=yes                  optional: the whole node, shared with nobody. All of its memory too, unless MEM is
#     set (Slurm's --exclusive alone gives only the memory that is asked for). CPUS is not changed: set it as well.
#   ENGINE=vllm                    optional, default ollama; vLLM from an Apptainer image, with
#     VLLM_MODEL=Qwen4-35B-A3B-FP8   the folder under VLLM_MODELS, also the name users see
#     VLLM_MODELS, VLLM_CACHE, VLLM_IMAGES   as in worker/vllm-trial.sh
#     VLLM_SIF=<path>                default $VLLM_IMAGES/vllm-openai-qwen4.sif
#     VLLM_ARGS="..."                options for vllm serve (default: for qwen4 FP8 on an A40)
#     Worker options such as --slots 16 --ctx 65536 go last on the command line.
#   GATEWAY_URL=wss://<gateway-host>/modlypass/worker   required here; read by the worker
#   WORKER_KEY_FILE=...            optional; the worker's default is ~/.config/modlypass/worker-key
# Environment variables with the same names override the file, e.g. for one run:
#   PARTITION=gpua100i TIME=4:00:00 worker/submit.sh  (A100 40 GB for 4 hours, LUNARC COSMOS)
#
# Two minutes before the time limit Slurm sends SIGTERM; the worker then closes its connection
# normally (close code 1000) so the gateway stops sending it requests at once.
# Output: ~/.local/state/modlypass/worker-<jobid>.log
# The job id is also written to ~/.local/state/modlypass/last-jobid, which worker/log.sh and
# worker/stop.sh use when given no job id.
#
# Deliberately thin, like start-interactive.sh: all checks and logic live in the Scala worker.
set -euo pipefail

conf="${MODLYPASS_SETTINGS:-$HOME/.config/modlypass/settings.conf}"

# Read KEY from the settings file without executing it; surrounding quotes are tolerated.
setting() {
  [[ -f "$conf" ]] || return 0
  sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/^["'\'']//; s/["'\'']$//'
}

account="${ACCOUNTNAME:-$(setting ACCOUNTNAME)}"
partition="${PARTITION:-$(setting PARTITION)}"; partition="${partition:-gpua40}"
time="${TIME:-$(setting TIME)}"; time="${time:-8:00:00}"
module="${OLLAMA_MODULE:-$(setting OLLAMA_MODULE)}"; module="${module:-ollama/0.40.19}"
reservation="${RESERVATION:-$(setting RESERVATION)}"
cpus="${CPUS:-$(setting CPUS)}"; cpus="${cpus:-8}"
mem="${MEM:-$(setting MEM)}"
exclusive="${EXCLUSIVE:-$(setting EXCLUSIVE)}"; exclusive="${exclusive:-no}"
engine="${ENGINE:-$(setting ENGINE)}"; engine="${engine:-ollama}"
gateway="${GATEWAY_URL:-$(setting GATEWAY_URL)}"
repo="$(cd "$(dirname "$0")/.." && pwd)"
logdir="${XDG_STATE_HOME:-$HOME/.local/state}/modlypass"

if [[ -z "$account" ]]; then
  echo "[submit] no ACCOUNTNAME; put ACCOUNTNAME=<account> in $conf (see: projinfo)" >&2
  exit 1
fi
if [[ -z "$gateway" ]]; then
  echo "[submit] no GATEWAY_URL; a batch worker must connect out to the gateway. Put GATEWAY_URL=... in $conf" >&2
  exit 1
fi
if [[ ! "$cpus" =~ ^[1-9][0-9]*$ ]]; then
  echo "[submit] CPUS must be a number, got $cpus" >&2; exit 1
fi
if [[ "$exclusive" != yes && "$exclusive" != no ]]; then
  echo "[submit] EXCLUSIVE must be yes or no, got $exclusive" >&2; exit 1
fi
mkdir -p "$logdir"

engine_opts=()
if [[ "$engine" == vllm ]]; then
  module=none
  models="${VLLM_MODELS:-$(setting VLLM_MODELS)}"; models="${models:-$HOME/models}"
  cache="${VLLM_CACHE:-$(setting VLLM_CACHE)}"; cache="${cache:-$HOME/vllm_cache}"
  images="${VLLM_IMAGES:-$(setting VLLM_IMAGES)}"; images="${images:-$(dirname "$models")/images}"
  sif="${VLLM_SIF:-$images/vllm-openai-qwen4.sif}" # not from the file: there it may name vllm-trial.sh's image
  model="${VLLM_MODEL:-$(setting VLLM_MODEL)}"; model="${model:-Qwen4-35B-A3B-FP8}"
  vargs="${VLLM_ARGS:-$(setting VLLM_ARGS)}"
  vargs="${vargs:---tool-call-parser qwen4 --reasoning-parser qwen4 --language-model-only --trust-remote-code --kv-cache-dtype fp8 --mamba-ssm-cache-dtype bfloat16 --gpu-memory-utilization 0.95}"
  [[ -f "$sif" ]] || { echo "[submit] no image $sif; set VLLM_SIF" >&2; exit 1; }
  [[ -f "$models/$model/config.json" ]] || { echo "[submit] no model $models/$model" >&2; exit 1; }
  engine_opts=(--engine vllm --vllm-sif "$sif" --vllm-model "$models/$model" --model "$model"
    --vllm-cache "$cache" --vllm-args "$vargs" --log "$logdir/vllm-$(date +%Y%m%d-%H%M%S).log")
elif [[ "$engine" != ollama ]]; then
  echo "[submit] ENGINE must be ollama or vllm, got $engine" >&2; exit 1
fi
slurm_opts=()
[[ -z "$reservation" ]] || slurm_opts+=("--reservation=$reservation")
if [[ "$exclusive" == yes ]]; then
  slurm_opts+=(--exclusive)
  mem="${mem:-0}" # 0 is all of the node's memory
fi
[[ -z "$mem" ]] || slurm_opts+=("--mem=$mem")

command -v projinfo >/dev/null && projinfo || true
sinfo -p "gpua40,gpua100,gpua100i,$partition" || true

echo "[submit] account=$account partition=$partition time=$time engine=$engine module=$module reservation=${reservation:-none} cpus=$cpus mem=${mem:-default} exclusive=$exclusive gateway=$gateway"
# One task with $cpus cores (--ntasks-per-node=8 would start 8 copies of the worker). The worker runs
# as a job step (srun), so that --signal reaches it, not only the batch shell.
jobid="$(sbatch --parsable -A "$account" -p "$partition" --gres=gpu:1 -N 1 -n 1 --cpus-per-task="$cpus" -t "$time" \
  -J modlypass-worker --output="$logdir/worker-%j.log" --signal=TERM@120 "${slurm_opts[@]}" \
  "$repo/worker/job.sbatch" "$module" "$repo" --gateway "$gateway" "${engine_opts[@]}" "$@")"
jobid="${jobid%%;*}"   # --parsable prints "id" or "id;cluster"
echo "$jobid" > "$logdir/last-jobid"
echo "Submitted batch job $jobid"
echo "[submit] follow it: worker/log.sh   stop it: worker/stop.sh   queue: worker/show-queue.sh"
