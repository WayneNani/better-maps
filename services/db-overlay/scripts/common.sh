# Shared settings for the db-overlay scripts. Source this file, do not run it.
# All values can be overridden through the environment.
# shellcheck shell=bash disable=SC2034 # the variables are used by the scripts that source this file

DBO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# Published port, the only one. 127.0.0.1 is enough for a reverse proxy on the same machine and for the Android
# emulator (10.0.2.2 = host loopback).
export DBO_PORT="${DBO_PORT:-18500}"
export DBO_BIND="${DBO_BIND:-127.0.0.1}"
export DBO_MEMORY="${DBO_MEMORY:-128m}"
# Token hashes of the devices (scripts/new-token.sh adds lines). Outside the repo, readable only by you. The
# container mounts the directory (file name "tokens").
export DBO_TOKENS_FILE="${DBO_TOKENS_FILE:-${XDG_CONFIG_HOME:-$HOME/.config}/bettermaps-db-overlay/tokens}"
DBO_TOKENS_DIR="$(dirname "$DBO_TOKENS_FILE")"
export DBO_TOKENS_DIR
export DBO_RATE_PER_MINUTE="${DBO_RATE_PER_MINUTE:-120}"
export DBO_RATE_BURST="${DBO_RATE_BURST:-60}"
# Requests to DB, all devices together (see README "Höflichkeit").
export DBO_UPSTREAM_PER_MINUTE="${DBO_UPSTREAM_PER_MINUTE:-30}"
export DBO_UPSTREAM_BURST="${DBO_UPSTREAM_BURST:-10}"
export DBO_LOG_LEVEL="${DBO_LOG_LEVEL:-info}"

IMAGE=localhost/bettermaps-db-overlay:latest

log() { printf '[db-overlay %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }
die() { log "ERROR: $*"; exit 1; }

[[ "$(basename "$DBO_TOKENS_FILE")" == tokens ]] || die "DBO_TOKENS_FILE must be named 'tokens' (its directory is mounted)"

# Podman runs on the host. Inside a distrobox/toolbox container it is reached via distrobox-host-exec.
if command -v podman >/dev/null 2>&1; then
  PODMAN=(podman)
elif command -v distrobox-host-exec >/dev/null 2>&1; then
  PODMAN=(distrobox-host-exec podman)
else
  PODMAN=(podman)
fi

podman_cmd() { "${PODMAN[@]}" "$@"; }

# podman-compose with the compose file of this directory. Environment variables are passed explicitly because
# distrobox-host-exec does not forward the caller's environment.
compose() {
  local env_args=(env "DBO_PORT=$DBO_PORT" "DBO_BIND=$DBO_BIND" "DBO_MEMORY=$DBO_MEMORY"
                  "DBO_TOKENS_DIR=$DBO_TOKENS_DIR" "DBO_RATE_PER_MINUTE=$DBO_RATE_PER_MINUTE"
                  "DBO_RATE_BURST=$DBO_RATE_BURST" "DBO_UPSTREAM_PER_MINUTE=$DBO_UPSTREAM_PER_MINUTE"
                  "DBO_UPSTREAM_BURST=$DBO_UPSTREAM_BURST" "DBO_LOG_LEVEL=$DBO_LOG_LEVEL")
  local tool
  if ! command -v podman-compose >/dev/null 2>&1 && command -v distrobox-host-exec >/dev/null 2>&1; then
    tool=(distrobox-host-exec "${env_args[@]}" podman-compose)
  else
    tool=("${env_args[@]}" podman-compose)
  fi
  "${tool[@]}" -f "$DBO_DIR/compose.yaml" -p bettermaps-db-overlay "$@"
}

build_image() {
  log "building the image"
  podman_cmd build -q -t "$IMAGE" -f "$DBO_DIR/Containerfile" "$DBO_DIR" >&2
}
