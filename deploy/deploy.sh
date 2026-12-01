#!/bin/bash
# Build the gateway as one jar and install it for the systemd service (deploy/modlypass.service), run by user srv.
# Usage on the gateway host, in the repo: deploy/deploy.sh      (asks for the sudo password)
# Installs to /srv/modlypass (root-owned, read-only for srv), keeps the previous version in /srv/modlypass.old,
# installs the unit file and restarts the service.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p tmp
scala --power package gateway --assembly --preamble=false -f -o tmp/gateway.jar
sudo rm -rf /srv/modlypass.new
sudo install -d -m 755 /srv/modlypass.new
sudo install -m 644 tmp/gateway.jar /srv/modlypass.new/gateway.jar
sudo rm -rf /srv/modlypass.old
if [ -d /srv/modlypass ]; then sudo mv /srv/modlypass /srv/modlypass.old; fi
sudo mv /srv/modlypass.new /srv/modlypass
sudo install -m 644 deploy/modlypass.service /etc/systemd/system/modlypass.service
sudo systemctl daemon-reload
sudo systemctl restart modlypass
sleep 5
systemctl --no-pager status modlypass | head -5
