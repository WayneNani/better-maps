#!/usr/bin/env bash
# Tests of import.sh with stubs for podman, podman-compose and curl: no containers, no network.
# Usage: scripts/tests/scripts_test.sh
set -uo pipefail
scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0
ok() { # <description> <command...>
  local what="$1"; shift
  if "$@"; then echo "ok   $what"; else echo "FAIL $what"; failures=$((failures + 1)); fi
}

mkdir -p "$work/bin"
cat >"$work/bin/podman" <<'STUB'
#!/usr/bin/env bash
echo "podman $*" >>"$T/calls"
STUB
cat >"$work/bin/podman-compose" <<'STUB'
#!/usr/bin/env bash
if [[ "${*: -1}" == filter ]]; then
  echo x >"$INDOOR_CACHE/work/indoor.geojsonseq"
  echo "filter-stats: ok"
  exit 0
fi
[[ "$(cat "$T/import")" != hang ]] || { touch "$T/importing"; exec sleep 60; }
echo new >"$INDOOR_CACHE/data.next/index.json"
echo stats >"$INDOOR_CACHE/data.next/import-stats.txt"
STUB
# The gateway is ready with the data listed in $T/good; without $T/gateway nobody answers.
cat >"$work/bin/curl" <<'STUB'
#!/usr/bin/env bash
[[ -e "$T/gateway" ]] || { printf 000; exit 7; }
if grep -qxF "$(cat "$T/running")" "$T/good"; then printf 200; else printf 503; fi
STUB
chmod +x "$work/bin/"*
ORIG_PATH="$PATH"

setup() { # a gateway that serves the data "old"
  T="$(mktemp -d "$work/case.XXXX")"
  export T PATH="$work/bin:$ORIG_PATH"
  export INDOOR_CACHE="$T/cache" INDOOR_REGIONS=test/bremen INDOOR_SKIP_DISK_CHECK=1 INDOOR_VERIFY_TIMEOUT=0
  # shellcheck disable=SC2016 # expanded by import.sh
  export INDOOR_RESTART_CMD='cat "$INDOOR_CACHE/data/index.json" >"$T/running"'
  mkdir -p "$INDOOR_CACHE/data" "$INDOOR_CACHE/input"
  echo pbf >"$INDOOR_CACHE/input/bremen-latest.osm.pbf"
  echo old | tee "$INDOOR_CACHE/data/index.json" >"$T/running"
  echo ok >"$T/import"
  touch "$T/gateway"
  printf 'old\nnew\n' >"$T/good"
}
run() { "$@" >"$T/log" 2>&1; }
content() { [[ "$(cat "$1" 2>/dev/null)" == "$2" ]]; }
absent() { local f; for f in "$@"; do [[ ! -e "$f" ]] || return 1; done; }
not() { ! "$@"; }

echo "== success"
setup
ok "succeeds" run "$scripts/import.sh"
ok "gateway serves the new data" content "$T/running" new
ok "cleaned up" absent "$INDOOR_CACHE/data.prev" "$INDOOR_CACHE/data.next" "$INDOOR_CACHE/work" \
  "$INDOOR_CACHE/input/bremen-latest.osm.pbf"

echo "== SIGTERM during the import"
setup; echo hang >"$T/import"
setsid "$scripts/import.sh" >"$T/log" 2>&1 &
pid=$!
for _ in $(seq 100); do [[ -e "$T/importing" ]] && break; sleep 0.1; done
kill "$pid"
for _ in $(seq 50); do kill -0 "$pid" 2>/dev/null || break; sleep 0.1; done
ok "ends at once" not kill -0 "$pid" 2>/dev/null
pkill -KILL -s "$pid" 2>/dev/null
wait "$pid"; rc=$?
ok "ends with an error" test "$rc" -ne 0
ok "import container removed" grep -q "podman rm -f -i bettermaps-indoor-import" "$T/calls"
ok "old data in place" content "$INDOOR_CACHE/data/index.json" old
ok "no half data left" absent "$INDOOR_CACHE/data.next" "$INDOOR_CACHE/work"

echo "== the gateway serves no venues with the new data"
setup; echo old >"$T/good"
ok "fails" not run "$scripts/import.sh"
ok "gateway serves the old data" content "$T/running" old
ok "old data in place" content "$INDOOR_CACHE/data/index.json" old
ok "extract kept" test -e "$INDOOR_CACHE/input/bremen-latest.osm.pbf"

echo "== the restart fails with the new data"
setup
# shellcheck disable=SC2016
export INDOOR_RESTART_CMD='v="$(cat "$INDOOR_CACHE/data/index.json")"; [[ "$v" == old ]] && echo old >"$T/running"'
ok "fails" not run "$scripts/import.sh"
ok "gateway serves the old data" content "$T/running" old

echo "== no gateway to ask"
setup; rm "$T/gateway"
ok "succeeds" run "$scripts/import.sh"
ok "gateway serves the new data" content "$T/running" new

if (( failures > 0 )); then echo "$failures failed"; exit 1; fi
echo "all passed"
