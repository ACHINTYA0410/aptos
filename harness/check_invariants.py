"""Check every invariant straight from Postgres (and, optionally, the payment provider).

Prints a PASS/FAIL table and exits 1 if anything failed.

Usage: python check_invariants.py [--payments] [--expect-no-reserved] [--expect-final]
"""
import argparse
import sys

import httpx

from common import PAYMENT_URL, connect

# Each check is a query that returns the offending rows; no rows = PASS.
CHECKS = [
    ("units conserved: sold + reserved + available = initial", """
        SELECT node_id, sku, initial, available, reserved, sold FROM stock
        WHERE available + reserved + sold <> initial"""),
    ("safety stock never sold online: available >= safety_stock", """
        SELECT node_id, sku, available, safety_stock FROM stock WHERE available < safety_stock"""),
    ("reserved = units held by live reservations (HELD, CHECKING_OUT)", """
        SELECT s.node_id, s.sku, s.reserved, coalesce(h.held, 0) AS held
        FROM stock s LEFT JOIN (
            SELECT l.node_id, l.sku, sum(l.qty) AS held
            FROM reservation_lines l JOIN reservations r ON r.id = l.reservation_id
            WHERE r.status IN ('HELD', 'CHECKING_OUT')
            GROUP BY l.node_id, l.sku) h ON h.node_id = s.node_id AND h.sku = s.sku
        WHERE s.reserved <> coalesce(h.held, 0)"""),
    ("sold = units shipped (no unit sold twice, none sold unshipped)", """
        SELECT s.node_id, s.sku, s.sold, coalesce(x.shipped, 0) AS shipped
        FROM stock s LEFT JOIN (
            SELECT sh.node_id, l.sku, sum(l.qty) AS shipped
            FROM shipment_lines l JOIN shipments sh ON sh.id = l.shipment_id
            GROUP BY sh.node_id, l.sku) x ON x.node_id = s.node_id AND x.sku = s.sku
        WHERE s.sold <> coalesce(x.shipped, 0)"""),
    ("every shipment line ships from a node that stocks that SKU", """
        SELECT sh.order_id, sh.node_id, l.sku FROM shipment_lines l JOIN shipments sh ON sh.id = l.shipment_id
        LEFT JOIN stock s ON s.node_id = sh.node_id AND s.sku = l.sku
        WHERE s.node_id IS NULL OR s.initial < l.qty"""),
    ("shipments exist only for CONFIRMED/ALLOCATED orders", """
        SELECT DISTINCT o.id, o.state FROM shipments sh JOIN orders o ON o.id = sh.order_id
        WHERE o.state NOT IN ('CONFIRMED', 'ALLOCATED')"""),
    ("a CONSUMED reservation has exactly one sold order", """
        SELECT r.id FROM reservations r LEFT JOIN orders o ON o.reservation_id = r.id
        WHERE r.status = 'CONSUMED' AND (o.id IS NULL OR o.state NOT IN ('CONFIRMED', 'ALLOCATED'))"""),
    ("COMPLETED idempotency keys carry a stored response", """
        SELECT key FROM idempotency_keys
        WHERE status = 'COMPLETED' AND (response_code IS NULL OR response_body IS NULL)"""),
    ("finished orders have their key COMPLETED (exactly one result per key)", """
        SELECT o.id, o.state, k.status FROM orders o JOIN idempotency_keys k ON k.key = o.idempotency_key
        WHERE o.state IN ('CONFIRMED', 'PAYMENT_DECLINED', 'FAILED', 'PAYMENT_UNKNOWN') AND k.status <> 'COMPLETED'"""),
]

NO_RESERVED = ("reserved stock is 0 (all holds expired or resolved)", """
    SELECT node_id, sku, reserved FROM stock WHERE reserved <> 0""")

ALL_FINAL = ("every order is final (CONFIRMED, PAYMENT_DECLINED or FAILED)", """
    SELECT id, state FROM orders WHERE state NOT IN ('CONFIRMED', 'PAYMENT_DECLINED', 'FAILED')""")


def payment_violations(db) -> list:
    """Money matches orders: CONFIRMED charged once and kept; anything else holds no money."""
    charges = {c["charge_id"]: c for c in httpx.get(f"{PAYMENT_URL}/admin/charges", timeout=30).json()}
    bad = []
    for order_id, state in db.execute("SELECT id::text, state FROM orders").fetchall():
        charge = charges.get(order_id, {"status": "NOT_FOUND", "count": 0})
        if charge["count"] > 1:
            bad.append((order_id, state, "charged more than once"))
        elif state in ("CONFIRMED", "ALLOCATED") and charge["status"] != "CHARGED":
            bad.append((order_id, state, f"order shipped but payment is {charge['status']}"))
        elif state in ("PAYMENT_DECLINED", "FAILED") and charge["status"] == "CHARGED":
            bad.append((order_id, state, "order failed but money was kept"))
    return bad


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--payments", action="store_true", help="also reconcile with the mock payment provider")
    parser.add_argument("--expect-no-reserved", action="store_true", help="assert reserved = 0 everywhere")
    parser.add_argument("--expect-final", action="store_true", help="assert no order is still in progress")
    args = parser.parse_args()

    checks = (CHECKS + ([NO_RESERVED] if args.expect_no_reserved else [])
              + ([ALL_FINAL] if args.expect_final else []))
    failed = 0
    with connect() as db:
        print(f"{'RESULT':<6}  CHECK")
        for name, sql in checks:
            rows = db.execute(sql).fetchall()
            print(f"{'PASS' if not rows else 'FAIL':<6}  {name}" + (f"  ({len(rows)} rows, e.g. {rows[:3]})" if rows else ""))
            failed += bool(rows)
        if args.payments:
            rows = payment_violations(db)
            print(f"{'PASS' if not rows else 'FAIL':<6}  payments reconcile with orders"
                  + (f"  ({len(rows)} orders, e.g. {rows[:3]})" if rows else ""))
            failed += bool(rows)
    print(f"\n{'ALL INVARIANTS HOLD' if not failed else f'{failed} CHECK(S) FAILED'}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
