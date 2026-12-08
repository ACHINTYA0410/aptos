"""Live monitor: once a second, stock totals, orders by state, and invariant violations.

Violations must stay 0 the whole time, including while a replica is being killed.
Usage: python watch.py [--once]
"""
import argparse
import time

import psycopg

from common import connect

TOTALS = "SELECT sum(available), sum(reserved), sum(sold), sum(initial) FROM stock"
STATES = "SELECT state, count(*) FROM orders GROUP BY state ORDER BY state"
VIOLATIONS = """
    SELECT
      (SELECT count(*) FROM stock WHERE available + reserved + sold <> initial OR available < safety_stock),
      (SELECT count(*) FROM stock s LEFT JOIN (
           SELECT l.node_id, l.sku, sum(l.qty) AS held FROM reservation_lines l
           JOIN reservations r ON r.id = l.reservation_id
           WHERE r.status IN ('HELD', 'CHECKING_OUT') GROUP BY l.node_id, l.sku) h
         ON h.node_id = s.node_id AND h.sku = s.sku
       WHERE s.reserved <> coalesce(h.held, 0))
"""


def snapshot(db) -> str:
    available, reserved, sold, initial = db.execute(TOTALS).fetchone()
    states = " ".join(f"{s}={n}" for s, n in db.execute(STATES).fetchall()) or "no orders"
    broken_rows, holds_mismatch = db.execute(VIOLATIONS).fetchone()
    return (f"{time.strftime('%H:%M:%S')}  available={available} reserved={reserved} sold={sold} "
            f"(initial={initial})  |  {states}  |  violations={broken_rows + holds_mismatch}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--once", action="store_true")
    once = parser.parse_args().once
    while True:
        try:
            with connect() as db:
                while True:
                    print(snapshot(db), flush=True)
                    if once:
                        raise SystemExit(0)
                    time.sleep(1)
        except psycopg.OperationalError as e:  # Postgres restarting: keep watching
            print(f"{time.strftime('%H:%M:%S')}  database unavailable: {e}", flush=True)
            time.sleep(1)
