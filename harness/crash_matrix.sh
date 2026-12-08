#!/usr/bin/env bash
# Kill app1 at every saga step (CRASH_AT) and check that app2 finishes each checkout exactly once.
set -euo pipefail
cd "$(dirname "$0")"
python crash_matrix.py
