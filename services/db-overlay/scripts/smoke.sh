#!/usr/bin/env bash
# Smoke test against a running server: health, auth (401 without and with a wrong token), unknown paths and, with
# DBO_TOKEN set (taken from the environment, never from the command line), one live round: the DB station of Köln
# Hbf, its next departures and the run of the first train with a number, asked twice (the second answer must come
# from the cache). Sends about four requests to DB; run it by hand, not in a loop.
#
# Usage: DBO_TOKEN=... scripts/smoke.sh
# Env:   DBO_URL (default http://127.0.0.1:$DBO_PORT), DBO_SMOKE_NAME/LAT/LON (default Köln Hbf)
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
base="${DBO_URL:-http://127.0.0.1:$DBO_PORT}"
name="${DBO_SMOKE_NAME:-Köln Hbf}"
lat="${DBO_SMOKE_LAT:-50.9430}"
lon="${DBO_SMOKE_LON:-6.9589}"
fail=0
check() { # <name> <expected status> <actual status>
  if [[ "$2" == "$3" ]]; then log "ok   $1 ($3)"; else log "FAIL $1: expected $2, got $3"; fail=1; fi
}
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
# The token goes to curl through a file descriptor, not the command line (process list).
auth_header() { printf 'Authorization: Bearer %s\n' "$1"; }

check healthz 200 "$(status "$base/healthz")"
check "no token" 401 "$(status "$base/v1/departures?eva=8000207")"
check "wrong token" 401 "$(status -H @<(auth_header wrong-token-0123456789abcdef) "$base/v1/departures?eva=8000207")"
check "unknown path" 404 "$(status "$base/index.json")"

if [[ -z "${DBO_TOKEN:-}" ]]; then
  log "DBO_TOKEN not set: live requests skipped"
  exit $fail
fi
check "POST" 405 "$(status -X POST -H @<(auth_header "$DBO_TOKEN") "$base/v1/departures?eva=8000207")"
check "station missing" 400 "$(status -H @<(auth_header "$DBO_TOKEN") "$base/v1/departures")"
check "bad time" 400 "$(status -H @<(auth_header "$DBO_TOKEN") "$base/v1/trip?eva=8000207&number=1&time=soon")"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
get() { # <file> <path?query> -> status
  curl -s -o "$tmp/$1" -w '%{http_code}' -G -H @<(auth_header "$DBO_TOKEN") "${@:3}" "$base$2"
}
st=(--data-urlencode "name=$name" --data-urlencode "lat=$lat" --data-urlencode "lon=$lon")

code="$(get station.json /v1/station "${st[@]}")"
check "station $name" 200 "$code"
[[ "$code" == 200 ]] && python3 -I -c 'import json,sys; s=json.load(open(sys.argv[1]))["station"]; print("  DB station %s %s (%.5f, %.5f)" % (s["eva"], s["name"], s.get("lat",0), s.get("lon",0)))' "$tmp/station.json" >&2

code="$(get deps.json /v1/departures "${st[@]}" --data-urlencode "duration=60")"
check "departures" 200 "$code"
if [[ "$code" != 200 ]]; then
  cat "$tmp/deps.json" >&2; echo >&2
  exit 1
fi
python3 -I -c 'import json,sys
d=json.load(open(sys.argv[1]))
rail=[x for x in d["departures"] if x.get("product") in ("ICE","IC","EC","IR","RB","RE","SBAHN")]
print("  %d departures, %d trains" % (len(d["departures"]), len(rail)))
for x in rail[:8]:
    t=x.get("time") or "-"
    print("  %-8s %-6s %s %s pl %s%s%s -> %s" % (x["line"], x.get("number",""), x["plannedTime"][11:16], t[11:16] if t!="-" else "  -  ",
          x.get("plannedPlatform","?"), (" -> "+x["platform"]) if x.get("platform") else "", " CANCELLED" if x.get("cancelled") else "", x.get("direction","")))' "$tmp/deps.json" >&2

# The first train with a number, asked like the app does (number, start day, planned time at the station).
read -r number category date planned < <(python3 -I -c 'import json,sys
d=json.load(open(sys.argv[1]))
for x in d["departures"]:
    if x.get("number") and x.get("product") in ("ICE","IC","EC","IR","RB","RE","SBAHN"):
        print(x["number"], x.get("category") or "-", x.get("date") or "-", x["plannedTime"]); break
else:
    print("- - - -")' "$tmp/deps.json")
if [[ "$number" == - ]]; then
  log "no train with a number in the next hour: trip skipped"
  exit $fail
fi
args=("${st[@]}" --data-urlencode "number=$number" --data-urlencode "time=$planned")
[[ "$category" != - ]] && args+=(--data-urlencode "category=$category")
[[ "$date" != - ]] && args+=(--data-urlencode "date=$date")
for round in 1 2; do
  res="$(curl -s -o "$tmp/trip.json" -w '%{http_code} %{time_total}' -G -H @<(auth_header "$DBO_TOKEN") "${args[@]}" "$base/v1/trip")"
  read -r code secs <<<"$res"
  check "trip $category $number (round $round, ${secs}s)" 200 "$code"
done
[[ "$code" == 200 ]] && python3 -I -c 'import json,sys
d=json.load(open(sys.argv[1])); t=d["trip"]
print("  %s -> %s (%s), operator %s, %d stops, station stop %d" % (t["line"], t.get("direction"), t.get("date"), t.get("operator","?"), len(t["stops"]), d["stationStop"]))
for s in t["stops"][:12]:
    pa=(s.get("plannedArrival") or "")[11:16]; a=(s.get("arrival") or "")[11:16]
    pd=(s.get("plannedDeparture") or "")[11:16]; dd=(s.get("departure") or "")[11:16]
    print("    %-28s an %5s/%5s ab %5s/%5s pl %s%s%s" % (s["station"]["name"][:28], pa, a, pd, dd, s.get("plannedPlatform",""),
          (" -> "+s["platform"]) if s.get("platform") else "", " CANCELLED" if s.get("cancelled") else ""))' "$tmp/trip.json" >&2

curl -s -H @<(auth_header "$DBO_TOKEN") "$base/v1/status" | python3 -I -c 'import json,sys
d=json.load(sys.stdin); u=d["upstream"]
print("  upstream %s, %d requests to DB, %d failures; caches %s" % (u["state"], u["requests"], u["failures"],
      ", ".join("%s %d/%d/%d" % (k, v["entries"], v["hits"], v["misses"]) for k, v in d["caches"].items())))' >&2
exit $fail
