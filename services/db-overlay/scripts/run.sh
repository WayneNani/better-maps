#!/usr/bin/env bash
# Builds the image (if needed), starts (or restarts) the server and waits until it answers.
#
# Usage: DBO_PORT=18500 scripts/run.sh [--build]
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
[[ -f "$DBO_TOKENS_FILE" ]] || die "no token file $DBO_TOKENS_FILE, create one with scripts/new-token.sh <device>"

if [[ "${1:-}" == --build ]] || ! podman_cmd image exists "$IMAGE"; then
  build_image
fi

log "starting the server on http://$DBO_BIND:$DBO_PORT"
compose up -d --force-recreate server >&2

base="http://127.0.0.1:$DBO_PORT"
[[ "$DBO_BIND" != 0.0.0.0 ]] && base="http://$DBO_BIND:$DBO_PORT"
for _ in $(seq 1 "${DBO_START_TIMEOUT:-30}"); do
  if curl -fsS -o /dev/null "$base/healthz" 2>/dev/null; then
    log "server ready: $base (Android emulator: http://10.0.2.2:$DBO_PORT)"
    exit 0
  fi
  sleep 1
done
compose logs --tail 50 server >&2 || true
die "server did not become ready within ${DBO_START_TIMEOUT:-30} s"
