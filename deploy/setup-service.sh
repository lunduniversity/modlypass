#!/bin/bash
# One-time setup for running the gateway as a systemd service under the unprivileged user srv
# (see deploy/modlypass.service). Idempotent: skips what already exists, so it is safe to run again,
# e.g. on a freshly installed Ubuntu.
# Usage on the gateway host, in the repo:  deploy/setup-service.sh   then  deploy/deploy.sh && sudo systemctl enable modlypass
# Settings and the key store are copied from where they live when the gateway runs as yourself
# (~/.config/modlypass/). After a fresh install, restore them there from backup first, or start
# with a new settings.conf and new keys (deploy/keys.sh).
set -euo pipefail
st=/var/lib/modlypass

# JDK 25 for the service (the developer's scala-cli JDK lives in a home directory the service cannot see).
if [ ! -x /usr/lib/jvm/java-25-openjdk-amd64/bin/java ]; then
  sudo apt-get install -y openjdk-25-jre-headless
fi

# The shared service user: system user, no login shell, no password, no sudo, no home.
if ! id srv > /dev/null 2>&1; then
  sudo adduser --system --group --no-create-home --home /nonexistent srv
fi

sudo install -d -o srv -g srv -m 700 "$st" "$st/.config" "$st/.config/modlypass" "$st/.local" \
  "$st/.local/state" "$st/.local/state/modlypass"

copy() {  # copy SOURCE to $st/TARGET (mode 600, owner srv) unless the target exists or the source is missing
  if sudo test -e "$st/$2"; then echo "kept     $st/$2"
  elif [ -e "$1" ]; then sudo install -o srv -g srv -m 600 "$1" "$st/$2"; echo "copied   $st/$2"
  else echo "MISSING  $1 (so no $st/$2)"; fi
}
copy ~/.config/modlypass/settings.conf      .config/modlypass/settings.conf
copy ~/.config/modlypass/keys               .config/modlypass/keys
copy ~/.local/state/modlypass/gateway.log   .local/state/modlypass/gateway.log
