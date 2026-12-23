#!/usr/bin/env bash
# Builds the venue data from the downloaded extracts in two containers with memory/CPU limits, nice and no network:
# filter (osmium tags-filter + merge + export) and import (indoor-import).
#
# The import writes into $INDOOR_CACHE/data.next. Only when it succeeds is data.next swapped in for data; a running
# gateway is restarted with the new data and has to serve venues, otherwise the old data comes back. A failed or
# interrupted import leaves the old data in place. After a successful import the extracts are deleted (INDOOR_KEEP_PBF=1 keeps them; the weekly update downloads them anew anyway,
# because Geofabrik publishes a new extract every day).
#
# Usage: INDOOR_REGIONS="europe/germany/hessen europe/germany/nordrhein-westfalen" scripts/import.sh [--build]
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"

inputs=()
for r in $(region_names); do
  pbf="$INDOOR_INPUT_DIR/$r-latest.osm.pbf"
  [[ -s "$pbf" ]] || die "missing $pbf, run scripts/fetch-data.sh first"
  inputs+=("$pbf")
done

# Intermediate files are about a quarter of the extracts, the result a few percent; the old data stays until the
# new one is complete.
need_kb=$(( $(du -cLk "${inputs[@]}" | tail -1 | cut -f1) / 2 ))
free_kb=$(df -Pk "$INDOOR_CACHE" | awk 'NR==2 {print $4}')
if [[ "${INDOOR_SKIP_DISK_CHECK:-0}" != 1 ]] && (( free_kb < need_kb )); then
  die "not enough disk space: $((free_kb / 1024)) MB free, ~$((need_kb / 1024)) MB needed (INDOOR_SKIP_DISK_CHECK=1 to try anyway)"
fi

ensure_osmium
if [[ "${1:-}" == --build ]] || ! podman_cmd image exists "$GATEWAY_IMAGE"; then
  build_gateway
fi

work="$INDOOR_CACHE/work" next="$INDOOR_CACHE/data.next" prev="$INDOOR_CACHE/data.prev" failed="$INDOOR_CACHE/data.failed"

restart_gateway() {
  if [[ -n "${INDOOR_RESTART_CMD:-}" ]]; then
    log "restarting the gateway: $INDOOR_RESTART_CMD"
    bash -c "$INDOOR_RESTART_CMD"
  elif $was_running; then
    log "restarting the gateway"
    "$INDOOR_DIR/scripts/run.sh"
  fi
}

# However the script ends, also by a signal: complete data is in place, and the gateway serves it.
swapping=false was_running=false
on_exit() {
  local rc=$? c
  trap - EXIT
  trap '' HUP INT TERM
  set +e
  if (( rc != 0 )); then
    for c in filter import; do podman_cmd rm -f -i "bettermaps-indoor-$c" >/dev/null 2>&1; done
    for c in $(jobs -p); do kill "$c" 2>/dev/null; done
  fi
  if $swapping && [[ -d "$prev" ]]; then
    log "going back to the old data; the new data stays in data.failed until the next import"
    if [[ -d "$INDOOR_DATA_DIR" ]]; then mv "$INDOOR_DATA_DIR" "$failed"; fi
    mv "$prev" "$INDOOR_DATA_DIR"
    restart_gateway || log "restart failed"
  fi
  rm -rf "$work" "$next"
  exit "$rc"
}
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
trap on_exit EXIT

import_step() { # <compose service>, output to the log as well
  compose --profile import run -T --rm --name "bettermaps-indoor-$1" "$1" 2>&1 | tee -a "$logfile" >&2
}
# In the background, so that a signal is handled at once and not only when the container has finished.
run_step() {
  import_step "$1" &
  wait "$!"
}

# Whether the gateway serves the new venues. 0: yes, 1: no, 2: nothing there that could tell.
verify_gateway() {
  local code start=$SECONDS
  [[ -n "$INDOOR_VERIFY_URL" ]] || return 2
  while :; do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$INDOOR_VERIFY_URL" || true)"
    case "$code" in
      200) return 0 ;;
      503) return 1 ;;   # the gateway loads the data before it answers
      404) return 2 ;;
    esac
    if (( SECONDS - start >= INDOOR_VERIFY_TIMEOUT )); then return 2; fi
    sleep 2 & wait "$!"
  done
}

rm -rf "$work" "$next"
mkdir -p "$work" "$next"
logfile="$INDOOR_CACHE/import.log"
: >"$logfile"

log "filter $(region_names) (limits: $INDOOR_IMPORT_MEMORY RAM, $INDOOR_IMPORT_CPUS CPUs) ..."
start=$SECONDS
rc=0
run_step filter || rc=$?
filter_stats="$(grep -a 'filter-stats:' "$logfile" | tail -1 || true)"
if [[ $rc -ne 0 || -z "$filter_stats" || ! -s "$work/indoor.geojsonseq" ]]; then
  rm -rf "$work" "$next"
  die "filter failed (exit $rc), log: $logfile; current data left unchanged"
fi
log "filtered in $((SECONDS - start)) s: ${filter_stats#*filter-stats: }"

log "building venues ..."
rc=0
run_step import || rc=$?
if [[ $rc -ne 0 || ! -s "$next/index.json" ]]; then
  rm -rf "$work" "$next"
  die "import failed (exit $rc), log: $logfile; current data left unchanged"
fi

# Record what was imported (used by update.sh) and the measurements (README "Ressourcenbedarf").
for r in $(region_names); do
  cat "$INDOOR_INPUT_DIR/$r-latest.osm.pbf.sha256" 2>/dev/null || sha256sum "$INDOOR_INPUT_DIR/$r-latest.osm.pbf"
done >"$next/inputs.sha256"
{
  echo "regions=$(region_names | tr ' ' ',') memory_limit=$INDOOR_IMPORT_MEMORY cpus=$INDOOR_IMPORT_CPUS total_seconds=$((SECONDS - start))"
  echo "${filter_stats#*filter-stats: } input_bytes=$(du -cLb "${inputs[@]}" | tail -1 | cut -f1)"
  cat "$next/import-stats.txt"
  echo "data_size=$(du -sh "$next" | cut -f1)"
} >"$INDOOR_CACHE/import-stats.txt"
cp "$INDOOR_CACHE/import-stats.txt" "$next/import-stats.txt"
{ head -12 "$INDOOR_CACHE/import-stats.txt" | tr '\n' ' '; echo; } >>"$INDOOR_CACHE/import-history.txt"
sed -n '1,12p' "$INDOOR_CACHE/import-stats.txt" >&2

# Swap in the new data; restart the gateway only if it is running. A gateway managed elsewhere (e.g. a
# systemd/Quadlet unit that mounts data/) is restarted with INDOOR_RESTART_CMD instead: a bind mount of data/ keeps
# pointing at the old directory after the swap.
if [[ -z "${INDOOR_RESTART_CMD:-}" && -n "$(podman_cmd ps -q --filter name=bettermaps-indoor_gateway)" ]]; then
  was_running=true
fi
rm -rf "$prev" "$failed"
swapping=true
if [[ -d "$INDOOR_DATA_DIR" ]]; then mv "$INDOOR_DATA_DIR" "$prev"; fi
mv "$next" "$INDOOR_DATA_DIR"
restart_gateway || die "restart with the new data failed"
if [[ -n "${INDOOR_RESTART_CMD:-}" ]] || $was_running; then
  rc=0
  verify_gateway || rc=$?
  (( rc != 1 )) || die "the gateway serves no venues with the new data"
  (( rc == 0 )) || log "WARNING: new data not checked, no answer from the gateway ($INDOOR_VERIFY_URL)"
fi
swapping=false
rm -rf "$prev" "$work"

if [[ "$INDOOR_KEEP_PBF" != 1 ]]; then
  for f in "${inputs[@]}"; do rm -f "$f" "$f.etag"; done
  log "extracts deleted (INDOOR_KEEP_PBF=1 keeps them)"
fi
log "import done: $INDOOR_DATA_DIR ($(du -sh "$INDOOR_DATA_DIR" | cut -f1))"
