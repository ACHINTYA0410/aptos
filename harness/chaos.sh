#!/usr/bin/env bash
# kill -9 a replica (TARGET, default app1) in the middle of a load run, then prove nothing leaked:
# all checkouts get an answer, replays match, reserved stock is 0 six minutes after the
# kill, and every invariant holds. Run `python watch.py` in another terminal to watch it live.
set -euo pipefail
cd "$(dirname "$0")"
COMPOSE="docker compose -f ../docker-compose.yml"
TARGET="${TARGET:-app1}"

python load.py --n "${N:-5000}" &
LOAD_PID=$!
sleep "${KILL_AFTER:-5}"
echo "chaos: kill -9 $TARGET at $(date +%T)"
docker kill -s KILL "$($COMPOSE ps -q "$TARGET")" >/dev/null
KILLED_AT=$(date +%s)

LOAD_STATUS=0
wait "$LOAD_PID" || LOAD_STATUS=$?

REMAINING=$(( KILLED_AT + 360 - $(date +%s) ))
if (( REMAINING > 0 )); then
  echo "chaos: waiting ${REMAINING}s so 6 minutes have passed since the kill"
  sleep "$REMAINING"
fi

INVARIANTS_STATUS=0
python check_invariants.py --payments --expect-no-reserved || INVARIANTS_STATUS=$?

echo "chaos: restarting $TARGET"
$COMPOSE start "$TARGET"

if (( LOAD_STATUS == 0 && INVARIANTS_STATUS == 0 )); then
  echo "CHAOS PASS"
else
  echo "CHAOS FAIL (load exit $LOAD_STATUS, invariants exit $INVARIANTS_STATUS)"
  exit 1
fi
