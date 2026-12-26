#!/bin/bash
# Key admin for the gateway service: runs the installed jar as the service user srv against its key store.
# Usage: deploy/keys.sh worker-key|api-key|admin-key new NAME | list | revoke NAME | revoke-all [--yes]
# A new key is shown once, here in the terminal; the store keeps only its hash.
set -euo pipefail
exec sudo -u srv /usr/lib/jvm/java-25-openjdk-amd64/bin/java -Duser.home=/var/lib/modlypass \
  --sun-misc-unsafe-memory-access=allow -jar /srv/modlypass/gateway.jar "$@"
