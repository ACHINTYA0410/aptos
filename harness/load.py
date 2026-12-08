"""Concurrent checkouts through nginx, then an idempotency replay audit.

1. N inline checkouts ({customer, lines}) across the 50 scarce SKUs, each with its own random
   Idempotency-Key. Like a real client, a call that gets no result (connection error, any 5xx,
   or 409 REQUEST_IN_PROGRESS) is retried with the SAME key until it does. The API never
   stores a 5xx, so a 5xx is never "the" result of a key.
2. Replays R random keys: status and body must be byte-identical and no order may be created.

Usage: python load.py [--n 5000] [--concurrency 200] [--replays 500] [--hot] [--seed 1]
Exit 1 if any replay differs or creates an order.
"""
import argparse
import asyncio
import json
import random
import statistics
import sys
import time
import uuid
from collections import Counter

import httpx

from common import API_URL, CENTER_LAT, CENTER_LON, connect

RETRY_FOR_SECONDS = 120


def is_result(status: int, body: bytes) -> bool:
    return status < 500 and not (status == 409 and b"REQUEST_IN_PROGRESS" in body)


async def send(client: httpx.AsyncClient, key: str, body: bytes) -> tuple[int, bytes, float]:
    """POST /checkout until it returns a real result. Returns (status, body, seconds)."""
    started = time.perf_counter()
    while True:
        try:
            r = await client.post("/checkout", content=body,
                                  headers={"Idempotency-Key": key, "Content-Type": "application/json"})
            if is_result(r.status_code, r.content):
                return r.status_code, r.content, time.perf_counter() - started
        except httpx.TransportError:
            pass
        if time.perf_counter() - started > RETRY_FOR_SECONDS:
            return 0, b"gave up", time.perf_counter() - started
        await asyncio.sleep(1)


def make_cart(rng: random.Random, skus: list[str]) -> bytes:
    lines = [{"sku": sku, "qty": rng.randint(1, 2)} for sku in rng.sample(skus, rng.randint(1, min(3, len(skus))))]
    customer = {"lat": CENTER_LAT + rng.uniform(-0.3, 0.3), "lon": CENTER_LON + rng.uniform(-0.3, 0.3)}
    return json.dumps({"customer": customer, "lines": lines}).encode()


def label(status: int, body: bytes) -> str:
    try:
        parsed = json.loads(body)
        return f"{status} {parsed.get('error') or parsed.get('state')}"
    except ValueError:
        return str(status)


def out_of_stock_sku(status: int, body: bytes) -> str | None:
    if status != 409:
        return None
    parsed = json.loads(body)
    return parsed.get("sku") if parsed.get("error") == "OUT_OF_STOCK" else None


def print_sell_through(skus: list[str], results) -> None:
    """Per SKU, in units above safety stock: did the stock sell, and who was told it was gone?

    A SKU that answered 409 yet still has sellable units is only SUSPECT: those units may have
    been held by other carts at the time and released later (declines, expiries). The app logs
    "OUT_OF_STOCK after N lost races" when a 409 was given while stock still showed as available.
    """
    rejected = Counter(sku for status, body, _ in results if (sku := out_of_stock_sku(status, body)))
    with connect() as db:
        rows = db.execute("""SELECT sku, sum(initial - safety_stock), sum(sold), sum(reserved),
                                    sum(available - safety_stock)
                             FROM stock WHERE sku = ANY(%s) GROUP BY sku ORDER BY sku""", (skus,)).fetchall()
        orders, units = db.execute("""SELECT count(DISTINCT o.id), coalesce(sum(l.qty), 0) FROM orders o
                                      JOIN shipments s ON s.order_id = o.id
                                      JOIN shipment_lines l ON l.shipment_id = s.id
                                      WHERE o.state = 'CONFIRMED'""").fetchone()
    print("sell-through (units above safety stock):")
    print(f"  {'sku':<8} {'sellable':>8} {'sold':>6} {'reserved':>8} {'left':>6} {'409s':>6}")
    totals = [0, 0, 0, 0, 0]
    for sku, sellable, sold, reserved, left in rows:
        print(f"  {sku:<8} {sellable:>8} {sold:>6} {reserved:>8} {left:>6} {rejected[sku]:>6}")
        totals = [t + v for t, v in zip(totals, (sellable, sold, reserved, left, rejected[sku]))]
    print(f"  {'TOTAL':<8} {totals[0]:>8} {totals[1]:>6} {totals[2]:>8} {totals[3]:>6} {totals[4]:>6}")
    print(f"  units per confirmed order: {units / orders if orders else 0:.2f} ({units} units, {orders} orders)")
    suspects = [sku for sku, *_, left in rows if left > 0 and rejected[sku] > 0]
    print(f"  SKUs with 409s and sellable units left (suspect false out-of-stock): {len(suspects)}"
          + (f" {suspects}" if suspects else ""))


async def run(args) -> int:
    rng = random.Random(args.seed)
    skus = ["SKU-00", "SKU-01", "SKU-02"] if args.hot else [f"SKU-{i:02d}" for i in range(50)]
    requests = [(str(uuid.uuid4()), make_cart(rng, skus)) for _ in range(args.n)]
    limits = httpx.Limits(max_connections=args.concurrency, max_keepalive_connections=args.concurrency)
    gate = asyncio.Semaphore(args.concurrency)

    async with httpx.AsyncClient(base_url=API_URL, timeout=60, limits=limits) as client:
        async def one(key, body):
            async with gate:
                return await send(client, key, body)

        started = time.perf_counter()
        results = await asyncio.gather(*(one(k, b) for k, b in requests))
        elapsed = time.perf_counter() - started

        latencies = sorted(r[2] for r in results)
        print(f"checkouts: {args.n} in {elapsed:.1f}s = {args.n / elapsed:.0f}/s"
              f"  p50 {statistics.median(latencies) * 1000:.0f} ms  p95 {latencies[int(0.95 * len(latencies)) - 1] * 1000:.0f} ms")
        for name, count in sorted(Counter(label(s, b) for s, b, _ in results).items()):
            print(f"  {name:<40} {count}")
        print_sell_through(skus, results)

        with connect() as db:
            orders_before = db.execute("SELECT count(*) FROM orders").fetchone()[0]
        answered = [(requests[i], results[i]) for i in range(args.n) if results[i][0] != 0]
        sample = random.Random(args.seed + 1).sample(answered, min(args.replays, len(answered)))
        mismatches = 0
        for (key, body), (status, original, _) in sample:
            replay_status, replay_body, _ = await send(client, key, body)
            if replay_status != status or replay_body != original:
                mismatches += 1
                print(f"  MISMATCH {key}: {status} {original[:80]!r} vs {replay_status} {replay_body[:80]!r}")
        with connect() as db:
            orders_after = db.execute("SELECT count(*) FROM orders").fetchone()[0]

    gave_up = sum(1 for r in results if r[0] == 0)
    print(f"replays: {len(sample)} checked, {mismatches} differ, new orders during replay: {orders_after - orders_before}")
    if gave_up:
        print(f"  {gave_up} checkouts never got a result within {RETRY_FOR_SECONDS}s")
    ok = mismatches == 0 and orders_after == orders_before and gave_up == 0
    print("LOAD PASS" if ok else "LOAD FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--n", type=int, default=5000)
    parser.add_argument("--concurrency", type=int, default=200)
    parser.add_argument("--replays", type=int, default=500)
    parser.add_argument("--hot", action="store_true", help="all traffic on 3 SKUs")
    parser.add_argument("--seed", type=int, default=1)
    sys.exit(asyncio.run(run(parser.parse_args())))
