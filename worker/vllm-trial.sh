#!/bin/bash
# vLLM trial on the HPC centre's Apptainer image (PRD Issue vllmIntegration, Feature vllmTrial).
# Stand-alone: it does not start the modlypass worker. Run on the login node.
#
#   worker/vllm-trial.sh probe                   what the image offers: version, Qwen architectures,
#                                                tool-call and reasoning parsers, free GPUs, storage
#   worker/vllm-trial.sh download <hf-id> [dir]  Hugging Face weights into $VLLM_MODELS/<name>
#   worker/vllm-trial.sh pull <tag>              another vLLM image, e.g. pull qwen4 makes
#                                                $VLLM_IMAGES/vllm-openai-qwen4.sif from
#                                                docker://vllm/vllm-openai:qwen4 (use it with VLLM_SIF)
#   worker/vllm-trial.sh submit <name> [vllm serve options...]
#                                                a GPU job: serve $VLLM_MODELS/<name>, run a smoke
#                                                test (start time, speed, tool call, 8 in parallel),
#                                                then the quality test if QUALITY_TASKS is set, then stop
#   worker/vllm-trial.sh inspect <name>          does the model need --trust-remote-code (python
#                                                files, auto_map)? its revision; batch-invariant mode?
#   worker/vllm-trial.sh pull-sandbox            the JDK image that sandboxes model-written code
#   worker/vllm-trial.sh check <jobid>           rerun only the quality check of a job (a CPU job)
#   worker/vllm-trial.sh warm <task set .scala>  fill the sandbox cache and test the sandbox (login
#                                                node, about a minute, no GPU)
#
# Quality test (quality/ in this repository): QUALITY_TASKS=<file>.scala is a task set (its
# directory holds the task files); THINKING=on|off; QUALITY_ARGS="--answers 1 --only C1,R3" for a
# smoke run. Model-written code runs only in the sandbox image (no home, no environment).
#
# Settings: ~/.config/modlypass/settings.conf (KEY=value lines), or environment variables:
#   ACCOUNTNAME=<account>        Slurm account (see: projinfo), required by submit
#   VLLM_MODULE=vLLM/0.35.0      module whose directory holds the image vllm-<version>.sif
#   VLLM_SIF=<path>              the image itself (skips the module lookup)
#   VLLM_IMAGES=<dir>            where pull puts images; default: beside $VLLM_MODELS, in images/
#   VLLM_MODELS=$HOME/models     model weights (better: project storage)
#   VLLM_CACHE=$HOME/vllm_cache  vLLM's own cache (compiled kernels, CUDA graphs)
#   PARTITION=gpua40  TIME=0:45:00 (2:00:00 with QUALITY_TASKS)  MAX_MODEL_LEN=65536
#   TOOL_PARSER=qwen3_coder  GPU_UTIL=0.92
#   SANDBOX_SIF=$VLLM_IMAGES/temurin-21-jdk.sif   QUALITY_CACHE=$VLLM_CACHE/quality
#   SANDBOX_NETWORK=off          model-written code runs with no network; on = allow it
#
# The server listens on 127.0.0.1 only, with a random API key passed in the environment (not
# on the command line, which other users of a shared node can see with ps). The image's own
# wrapper listens on the node's network address without a key, so it is not used here.
# Output: ~/.local/state/modlypass/ (probe.txt, vllm-trial-<jobid>.log, quality-<jobid>/ with
# report.md, scores.tsv, judge.md, answers/)
set -euo pipefail

conf="${MODLYPASS_SETTINGS:-$HOME/.config/modlypass/settings.conf}"
setting() {
  [[ -f "$conf" ]] || return 0
  sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/^["'\'']//; s/["'\'']$//'
}
get() { local v="${!1:-$(setting "$1")}"; echo "${v:-$2}"; }

vmodule="$(get VLLM_MODULE vLLM/0.35.0)"
models="$(get VLLM_MODELS "$HOME/models")"
cache="$(get VLLM_CACHE "$HOME/vllm_cache")"
images="$(get VLLM_IMAGES "$(dirname "$models")/images")"
logdir="${XDG_STATE_HOME:-$HOME/.local/state}/modlypass"
mkdir -p "$logdir"
# In a batch job $0 is Slurm's copy of this script in its spool directory, so the repository is
# found on the submit side and passed on in the environment (sbatch exports it).
repo="${MODLYPASS_REPO:-$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)}"
export MODLYPASS_REPO="$repo"
sandbox_sif="$(get SANDBOX_SIF "$images/temurin-21-jdk.sif")"
qcache="$(get QUALITY_CACHE "$cache/quality")"

# The module only puts its directories on PATH and sets VLLM_VERSION; the image lies beside them.
find_sif() {
  local sif; sif="$(get VLLM_SIF "")"
  if [[ -n "$sif" ]]; then echo "$sif"; return; fi
  local out ver path d
  out="$(bash -lc 'module load "$1" >/dev/null 2>&1 && echo "$VLLM_VERSION" && echo "$PATH"' x "$vmodule")" || {
    echo "[vllm-trial] module load $vmodule failed; set VLLM_SIF=<path to .sif>" >&2; exit 1; }
  ver="$(sed -n 1p <<<"$out")"; path="$(sed -n 2p <<<"$out")"
  IFS=: read -ra dirs <<<"$path"
  for d in "${dirs[@]}"; do
    for f in "$d/vllm-$ver.sif" "$d/../$ver/vllm-$ver.sif" "$d/../vllm-$ver.sif"; do
      [[ -f "$f" ]] && { readlink -f "$f"; return; }
    done
  done
  echo "[vllm-trial] no vllm-$ver.sif beside module $vmodule; set VLLM_SIF=<path>" >&2; exit 1
}

probe() {
  local sif; sif="$(find_sif)"
  echo "== image: $sif"; ls -la "$(dirname "$sif")"
  echo "== runscript"; apptainer inspect --runscript "$sif" || true
  # Read the installed files instead of importing vllm: importing it pulls in torch and CUDA,
  # which is very slow on a login node without a GPU. Each container call has a time limit.
  local t0; t0="$(now)"
  # shellcheck disable=SC2016  # the script expands inside the container's bash, on purpose
  timeout 600 apptainer exec "$sif" bash -c '
    d="$(python3 -c "import importlib.util as u; print(u.find_spec(\"vllm\").submodule_search_locations[0])")"
    echo "== versions"
    python3 -c "import importlib.metadata as m; print(*(f\"{p} {m.version(p)}\" for p in (\"vllm\", \"torch\", \"transformers\")), sep=\"\n\")"
    echo "== Qwen architectures in the model registry"
    grep -ohE "\"Qwen[0-9A-Za-z_]*For[A-Za-z]*\"" "$d/model_executor/models/registry.py" | sort -u | tr "\n" " "; echo
    echo "== tool parser files"
    find "$d" -path "*tool_parser*" -name "*.py" -printf "%f\n" | sort | tr "\n" " "; echo
    echo "== reasoning parser files"
    find "$d" -path "*reasoning*" -name "*.py" -printf "%f\n" | sort | tr "\n" " "; echo
    echo "== parser names mentioning qwen or hermes"
    grep -rhoE --include=*.py "\"(qwen[0-9a-z_]*|hermes)\"" "$d" | sort -u | tr "\n" " "; echo
    echo "== download tool"; command -v hf huggingface-cli || echo "(none)"
  ' || echo "(container probe failed or timed out)"
  echo "== container probe took $(since "$t0") s"
  echo "== gpua40"; sinfo -p gpua40 || true
  echo "== projects"; if command -v projinfo >/dev/null; then projinfo || true; fi
  echo "== storage (looking for a directory named *modlypass*)"
  local found; found="$(compgen -G '/projects/*/*modlypass*'; compgen -G '/projects/*modlypass*'; compgen -G '/lunarc/nobackup/projects/*modlypass*')" || true
  echo "${found:-(none found in the usual places)}"
  echo "== home quota"
  if command -v snicquota >/dev/null; then snicquota || true; else df -h "$HOME"; fi
  echo "== settings: models=$models cache=$cache module=$vmodule"
}

download() {
  local id="${1:?usage: download <hf-id> [dir]}" sif dir
  sif="$(find_sif)"; dir="${2:-$models/$(basename "$id")}"
  mkdir -p "$dir" "$cache/hf"
  echo "[vllm-trial] $id -> $dir"
  # shellcheck disable=SC2016  # $1 and $2 expand inside the container's bash, on purpose
  APPTAINERENV_HF_HOME="$cache/hf" apptainer exec --bind "$dir" --bind "$cache" "$sif" \
    bash -c 'if command -v hf >/dev/null; then hf download "$1" --local-dir "$2"; else huggingface-cli download "$1" --local-dir "$2"; fi' \
    x "$id" "$dir"
  du -sh "$dir"
}

# apptainer pull converts the Docker layers into one .sif file. Its layer cache and temporary
# files are large (several times the image), so keep them out of the home quota.
pull() {
  local tag="${1:?usage: pull <tag of vllm/vllm-openai, e.g. qwen4>}" sif
  sif="$images/vllm-openai-$tag.sif"
  mkdir -p "$images" "$cache/apptainer/cache" "$cache/apptainer/tmp"
  if [[ -f "$sif" ]]; then
    echo "[vllm-trial] $sif exists; delete it to pull again"
  else
    echo "[vllm-trial] docker://vllm/vllm-openai:$tag -> $sif (takes a while)"
    APPTAINER_CACHEDIR="$cache/apptainer/cache" APPTAINER_TMPDIR="$cache/apptainer/tmp" \
      apptainer pull "$sif" "docker://vllm/vllm-openai:$tag"
  fi
  ls -lh "$sif"
  # shellcheck disable=SC2016  # expands inside the container, on purpose
  apptainer exec "$sif" bash -c 'python3 -c "import importlib.metadata as m; print(\"vllm\", m.version(\"vllm\"))"' || true
  echo "[vllm-trial] use it: VLLM_SIF=$sif worker/vllm-trial.sh submit <name> [vllm serve options...]"
}

pull_sandbox() {
  local sif="$sandbox_sif"
  mkdir -p "$(dirname "$sif")" "$cache/apptainer/cache" "$cache/apptainer/tmp"
  if [[ -f "$sif" ]]; then echo "[vllm-trial] $sif exists"; else
    APPTAINER_CACHEDIR="$cache/apptainer/cache" APPTAINER_TMPDIR="$cache/apptainer/tmp" \
      apptainer pull "$sif" docker://eclipse-temurin:21-jdk
  fi
  ls -lh "$sif"
  apptainer exec --containall --no-home --cleanenv "$sif" java -version
}

# What the model folder asks of vLLM: python files run only with --trust-remote-code.
inspect() {
  local name="${1:?usage: inspect <name under $VLLM_MODELS>}" dir sif
  dir="$models/$name"
  [[ -d "$dir" ]] || { echo "[vllm-trial] no $dir" >&2; exit 1; }
  echo "== python files in $dir (run by --trust-remote-code)"
  find "$dir" -name '*.py' -not -path '*/.cache/*' -printf '%P  %s bytes\n' | sort
  echo "== auto_map in config files (remote code entry points)"
  grep -l '"auto_map"' "$dir"/*.json 2>/dev/null || echo "(none)"
  echo "== revision"; revision "$dir"
  sif="$(find_sif)"
  echo "== batch-invariant mode in $sif"
  # shellcheck disable=SC2016  # expands inside the container, on purpose
  timeout 300 apptainer exec "$sif" bash -c '
    d="$(python3 -c "import importlib.util as u; print(u.find_spec(\"vllm\").submodule_search_locations[0])")"
    grep -ho "VLLM_BATCH_INVARIANT[A-Z_]*" "$d/envs.py" | sort -u || echo "(no VLLM_BATCH_INVARIANT in envs.py)"
  ' || echo "(container check failed)"
}

# The Hugging Face commit a model folder was downloaded at (hf download keeps it in .cache).
revision() {
  local m; m="$(find "$1/.cache/huggingface/download" -name '*.metadata' -print -quit 2>/dev/null || true)"
  if [[ -n "$m" ]]; then echo "commit $(head -n 1 "$m")"; else echo "(unknown: no download metadata)"; fi
}

submit() {
  local name="${1:?usage: submit <name under $VLLM_MODELS> [vllm serve options...]}"; shift
  [[ -d "$models/$name" ]] || { echo "[vllm-trial] no $models/$name; run download first" >&2; exit 1; }
  local account sif jobid tasks time
  account="$(get ACCOUNTNAME "")"
  [[ -n "$account" ]] || { echo "[vllm-trial] no ACCOUNTNAME; put it in $conf (see: projinfo)" >&2; exit 1; }
  sif="$(find_sif)"
  tasks="$(get QUALITY_TASKS "")"
  time="$(get TIME 0:45:00)"
  if [[ -n "$tasks" ]]; then
    tasks="$(readlink -f "$tasks")"
    [[ -f "$tasks" ]] || { echo "[vllm-trial] no task set $tasks" >&2; exit 1; }
    [[ -f "$sandbox_sif" ]] || { echo "[vllm-trial] no sandbox image; run: $0 pull-sandbox" >&2; exit 1; }
    time="$(get TIME 2:00:00)"
  fi
  mkdir -p "$cache"
  # sbatch passes the environment on (--export=ALL is the default); --export=... would split on commas
  jobid="$(QUALITY_TASKS="$tasks" THINKING="$(get THINKING off)" QUALITY_ARGS="$(get QUALITY_ARGS "")" \
    sbatch --parsable -A "$account" -p "$(get PARTITION gpua40)" --gres=gpu:1 -N 1 -n 1 --cpus-per-task=8 \
    -t "$time" -J modlypass-vllm-trial --output="$logdir/vllm-trial-%j.log" \
    "$0" _job "$sif" "$models" "$cache" "$name" "$(get TOOL_PARSER qwen3_coder)" \
    "$(get MAX_MODEL_LEN 65536)" "$(get GPU_UTIL 0.92)" "$@")"
  jobid="${jobid%%;*}"
  echo "Submitted batch job $jobid"
  echo "follow: tail -f $logdir/vllm-trial-$jobid.log   queue: squeue -u $USER   stop: scancel $jobid"
}

# scala-cli with the quality harness and a task set; the API key, if any, in the environment.
quality() {
  local tasks="$1"; shift
  scala-cli run "$repo/quality" "$tasks" -- "$@"
}

# warm fills the sandbox's dependency cache, so it keeps the network; run and check (model-written
# code) get none unless SANDBOX_NETWORK=on (if the site's Apptainer refuses --network none).
warm_opts() { echo "--sif $sandbox_sif --cache $qcache --tt $(command -v tt || echo "$HOME/.genscalator/bin/tt")"; }
sandbox_opts() {
  if [[ "$(get SANDBOX_NETWORK off)" == on ]]; then warm_opts; else echo "$(warm_opts) --no-network"; fi
}

warm() {
  local tasks="${1:?usage: warm <task set .scala>}"
  # shellcheck disable=SC2046  # the options are words on purpose
  quality "$(readlink -f "$tasks")" warm $(warm_opts)
}

check() {
  local jobid="${1:?usage: check <jobid>}" out tasks account
  out="$logdir/quality-$jobid"
  [[ -f "$out/task-set.txt" ]] || { echo "[vllm-trial] no $out/task-set.txt" >&2; exit 1; }
  tasks="$(cat "$out/task-set.txt")"
  account="$(get ACCOUNTNAME "")"
  sbatch -A "$account" -n 1 --cpus-per-task=4 -t 1:00:00 -J modlypass-quality-check \
    --output="$logdir/quality-check-$jobid-%j.log" "$0" _check "$tasks" "$out"
}

_check() {
  local tasks="$1" out="$2"
  # shellcheck disable=SC2046  # the options are words on purpose
  quality "$tasks" check --tasks "$(dirname "$tasks")" --out "$out" $(sandbox_opts)
}

# ---- the batch job ----
now() { date +%s.%N; }
since() { awk -v a="$1" -v b="$(now)" 'BEGIN { printf "%.1f", b - a }'; }
tokens() { sed -n 's/.*"completion_tokens":[[:space:]]*\([0-9]*\).*/\1/p' <<<"$1"; }

job() {
  local sif="$1" models="$2" cache="$3" name="$4" parser="$5" maxlen="$6" util="$7"; shift 7
  # hdr and pid stay global: the EXIT trap runs after this function has returned.
  local port=$(( 20000 + RANDOM % 20000 )) base t0
  base="http://127.0.0.1:$port"
  hdr="$(mktemp)"; chmod 600 "$hdr"
  APPTAINERENV_VLLM_API_KEY="$(head -c 24 /dev/urandom | base64 | tr -d '/+=')"
  export APPTAINERENV_VLLM_API_KEY
  echo "Authorization: Bearer $APPTAINERENV_VLLM_API_KEY" >"$hdr"
  export APPTAINERENV_HF_HOME=/cache/hf APPTAINERENV_VLLM_CACHE_ROOT=/cache/vllm APPTAINERENV_HF_HUB_OFFLINE=1
  echo "== job $SLURM_JOB_ID: $name, parser $parser, max-model-len $maxlen, gpu util $util, extra: $*"
  # The driver version matters for images newer than the module (their CUDA may need a newer driver).
  nvidia-smi --query-gpu=name,memory.total,driver_version --format=csv,noheader || true
  echo "== image: $sif"

  t0="$(now)"
  apptainer exec --nv --bind "$cache:/cache" --bind "$models:/models" "$sif" \
    vllm serve "/models/$name" --served-model-name "$name" --host 127.0.0.1 --port "$port" \
    --enable-prefix-caching --enable-auto-tool-choice --tool-call-parser "$parser" \
    --max-model-len "$maxlen" --gpu-memory-utilization "$util" "$@" &
  pid=$!
  trap 'kill "$pid" 2>/dev/null; rm -f "$hdr"' EXIT

  until curl -sf "$base/health" >/dev/null 2>&1; do
    kill -0 "$pid" 2>/dev/null || { echo "== FAIL: vllm serve exited before it was ready"; exit 1; }
    sleep 5
  done
  echo "== READY after $(since "$t0") s"
  nvidia-smi --query-gpu=memory.used,memory.total --format=csv,noheader || true
  curl -s -H @"$hdr" "$base/v1/models" || true; echo
  local code; code="$(curl -s -o /dev/null -w '%{http_code}' "$base/v1/models" || true)"
  if [[ "$code" == 401 ]]; then echo "== API KEY: OK (401 without key)"; else echo "== API KEY: FAIL (HTTP $code without key)"; fi

  local body r t
  body='{"model":"'"$name"'","messages":[{"role":"user","content":"Write a Scala 3 program that prints the first 20 Fibonacci numbers. Code only."}],"max_tokens":512,"ignore_eos":true,"temperature":0.7}'
  t="$(now)"; r="$(curl -s -H @"$hdr" -H 'Content-Type: application/json' -d "$body" "$base/v1/chat/completions" || true)"
  echo "== SPEED (1 request): $(tokens "$r") tokens in $(since "$t") s"
  echo "${r:0:1500}"; echo

  local tool='{"model":"'"$name"'","messages":[{"role":"user","content":"What does the file build.sbt contain? Use the tool."}],"tools":[{"type":"function","function":{"name":"read_file","description":"Read a text file","parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}}],"max_tokens":300}'
  r="$(curl -s -H @"$hdr" -H 'Content-Type: application/json' -d "$tool" "$base/v1/chat/completions" || true)"
  if grep -q '"tool_calls":[[:space:]]*\[[[:space:]]*{' <<<"$r" && grep -q 'read_file' <<<"$r"; then
    echo "== TOOL CALL: OK"
  else
    echo "== TOOL CALL: FAIL"
  fi
  echo "${r:0:1500}"; echo

  local n=8 i k sum=0 out pids=(); out="$(mktemp -d)"
  t="$(now)"
  for ((i = 0; i < n; i++)); do
    curl -s -H @"$hdr" -H 'Content-Type: application/json' -d "$body" "$base/v1/chat/completions" >"$out/$i" &
    pids+=($!)
  done
  wait "${pids[@]}" || true
  for ((i = 0; i < n; i++)); do k="$(tokens "$(cat "$out/$i")")"; sum=$(( sum + ${k:-0} )); done
  echo "== SPEED ($n in parallel): $sum tokens in $(since "$t") s"
  rm -rf "$out"
  echo "== MODEL REVISION: $(revision "$models/$name")"
  if [[ -n "${QUALITY_TASKS:-}" ]]; then quality_job "$name" "$base"; fi
  echo "== DONE"
}

# The quality test against the running server. Model-written code runs only in the sandbox.
quality_job() {
  local name="$1" base="$2" out t
  out="$logdir/quality-$SLURM_JOB_ID"
  mkdir -p "$out"
  echo "$QUALITY_TASKS" >"$out/task-set.txt"
  echo "== QUALITY: $QUALITY_TASKS, thinking $THINKING, args: ${QUALITY_ARGS:-none}, out: $out"
  t="$(now)"
  # shellcheck disable=SC2046  # the options are words on purpose
  quality "$QUALITY_TASKS" warm $(warm_opts) || echo "== QUALITY: warm FAILED"
  echo "== QUALITY WARM in $(since "$t") s"
  t="$(now)"
  # shellcheck disable=SC2046,SC2086  # the options are words on purpose
  VLLM_API_KEY="$APPTAINERENV_VLLM_API_KEY" quality "$QUALITY_TASKS" run --tasks "$(dirname "$QUALITY_TASKS")" \
    --out "$out" --label "$name-thinking-$THINKING" --url "$base" --model "$name" --thinking "$THINKING" \
    --corpus "$repo" $(sandbox_opts) ${QUALITY_ARGS:-} || echo "== QUALITY: run FAILED"
  echo "== QUALITY RUN in $(since "$t") s"
  t="$(now)"
  _check "$QUALITY_TASKS" "$out" || echo "== QUALITY: check FAILED"
  echo "== QUALITY CHECK in $(since "$t") s; report: $out/report.md"
}

case "${1:-}" in
  probe) probe 2>&1 | tee "$logdir/probe.txt"; echo "[vllm-trial] saved in $logdir/probe.txt" ;;
  download) shift; download "$@" ;;
  pull) shift; pull "$@" ;;
  submit) shift; submit "$@" ;;
  inspect) shift; inspect "$@" ;;
  pull-sandbox) pull_sandbox ;;
  warm) shift; warm "$@" ;;
  check) shift; check "$@" ;;
  _job) shift; job "$@" ;;
  _check) shift; _check "$@" ;;
  *) sed -n '2,33p' "$0"; exit 1 ;;
esac
