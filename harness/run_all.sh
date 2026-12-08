#!/usr/bin/env bash
# Everything, in order, with a summary. Run from anywhere; needs docker compose and
# `pip install -r harness/requirements.txt`.
set -uo pipefail
cd "$(dirname "$0")"
COMPOSE="docker compose -f ../docker-compose.yml"
declare -a SUMMARY

step() {
  local name=$1; shift
  echo; echo "=== $name ==="
  if "$@"; then SUMMARY+=("PASS  $name"); else SUMMARY+=("FAIL  $name"); fi
}

compose_up() {
  $COMPOSE up -d --build || return 1
  # Wait until BOTH replicas answer: one booting a few seconds after the other is normal.
  for _ in $(seq 120); do
    local seen
    seen=$(for _ in 1 2 3 4; do curl -s http://localhost:8080/health; done)
    if [[ $seen == *'"app1"'* && $seen == *'"app2"'* ]]; then return 0; fi
    sleep 1
  done
  return 1
}

step "compose up"            compose_up
step "preflight"             python preflight.py
if [[ "${SUMMARY[*]}" == *FAIL* ]]; then
  printf '%s\n' "${SUMMARY[@]}"; echo "Stopping: the harness cannot reach the system under test."; exit 1
fi
step "seed"                  python seed.py --seed 42
step "load (5000 checkouts)" python load.py --n 5000
step "invariants after load" python check_invariants.py --payments
step "seed (fresh stock)"    python seed.py --seed 43
step "crash matrix"          python crash_matrix.py
step "seed (fresh stock)"    python seed.py --seed 44
step "chaos (kill -9 app1)"  bash chaos.sh
step "allocation benchmark"  python alloc_bench.py

echo; echo "=== SUMMARY ==="
printf '%s\n' "${SUMMARY[@]}"
[[ "${SUMMARY[*]}" != *FAIL* ]]
