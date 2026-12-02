#!/usr/bin/env bash
# Creates process instances that wait for the signal "approval-A".
#
# Usage: ./init-instances.sh <count> [payloadBytes] [batchSize]
#   count         number of instances to create (added to those already waiting)
#   payloadBytes  size of the random "filler" variable, sets the persisted payload size (default 2048)
#   batchSize     instances created per request, for progress output (default 5000)
#
# Example: ./init-instances.sh 50000
set -euo pipefail
cd "$(dirname "$0")"
[ -f .env ] && set -a && . ./.env && set +a
BASE="http://localhost:${APP_PORT:-8088}/signal-reproducer"

COUNT=${1:?usage: ./init-instances.sh <count> [payloadBytes] [batchSize]}
PAYLOAD=${2:-2048}
BATCH=${3:-5000}

printf "waiting for the application"
until curl -sf "$BASE/waiting?limit=0" > /dev/null; do printf "."; sleep 2; done
echo

t0=$(date +%s)
done_count=0
while [ "$done_count" -lt "$COUNT" ]; do
  n=$(( COUNT - done_count < BATCH ? COUNT - done_count : BATCH ))
  curl -sf -XPOST "$BASE/seed?count=$n&fillerBytes=$PAYLOAD" > /dev/null
  done_count=$(( done_count + n ))
  echo "created $done_count/$COUNT ($(( $(date +%s) - t0 )) s)"
done

curl -s "$BASE/waiting?limit=0" | jq -r '"instances waiting for approval-A: \(.waitingForSignal), total payload: \(.payloadTotal)"'
