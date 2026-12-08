#!/usr/bin/env bash
# kill -9 BOTH replicas in the middle of a load run, start them again, then prove the system
# finished everything on its own: all checkouts get an answer, replays match, every order is
# final (CONFIRMED, PAYMENT_DECLINED or FAILED), reserved stock is 0 six minutes after the
# kill, and every invariant holds. While both are down nginx answers 502 and load.py retries
# with the same key; after the restart the recovery workers take over the orphaned sagas.
set -euo pipefail
cd "$(dirname "$0")"
COMPOSE="docker compose -f ../docker-compose.yml"

python load.py --n "${N:-5000}" &
LOAD_PID=$!
sleep "${KILL_AFTER:-5}"
echo "kill_both: kill -9 app1 and app2 at $(date +%T)"
docker kill -s KILL "$($COMPOSE ps -q app1)" "$($COMPOSE ps -q app2)" >/dev/null
KILLED_AT=$(date +%s)
sleep "${DOWN_FOR:-10}"
echo "kill_both: starting app1 and app2 at $(date +%T)"
$COMPOSE start app1 app2

LOAD_STATUS=0
wait "$LOAD_PID" || LOAD_STATUS=$?

REMAINING=$(( KILLED_AT + 360 - $(date +%s) ))
if (( REMAINING > 0 )); then
  echo "kill_both: waiting ${REMAINING}s so 6 minutes have passed since the kill"
  sleep "$REMAINING"
fi

INVARIANTS_STATUS=0
python check_invariants.py --payments --expect-no-reserved --expect-final || INVARIANTS_STATUS=$?

if (( LOAD_STATUS == 0 && INVARIANTS_STATUS == 0 )); then
  echo "KILL BOTH PASS"
else
  echo "KILL BOTH FAIL (load exit $LOAD_STATUS, invariants exit $INVARIANTS_STATUS)"
  exit 1
fi
