"""Crash matrix: kill app1 (JVM halt, like kill -9) at each saga step and prove recovery.

Runs twice: with the mock provider always CHARGED, and always DECLINED. For each crash point:
recreate app1 with CRASH_AT=<point>, send checkouts of CRASH-SKU through nginx until one lands
on app1 and the replica dies, then keep retrying that checkout with its key (as a client
would). app2's recovery worker finishes the saga once app1's lease expires.

CHARGED  -> 201, order CONFIRMED, charged exactly once, reservation CONSUMED.
DECLINED -> 402, order PAYMENT_DECLINED, charged 0 times, reservation RELEASED: every failure
            undoes what was done before it, even after kill -9.
Both: no stock left reserved, a replay is byte-identical, and every invariant holds at the end.

CRASH-SKU has its own 200 units at W1 (seed.py), so earlier points can't exhaust stock for
later ones. Run from the repo root via harness/crash_matrix.sh (needs docker compose).
"""
import json
import os
import subprocess
import sys
import time
import uuid

import httpx

from common import API_URL, CENTER_LAT, CENTER_LON, CRASH_NODE, CRASH_SKU, PAYMENT_URL, connect

COMPOSE_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "docker-compose.yml")
BEFORE_PAYMENT_RESULT = ["AFTER_ORDER_CREATED", "AFTER_RESERVATION_CONFIRMED", "AFTER_PAYMENT_PENDING",
                         "AFTER_CHARGE_CALL"]
# A decline never reaches PAID or ALLOCATED; its last crash point is after the decline commits.
POINTS = {"CHARGED": BEFORE_PAYMENT_RESULT + ["AFTER_PAID", "AFTER_ALLOCATED"],
          "DECLINED": BEFORE_PAYMENT_RESULT + ["AFTER_PAYMENT_DECLINED"]}
EXPECTED = {  # mode -> (http status, order state, times charged, reservation status)
    "CHARGED": (201, "CONFIRMED", 1, "CONSUMED"),
    "DECLINED": (402, "PAYMENT_DECLINED", 0, "RELEASED"),
}


def compose(*args: str, env_crash: str = "") -> None:
    subprocess.run(["docker", "compose", "-f", COMPOSE_FILE, *args], check=True,
                   env={**os.environ, "CRASH_AT": env_crash}, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def app1_running() -> bool:
    out = subprocess.run(["docker", "compose", "-f", COMPOSE_FILE, "ps", "--status", "running", "--services"],
                         capture_output=True, text=True).stdout
    return "app1" in out.split()


def wait_healthy(client: httpx.Client) -> None:
    for _ in range(120):
        try:
            replicas = {client.get("/health").json()["replica"] for _ in range(4)}
            if replicas == {"app1", "app2"}:
                return
        except (httpx.HTTPError, ValueError, KeyError):
            pass
        time.sleep(1)
    raise RuntimeError("app1 and app2 never both answered /health")


BODY = json.dumps({"customer": {"lat": CENTER_LAT, "lon": CENTER_LON},
                   "lines": [{"sku": CRASH_SKU, "qty": 1}]}).encode()


def post(client: httpx.Client, key: str) -> tuple[int, bytes]:
    try:
        r = client.post("/checkout", content=BODY, headers={"Idempotency-Key": key, "Content-Type": "application/json"})
        return r.status_code, r.content
    except httpx.TransportError:
        return 0, b""


def crash_stock() -> tuple[int, int, int]:
    with connect() as db:
        return db.execute("SELECT available, reserved, sold FROM stock WHERE node_id = %s AND sku = %s",
                          (CRASH_NODE, CRASH_SKU)).fetchone()


def run_point(client: httpx.Client, mode: str, point: str) -> tuple[dict, list[str]]:
    row = {"mode": mode, "point": point}
    compose("up", "-d", "--no-deps", "--force-recreate", "app1", env_crash=point)
    wait_healthy(client)
    crashed_key = None
    for _ in range(40):  # round-robin: about every other request reaches app1
        key = f"crash-{mode}-{point}-{uuid.uuid4()}"
        status, _ = post(client, key)
        if not app1_running() or status == 0 or status >= 500:
            crashed_key = key
            break
    if crashed_key is None:
        return row, [f"{mode} {point}: app1 never crashed"]

    # The client retries with the same key until it gets a real result (recovery runs on app2).
    deadline = time.time() + 150
    status, first = 0, b""
    while time.time() < deadline:
        status, first = post(client, crashed_key)
        if 0 < status < 500 and b"REQUEST_IN_PROGRESS" not in first:
            break
        time.sleep(2)
    with connect() as db:
        order = db.execute("""SELECT o.id::text, o.state, r.status FROM orders o
                              JOIN reservations r ON r.id = o.reservation_id
                              WHERE o.idempotency_key = %s""", (crashed_key,)).fetchone()
    if order is None:
        return row, [f"{mode} {point}: no order for the crashed key (status {status})"]
    order_id, state, reservation = order
    charged = httpx.get(f"{PAYMENT_URL}/admin/charges/{order_id}/count").json()["count"]
    replay_status, replay = post(client, crashed_key)
    available, reserved, sold = crash_stock()
    row.update(status=status, state=state, charged=charged, reservation=reservation,
               replay=(replay_status, replay) == (status, first),
               available=available, reserved=reserved, sold=sold)

    want_status, want_state, want_charged, want_reservation = EXPECTED[mode]
    problems = []
    if (status, state, charged, reservation) != (want_status, want_state, want_charged, want_reservation):
        problems.append(f"{mode} {point}: got {status} {state} charged {charged}x reservation {reservation}, "
                        f"want {want_status} {want_state} charged {want_charged}x reservation {want_reservation}")
    if reserved != 0:
        problems.append(f"{mode} {point}: {reserved} units of {CRASH_SKU} still reserved")
    if not row["replay"]:
        problems.append(f"{mode} {point}: replay differs")
    row["ok"] = not problems
    print(f"  {mode:<8} {point:<28} -> {status} {state}, charged {charged}x, reservation {reservation}; "
          f"{CRASH_SKU} at {CRASH_NODE}: available {available}, reserved {reserved}, sold {sold}")
    return row, problems


def print_table(rows: list[dict]) -> None:
    header = ("mode", "crash point", "status", "order state", "charged", "reservation",
              "avail", "resvd", "sold", "replay", "ok")
    lines = [header] + [(r["mode"], r["point"], str(r.get("status", "-")), r.get("state", "-"),
                         f"{r['charged']}x" if "charged" in r else "-", r.get("reservation", "-"),
                         str(r.get("available", "-")), str(r.get("reserved", "-")), str(r.get("sold", "-")),
                         "identical" if r.get("replay") else "DIFFERS", "OK" if r.get("ok") else "FAIL")
                        for r in rows]
    widths = [max(len(line[i]) for line in lines) for i in range(len(header))]
    for n, line in enumerate(lines):
        print("  " + "  ".join(cell.ljust(w) for cell, w in zip(line, widths)))
        if n == 0:
            print("  " + "  ".join("-" * w for w in widths))


def main() -> int:
    rows, problems = [], []
    available, reserved, sold = crash_stock()
    print(f"  start: {CRASH_SKU} at {CRASH_NODE}: available {available}, reserved {reserved}, sold {sold}")
    with httpx.Client(base_url=API_URL, timeout=60) as client:
        for mode, points in POINTS.items():
            httpx.post(f"{PAYMENT_URL}/admin/mode", json={"always": mode})
            sold_before = crash_stock()[2]
            for point in points:
                row, found = run_point(client, mode, point)
                rows.append(row)
                problems += found
            if mode == "DECLINED" and crash_stock()[2] != sold_before:
                problems.append(f"DECLINED run sold {crash_stock()[2] - sold_before} units of {CRASH_SKU}")
    compose("up", "-d", "--no-deps", "--force-recreate", "app1")
    httpx.post(f"{PAYMENT_URL}/admin/mode", json={"always": None})
    print()
    print_table(rows)
    # Flush first: with output going to a file, the child's lines would otherwise land before ours.
    print(flush=True)
    invariants = subprocess.run([sys.executable, "check_invariants.py", "--payments"]).returncode
    for p in problems:
        print("  PROBLEM:", p)
    ok = not problems and invariants == 0
    print("CRASH MATRIX PASS" if ok else "CRASH MATRIX FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
