# Worker cheat sheet (on the HPC login node)

The worker runs in a Slurm job next to Ollama on a GPU node and connects out to the gateway.
Background: [../README.md](../README.md), protocol: [../PROTOCOL.md](../PROTOCOL.md).

| what | where |
|---|---|
| settings | `~/.config/modlypass/settings.conf` (`ACCOUNTNAME`, `PARTITION`, `TIME`, `GATEWAY_URL`, `PORT`) |
| worker key | `~/.config/modlypass/worker-key` (mode 600; never share or commit) |
| job logs | `~/.local/state/modlypass/worker-<jobid>.log`, last job id in `last-jobid` |
| Ollama's log | `~/.local/state/modlypass/ollama.log` |

## Start

The short way, from anywhere after login (link it once:
`ln -s ~/modlypass/worker/start.sh ~/start-worker.sh`):

```
~/start-worker.sh                      # submit a worker and follow its log (Ctrl-C leaves it running)
~/start-worker.sh --until 15:00        # TIME so that a job starting now serves until 15:00 today
```

It never submits a second worker: if one is already queued or running, it shows the queue and
follows that job's log. Other options go on to the worker, e.g. `--model qwen3-coder:30b`.
Submitting early does not guarantee a GPU at a given time; only a reservation does. Check the
expected start with `worker/show-queue.sh`.

The separate steps:

```
cd ~/modlypass
worker/submit.sh                       # batch job, partition from settings.conf
PARTITION=gpua100i worker/submit.sh    # another partition for this run only
OLLAMA_MODULE=ollama/0.32.14 worker/submit.sh   # another Ollama (default 0.40.19; module spider ollama)
worker/show-queue.sh                   # PENDING (with expected start) or RUNNING
worker/log.sh                          # follow the last job's log; Ctrl-C leaves the job running
```

Ready when the log says `connected to the gateway as w1`. With Ollama 0.40.19 the warm-up takes
about 45 s the first time (one-time start-up cost); later requests are fast. A job runs for `TIME` (default 8 h);
the worker stops by itself 2 minutes before the end. For debugging in this terminal:
`worker/start-interactive.sh` (Ctrl-C stops it).

## Start with vLLM instead of Ollama

```
ENGINE=vllm PARTITION=<partition> TIME=3:00:00 worker/submit.sh --slots 16 --ctx 65536
```

vLLM runs from an Apptainer image (get one with `worker/vllm-trial.sh pull`, weights with
`download`); the defaults in `submit.sh` are for qwen4 FP8 on an A40. `--slots` is how many requests
the gateway may send at once, `--ctx` the most tokens in one request (vLLM refuses longer ones).
The start takes minutes (loading the model). vLLM's own log, named in the worker's log, shows running
and waiting requests and KV cache use every 10 s. `RESERVATION=<name>` uses a Slurm reservation.

## Check before a long job

```
ENGINE=vllm PARTITION=<partition> TIME=0:10:00 worker/submit.sh --check --slots 16 --ctx 65536
```

`--check` goes through what the worker needs on the GPU node (Java, worker key, gateway, GPU, port,
folders, and for vLLM the image, the model folder and the GPU inside the container), prints one line
each (OK, WARN or FAIL) in the job's log, and stops without loading a model. The job ends as
COMPLETED if nothing failed, else FAILED. It uses the same scripts as a real start, so they are tried
too. Use the same settings and options as for the long job, and run it when something is new:
engine, image, model, partition or start script. A login node is not enough: its environment differs.
Not checked: whether the gateway accepts the key, and whether the model fits and loads.
It becomes the last job for `worker/log.sh` and `worker/stop.sh`; give them a job id if another job runs.

## Stop

```
worker/stop.sh                         # the last job, cleanly (the worker closes with 1000)
worker/stop.sh <jobid>                 # another job
scancel -u $USER                       # all your jobs
```

## Upgrade

```
cd ~/modlypass
git pull
```

The next job compiles the new version when it starts; a running job keeps the old one (stop it
and submit again to switch now). If the protocol changed, upgrade the gateway first: a newer
gateway accepts older workers, not the other way round.

## New worker key

On the gateway host, in the repo: `deploy/keys.sh worker-key new <name>` (or
`scala run gateway -- worker-key new <name>` without the service). Here: put the key in
`~/.config/modlypass/worker-key` with `nano`, then `chmod 600 ~/.config/modlypass/worker-key`.
Revoke the old key on the gateway host when the new one works: `deploy/keys.sh worker-key revoke <old>`.

## vLLM trial (no worker yet)

`worker/vllm-trial.sh` tests the HPC centre's vLLM Apptainer image on its own (PRD Issue
vllmIntegration): `probe` (what the image supports, free GPUs, storage), `download <hf-id>`
(weights, on the login node), `submit <name>` (a GPU job that serves the model on 127.0.0.1 with
a random key, measures start time and speed, tests a tool call, and stops). Settings and
details are in the script's header. Output in `~/.local/state/modlypass/`.

With `QUALITY_TASKS=<task set>.scala` the job also runs the quality harness (`quality/`, see its
README) against the server: answers with seeds, thinking on or off, and scores them, with
model-written code only inside a sandbox image (`pull-sandbox`). `inspect <name>` shows whether a
model folder needs `--trust-remote-code` (python files) and its revision.
