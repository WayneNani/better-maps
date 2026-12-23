# Shared settings for the route-server scripts. Source this file, do not run it.
# All values can be overridden through the environment.
# shellcheck shell=bash disable=SC2034 # the variables are used by the scripts that source this file

ROUTE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# Official OSRM image (ghcr.io/project-osrm/osrm-backend).
export OSRM_VERSION="${OSRM_VERSION:-v6.0.0}"
# Geofabrik path of the extract without "-latest.osm.pbf", e.g. europe/germany or europe/germany/bremen.
export OSRM_EXTRACT="${OSRM_EXTRACT:-europe/germany}"
# Region name = last part of the path; selects the input file and the data directory.
export OSRM_REGION="${OSRM_REGION:-${OSRM_EXTRACT##*/}}"
# Downloads and import results live outside the repo.
export OSRM_CACHE="${OSRM_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/bettermaps-osrm}"
# Preprocessing limits: Germany needs about 9 GB peak (osrm-extract), see README "Ressourcenbedarf".
export OSRM_IMPORT_MEMORY="${OSRM_IMPORT_MEMORY:-12g}"
export OSRM_THREADS="${OSRM_THREADS:-6}"
# Routing engine limits (the MLD data of Germany is memory-mapped, ~4-5 GB resident).
export OSRM_MEMORY="${OSRM_MEMORY:-6g}"
export OSRM_CPUS="${OSRM_CPUS:-2}"
# Gateway: published port, the only one. 127.0.0.1 is enough for a reverse proxy on the same machine and for the
# Android emulator (10.0.2.2 = host loopback).
export ROUTE_PORT="${ROUTE_PORT:-18100}"
export ROUTE_BIND="${ROUTE_BIND:-127.0.0.1}"
# Token hashes of the devices (scripts/new-token.sh adds lines). Outside the repo, readable only by you.
export ROUTE_TOKENS_FILE="${ROUTE_TOKENS_FILE:-${XDG_CONFIG_HOME:-$HOME/.config}/bettermaps-route/tokens}"
export ROUTE_MAX_POINTS="${ROUTE_MAX_POINTS:-25}"
export ROUTE_RATE_PER_MINUTE="${ROUTE_RATE_PER_MINUTE:-30}"
export ROUTE_RATE_BURST="${ROUTE_RATE_BURST:-60}"
export ROUTE_LOG_LEVEL="${ROUTE_LOG_LEVEL:-info}"
# After replacing the data: the /readyz of the gateway tells whether OSRM computes routes with it ("" = no check).
ROUTE_VERIFY_URL="${ROUTE_VERIFY_URL-http://127.0.0.1:$ROUTE_PORT/readyz}"
ROUTE_VERIFY_DELAY="${ROUTE_VERIFY_DELAY:-35}"
ROUTE_VERIFY_TIMEOUT="${ROUTE_VERIFY_TIMEOUT:-300}"
ROUTE_VERIFY_INTERVAL="${ROUTE_VERIFY_INTERVAL:-5}"
export OSRM_USER_AGENT="${OSRM_USER_AGENT:-better-maps-osrm-fetch/1.0 (self-hosted OSRM setup)}"

OSRM_INPUT_DIR="$OSRM_CACHE/input"
OSRM_REGION_DIR="$OSRM_CACHE/$OSRM_REGION"
OSRM_PBF="$OSRM_INPUT_DIR/$OSRM_REGION-latest.osm.pbf"

log() { printf '[route %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }
die() { log "ERROR: $*"; exit 1; }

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
  local env_args=(env "OSRM_VERSION=$OSRM_VERSION" "OSRM_REGION=$OSRM_REGION" "OSRM_CACHE=$OSRM_CACHE"
                  "OSRM_IMPORT_MEMORY=$OSRM_IMPORT_MEMORY" "OSRM_THREADS=$OSRM_THREADS" "OSRM_MEMORY=$OSRM_MEMORY"
                  "OSRM_CPUS=$OSRM_CPUS" "OSRM_IMPORT_DIR=${OSRM_IMPORT_DIR:-data.next}" "OSRM_BBOX=${OSRM_BBOX:-}"
                  "ROUTE_PORT=$ROUTE_PORT" "ROUTE_BIND=$ROUTE_BIND" "ROUTE_TOKENS_FILE=$ROUTE_TOKENS_FILE"
                  "ROUTE_MAX_POINTS=$ROUTE_MAX_POINTS" "ROUTE_RATE_PER_MINUTE=$ROUTE_RATE_PER_MINUTE"
                  "ROUTE_RATE_BURST=$ROUTE_RATE_BURST" "ROUTE_LOG_LEVEL=$ROUTE_LOG_LEVEL")
  local tool
  if ! command -v podman-compose >/dev/null 2>&1 && command -v distrobox-host-exec >/dev/null 2>&1; then
    tool=(distrobox-host-exec "${env_args[@]}" podman-compose)
  else
    tool=("${env_args[@]}" podman-compose)
  fi
  "${tool[@]}" -f "$ROUTE_DIR/compose.yaml" -p bettermaps-route "$@"
}

# --- Replacing the served data ------------------------------------------------------------------------------------
# import.sh and install-data.sh call "trap on_exit EXIT" (and guard_signals): however they end, also by a signal in the
# middle of the import, the server runs again afterwards, with the new data only if it computes routes with them.

SERVER_STOPPED=false   # ROUTE_STOP_CMD has run, the server still has to be started
SWAPPING=false         # data/ may hold unverified data or be missing, data.prev holds the old one
IMPORT_CONTAINERS=()   # containers to remove when the script ends early

# A signal ends the script through on_exit. Bash runs traps only between commands, so long steps have to run with
# run_interruptible.
guard_signals() {
  trap 'exit 129' HUP
  trap 'exit 130' INT
  trap 'exit 143' TERM
  trap on_exit EXIT
}

# Runs a command in the background and waits for it, so that a signal is handled at once.
run_interruptible() {
  "$@" &
  wait "$!"
}

restart_server() {
  bash -c "$ROUTE_RESTART_CMD"
}

on_exit() {
  local rc=$? c
  trap - EXIT
  trap '' HUP INT TERM
  set +e
  if (( rc != 0 )); then
    for c in "${IMPORT_CONTAINERS[@]}"; do podman_cmd rm -f -i "$c" >/dev/null 2>&1; done
    for c in $(jobs -p); do kill "$c" 2>/dev/null; done
  fi
  if $SWAPPING && [[ -d "$OSRM_REGION_DIR/data.prev" ]]; then
    log "going back to the old data; the new data stays in data.failed until the next import"
    rm -rf "$OSRM_REGION_DIR/data.failed"
    if [[ -d "$OSRM_REGION_DIR/data" ]]; then mv "$OSRM_REGION_DIR/data" "$OSRM_REGION_DIR/data.failed"; fi
    mv "$OSRM_REGION_DIR/data.prev" "$OSRM_REGION_DIR/data"
    if [[ -n "${ROUTE_RESTART_CMD:-}" ]]; then
      SERVER_STOPPED=true
    elif $COMPOSE_RUNNING; then
      "$ROUTE_DIR/scripts/run.sh" || log "run.sh failed"
    fi
  fi
  if $SERVER_STOPPED && [[ -d "$OSRM_REGION_DIR/data" ]]; then
    log "restarting the server with the old data: $ROUTE_RESTART_CMD"
    restart_server || log "ROUTE_RESTART_CMD failed"
  fi
  rm -rf "$OSRM_REGION_DIR/data.next"
  exit "$rc"
}

# Asks the gateway (/readyz, without a token) whether OSRM computes a route with the new data.
# Returns 0: yes, 1: no, 2: nothing there that could tell (no gateway, or one without /readyz).
verify_server() {
  local url="$ROUTE_VERIFY_URL" code answered=false start
  [[ -n "$url" ]] || return 2
  # The gateway keeps the result of its check for 30 s; the first ones may still be about the old data.
  sleep "$ROUTE_VERIFY_DELAY" & wait "$!"
  start=$SECONDS
  while :; do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$url" || true)"
    case "$code" in
      200) return 0 ;;
      503) answered=true ;;
      404) return 2 ;;
      *) if ! $answered && (( SECONDS - start >= 30 )); then return 2; fi ;;
    esac
    if (( SECONDS - start >= ROUTE_VERIFY_TIMEOUT )); then
      if $answered; then return 1; else return 2; fi
    fi
    sleep "$ROUTE_VERIFY_INTERVAL" & wait "$!"
  done
}

# Swaps a complete data directory (<region>/data.next of import.sh, or one built elsewhere, see install-data.sh) in
# for <region>/data, restarts the server if it serves this region and checks that it computes routes. If not, on_exit
# brings the old data back. A server managed elsewhere (e.g. a systemd/Quadlet unit) is restarted with
# ROUTE_RESTART_CMD instead; a bind mount of data/ keeps pointing at the old directory after the swap, so it has to be
# restarted in any case.
COMPOSE_RUNNING=false
swap_in_data() { # <dir with the new data>
  local next="$1" c result=2
  # osrm-extract writes .fileIndex with mode 0700; make everything readable for a server that does not run as the
  # owner (e.g. as nobody under rootful Podman), whoever wrote or copied the files.
  chmod -R u+rwX,go+rX,go-w "$next"
  if [[ -z "${ROUTE_RESTART_CMD:-}" ]]; then
    for c in $(podman_cmd ps --filter name=bettermaps-route_osrm --format '{{.Names}}'); do
      if [[ "$(podman_cmd inspect "$c" --format '{{range .Mounts}}{{.Source}} {{end}}')" == *"$OSRM_REGION_DIR/data "* ]]; then
        COMPOSE_RUNNING=true
      fi
    done
  fi
  rm -rf "$OSRM_REGION_DIR/data.prev" "$OSRM_REGION_DIR/data.failed"
  SWAPPING=true
  if [[ -d "$OSRM_REGION_DIR/data" ]]; then mv "$OSRM_REGION_DIR/data" "$OSRM_REGION_DIR/data.prev"; fi
  mv "$next" "$OSRM_REGION_DIR/data"
  if [[ -n "${ROUTE_RESTART_CMD:-}" ]]; then
    log "restarting the server with the new data: $ROUTE_RESTART_CMD"
    restart_server || die "ROUTE_RESTART_CMD failed"
  elif $COMPOSE_RUNNING; then
    log "restarting server with the new data"
    "$ROUTE_DIR/scripts/run.sh"
  fi
  if [[ -n "${ROUTE_RESTART_CMD:-}" ]] || $COMPOSE_RUNNING; then
    log "checking the server with the new data ($ROUTE_VERIFY_URL)"
    result=0
    verify_server || result=$?
  fi
  (( result != 1 )) || die "the server computes no route with the new data"
  SWAPPING=false SERVER_STOPPED=false
  if (( result == 0 )); then
    log "the server computes routes with the new data"
    rm -rf "$OSRM_REGION_DIR/data.prev"
  elif [[ -d "$OSRM_REGION_DIR/data.prev" ]]; then
    log "WARNING: new data not checked (no answer from the gateway); the old data stays in data.prev until the next import"
  fi
}
