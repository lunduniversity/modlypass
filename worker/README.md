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
