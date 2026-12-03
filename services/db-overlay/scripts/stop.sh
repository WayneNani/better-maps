#!/usr/bin/env bash
# Stops and removes the container. The token file is kept.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
compose down >&2
log "server stopped"
