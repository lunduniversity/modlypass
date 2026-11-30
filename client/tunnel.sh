#!/bin/bash
# Open an SSH tunnel from this machine to the gateway host, so that coding agents here reach the
# gateway's OpenAI API at http://localhost:8099/modlypass/v1 (the relay answers only on loopback).
# Needed until the gateway is reachable over HTTPS with API keys. Ctrl-C closes the tunnel.
#
#   client/tunnel.sh [ssh-host]
#   e.g. client/tunnel.sh my-gateway      (an ssh host or alias from ~/.ssh/config)
#
# Settings file (KEY=value lines): ~/.config/modlypass/settings.conf
#   GATEWAY_SSH=<ssh-host>   used when no ssh-host argument is given
#   PORT=8099                local and remote port (default 8099)
# Environment variables with the same names override the file.
set -euo pipefail

conf="${MODLYPASS_SETTINGS:-$HOME/.config/modlypass/settings.conf}"

# Read KEY from the settings file without executing it; surrounding quotes are tolerated.
setting() {
  [[ -f "$conf" ]] || return 0
  sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$conf" | tail -n 1 | sed 's/^["'\'']//; s/["'\'']$//'
}

host="${1:-${GATEWAY_SSH:-$(setting GATEWAY_SSH)}}"
port="${PORT:-$(setting PORT)}"; port="${port:-8099}"

if [[ -z "$host" ]]; then
  echo "[tunnel] no gateway host; give it as an argument or put GATEWAY_SSH=<ssh-host> in $conf" >&2
  exit 1
fi
if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
  echo "[tunnel] something already listens on localhost:$port (an open tunnel?); check with:" >&2
  echo "  curl -s http://127.0.0.1:$port/modlypass/health" >&2
  exit 1
fi

echo "[tunnel] localhost:$port -> $host:$port; OpenAI base URL http://localhost:$port/modlypass/v1; Ctrl-C closes"
# ExitOnForwardFailure: fail at once instead of a silent tunnel that forwards nothing.
# ServerAlive: notice a dead connection within about a minute instead of hanging.
exec ssh -N -o ExitOnForwardFailure=yes -o ServerAliveInterval=20 -o ServerAliveCountMax=3 \
  -L "$port:127.0.0.1:$port" "$host"
