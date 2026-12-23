#!/usr/bin/env bash
# Tests of import.sh, install-data.sh and fetch-data.sh with stubs for podman, podman-compose and curl: no containers,
# no network. Usage: scripts/tests/scripts_test.sh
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
[[ "$1" != ps ]] || exit 0   # no compose containers
STUB
# The import writes new data, or hangs, or fails.
cat >"$work/bin/podman-compose" <<'STUB'
#!/usr/bin/env bash
service="${*: -1}"
echo "compose $service" >>"$T/calls"
next="$OSRM_CACHE/$OSRM_REGION/$OSRM_IMPORT_DIR"
mkdir -p "$next"
[[ "$service" != filter ]] || { echo pbf >"$next/$OSRM_REGION.osm.pbf"; exit 0; }
case "$(cat "$T/import")" in
  hang) touch "$T/importing"; exec sleep 60 ;;
  fail) echo "import-stats: exit=137 "; exit 137 ;;
esac
echo new >"$next/version"
echo "import-stats: exit=0 "
STUB
# The gateway answers what the "server" serves: ready with the versions listed in $T/good, nothing without $T/gateway.
cat >"$work/bin/curl" <<'STUB'
#!/usr/bin/env bash
echo "curl $*" >>"$T/calls"
if [[ "${*: -1}" == */readyz ]]; then
  [[ -e "$T/gateway" ]] || { printf 000; exit 7; }
  [[ "$(cat "$T/gateway")" != old-gateway ]] || { printf 404; exit 0; }
  if grep -qxF "$(cat "$T/running")" "$T/good"; then printf 200; else printf 503; fi
  exit 0
fi
exit 28   # timeout
STUB
chmod +x "$work/bin/"*

setup() { # a server that serves the version "old"
  T="$(mktemp -d "$work/case.XXXX")"
  export T PATH="$work/bin:$ORIG_PATH"
  export OSRM_CACHE="$T/cache" OSRM_EXTRACT=test/bremen OSRM_REGION=bremen OSRM_SKIP_DISK_CHECK=1
  export ROUTE_VERIFY_DELAY=0 ROUTE_VERIFY_TIMEOUT=1 ROUTE_VERIFY_INTERVAL=0.2
  # What systemctl does: start with the data that is in place.
  # shellcheck disable=SC2016 # expanded by the scripts
  export ROUTE_STOP_CMD='echo stop >>"$T/calls"; echo none >"$T/running"'
  # shellcheck disable=SC2016
  export ROUTE_RESTART_CMD='echo restart >>"$T/calls"; cat "$OSRM_CACHE/bremen/data/version" >"$T/running"'
  region="$OSRM_CACHE/bremen"
  mkdir -p "$region/data" "$OSRM_CACHE/input"
  echo pbf >"$OSRM_CACHE/input/bremen-latest.osm.pbf"
  echo old >"$region/data/version"
  echo old >"$T/running"
  echo ok >"$T/import"
  echo yes >"$T/gateway"
  printf 'old\nnew\n' >"$T/good"
}
ORIG_PATH="$PATH"
run() { "$@" >"$T/log" 2>&1; }
content() { [[ "$(cat "$1" 2>/dev/null)" == "$2" ]]; }
absent() { local f; for f in "$@"; do [[ ! -e "$f" ]] || return 1; done; }
not() { ! "$@"; }

echo "== import: success"
setup
ok "succeeds" run "$scripts/import.sh"
ok "server runs with the new data" content "$T/running" new
ok "old data deleted" absent "$region/data.prev" "$region/data.next" "$region/data.failed"
ok "old data deleted only after the check" grep -q readyz "$T/calls"

echo "== import: osrm-extract fails"
setup; echo fail >"$T/import"
ok "fails" not run "$scripts/import.sh"
ok "server runs again with the old data" content "$T/running" old
ok "old data in place" content "$region/data/version" old

for signal in TERM INT; do
  echo "== import: SIG$signal during osrm-extract"
  setup; echo hang >"$T/import"
  # In a new session like under systemd; bash ignores SIGINT in background jobs, env resets it.
  setsid env --default-signal=INT "$scripts/import.sh" >"$T/log" 2>&1 &
  pid=$!
  for _ in $(seq 100); do [[ -e "$T/importing" ]] && break; sleep 0.1; done
  ok "server is stopped meanwhile" content "$T/running" none
  kill -s "$signal" "$pid"
  for _ in $(seq 50); do kill -0 "$pid" 2>/dev/null || break; sleep 0.1; done
  ok "ends at once" not kill -0 "$pid" 2>/dev/null
  pkill -KILL -s "$pid" 2>/dev/null
  wait "$pid"; rc=$?
  ok "ends with an error" test "$rc" -ne 0
  ok "server runs again with the old data" content "$T/running" old
  ok "import container removed" grep -q "podman rm -f -i bettermaps-route-import" "$T/calls"
  ok "no half data left" absent "$region/data.next"
done

echo "== import: the server computes no routes with the new data"
setup; echo old >"$T/good"
ok "fails" not run "$scripts/import.sh"
ok "server runs with the old data" content "$T/running" old
ok "old data in place" content "$region/data/version" old
ok "new data kept for a look" content "$region/data.failed/version" new
echo new >>"$T/good"
ok "the next import succeeds" run "$scripts/import.sh"
ok "failed data deleted" absent "$region/data.failed" "$region/data.prev"

echo "== import: the server does not start with the new data"
setup
# shellcheck disable=SC2016
export ROUTE_RESTART_CMD='v="$(cat "$OSRM_CACHE/bremen/data/version")"; [[ "$v" == old ]] && echo old >"$T/running"'
ok "fails" not run "$scripts/import.sh"
ok "server runs with the old data" content "$T/running" old

for gateway in none old-gateway; do
  echo "== import: check not possible ($gateway)"
  setup
  if [[ $gateway == none ]]; then export ROUTE_VERIFY_URL=""; else echo old-gateway >"$T/gateway"; unset ROUTE_VERIFY_URL; fi
  ok "succeeds" run "$scripts/import.sh"
  ok "server runs with the new data" content "$T/running" new
  ok "old data kept" content "$region/data.prev/version" old
  unset ROUTE_VERIFY_URL
done

echo "== import: first import, no old data"
setup; rm -rf "$region/data"
ok "succeeds" run "$scripts/import.sh"
ok "server runs with the new data" content "$T/running" new

echo "== install-data"
install_dir() {
  mkdir -p "$T/incoming"
  local e
  for e in mldgr partition cells cell_metrics properties; do echo x >"$T/incoming/bremen.osrm.$e"; done
  echo new >"$T/incoming/version"
  echo "region=bremen osrm=v6.0.0 exit=0 " >"$T/incoming/import-stats.txt"
}
setup; install_dir
ok "succeeds" run "$scripts/install-data.sh" "$T/incoming"
ok "server runs with the new data" content "$T/running" new
setup; install_dir; echo old >"$T/good"
ok "fails if the server computes no routes" not run "$scripts/install-data.sh" "$T/incoming"
ok "server runs with the old data" content "$T/running" old

echo "== fetch-data"
setup
ok "fails on a stalled download" not run "$scripts/fetch-data.sh"
ok "aborts stalled transfers" grep -q -- "--speed-limit [0-9]* --speed-time [0-9]*" "$T/calls"
ok "keeps the old extract" content "$OSRM_CACHE/input/bremen-latest.osm.pbf" pbf

if (( failures > 0 )); then echo "$failures failed"; exit 1; fi
echo "all passed"
