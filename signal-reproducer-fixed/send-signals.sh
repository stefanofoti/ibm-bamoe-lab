#!/usr/bin/env bash
# Sends <total> signals, <parallel> at a time, each one to a different waiting instance,
# through ProcessService.signalProcessInstance.
#
# Usage: ./send-signals.sh <parallel> <total> [timeoutSeconds]
#   Example: ./send-signals.sh 10 1000      (10 signals at a time, 1000 in total)
#            ./send-signals.sh 10 1000 120  (client timeout of 120 s per signal)
#   timeoutSeconds: client-side timeout per signal (default: SIGNAL_TIMEOUT from .env, else 45).
#   A timed-out signal is recorded as TIMEOUT. The server keeps processing it: the client only
#   stops waiting, so that instance may still be signalled.
#
# For every signal it prints and records:
#   - the time to handle the signal (server side, and as seen by the client)
#   - every database query it ran: rows returned, bytes read, time
# Output: runs/<timestamp>/signals.csv (one row per signal), runs/<timestamp>/queries.csv
# (one row per database query) and a summary at the end.
set -euo pipefail
cd "$(dirname "$0")"
export LC_ALL=C
[ -f .env ] && set -a && . ./.env && set +a
BASE="http://localhost:${APP_PORT:-8088}/signal-reproducer"

PARALLEL=${1:?usage: ./send-signals.sh <parallel> <total> [timeoutSeconds]}
TOTAL=${2:?usage: ./send-signals.sh <parallel> <total> [timeoutSeconds]}
TIMEOUT=${3:-${SIGNAL_TIMEOUT:-45}}

waiting=$(curl -sf "$BASE/waiting?limit=0" | jq -r .waitingForSignal)
if [ "$waiting" -lt "$TOTAL" ]; then
  echo "only $waiting instances are waiting, $TOTAL needed: run ./init-instances.sh first" >&2
  exit 1
fi

RUN="runs/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$RUN/raw"
# network shaping actually applied (not just what .env says)
NET=$(docker exec signal_reproducer_fixed_db_network tc qdisc show dev eth0 2>/dev/null | grep -oE '(delay|rate) [^ ]+' | tr '\n' ' ')
echo "network (applied): ${NET:-no limits} | waiting=$waiting | parallel=$PARALLEL total=$TOTAL timeout=${TIMEOUT}s | output: $RUN"
echo "processInstanceId,httpCode,clientMs,signalMs,queryCount,totalRows,totalBytes" > "$RUN/signals.csv"
echo "processInstanceId,rows,bytes,ms,params,sql" > "$RUN/queries.csv"

# one signal: call the endpoint, print one line, keep the JSON
signal_one() {
  local id=$1 out=$RUN/raw/$1.json
  local meta code secs rc=0
  meta=$(curl -s --max-time "$TIMEOUT" -o "$out" -w '%{http_code} %{time_total}' -XPOST "$BASE/signal/$id") || rc=$?
  read -r code secs <<< "$meta"
  if [ "$rc" -eq 28 ]; then   # curl: operation timed out
    echo "TMO TIMEOUT client=${TIMEOUT}s (no response within the timeout)"
    echo "TIMEOUT $secs" > "$out.meta"
    return 0
  fi
  jq -r --arg code "$code" --arg secs "$secs" '
    "\(if $code == "200" then "ok " else "ERR" end) \($code) client=\(($secs|tonumber)*1000|floor)ms signal=\(.signalMs)ms queries=\(.queryCount) rows=\(.totalRows) bytes=\(.totalBytes)\(if .error then " error=" + .error else "" end)"
  ' "$out" 2>/dev/null || echo "ERR $code client=${secs}s (no JSON response)"
  echo "$code $secs" > "$out.meta"
}
export -f signal_one
export BASE RUN TIMEOUT

t0=$(date +%s%N)
curl -sf "$BASE/waiting?limit=$TOTAL" | jq -r '.sampleIds[]' | xargs -P "$PARALLEL" -I{} bash -c 'signal_one {}'
wall_ms=$(( ($(date +%s%N) - t0) / 1000000 ))

# collect CSVs
for meta in "$RUN"/raw/*.json.meta; do
  out=${meta%.meta}; id=$(basename "$out" .json)
  read -r code secs < "$meta"
  client_ms=$(awk "BEGIN{printf \"%d\", $secs*1000}")
  if jq -e . "$out" > /dev/null 2>&1; then
    jq -r --arg id "$id" --arg code "$code" --arg c "$client_ms" \
      '[$id, $code, $c, .signalMs, .queryCount, .totalRows, .totalBytes] | @csv' "$out" >> "$RUN/signals.csv"
    jq -r --arg id "$id" \
      '.queries[] | [$id, .rows, .bytes, .ms, (.params | to_entries | map(.value) | join(" ")), .sql] | @csv' "$out" >> "$RUN/queries.csv"
  else
    echo "\"$id\",\"$code\",\"$client_ms\",,,," >> "$RUN/signals.csv"
  fi
done

# summary
stats() {  # column index of signals.csv → "min median p95 max" in seconds
  tail -n +2 "$RUN/signals.csv" | tr -d '"' | cut -d, -f"$1" | grep -E '^[0-9]+$' | sort -n |
    awk '{v[NR]=$1} END {if (!NR) {print "n/a"; exit}
      printf "min %.2fs  median %.2fs  p95 %.2fs  max %.2fs", v[1]/1000, v[int((NR+1)/2)]/1000, v[int(NR*0.95+0.999)]/1000, v[NR]/1000}'
}
ok=$(tail -n +2 "$RUN/signals.csv" | tr -d '"' | awk -F, '$2==200' | wc -l)
timeouts=$(tail -n +2 "$RUN/signals.csv" | tr -d '"' | awk -F, '$2=="TIMEOUT"' | wc -l)
scan=$(tail -n +2 "$RUN/queries.csv" | tr -d '"' | awk -F, '
  /FROM event_types, process_instances/ && $2 > 0 {n++; r+=$2; b+=$3; t+=$4; if ($2 > maxr) maxr=$2; if ($3 > maxb) maxb=$3}
  !/FROM event_types, process_instances/ {o++; ot+=$4}
  END {
    if (n) printf "scans (event_types, process_instances): %d with rows, avg %d rows / %.1f MB / %.2fs each, max %d rows / %.1f MB; %.1f MB read in total\n", n, r/n, b/n/1048576, t/n/1000, maxr, maxb/1048576, b/1048576
    else print "scans: no data (only completed signals report their queries)"
    if (o) printf "                    other queries: %d, avg %.2fs each", o, ot/o/1000 }')
echo
echo "================ summary"
echo "signals:            $ok ok / $timeouts timed out (> ${TIMEOUT}s) / $(( TOTAL - ok - timeouts )) failed, wall time $(awk "BEGIN{printf \"%.1f\", $wall_ms/1000}")s, $(awk "BEGIN{printf \"%.2f\", $TOTAL/($wall_ms/1000)}") signals/s"
echo "signal time:        $(stats 4)   (server side)"
echo "client time:        $(stats 3)"
echo "database responses: $scan"
echo "details:            $RUN/signals.csv, $RUN/queries.csv"
rm -rf "$RUN/raw"
