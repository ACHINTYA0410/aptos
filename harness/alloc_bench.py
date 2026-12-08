"""Allocation benchmark: our optimizer vs the greedy baseline, on two order sets.

1. Adversarial (built to tempt greedy): every line has a cheap nearby node that stocks only
   that line's SKU, while one or two farther nodes could ship the whole order (sometimes they
   are short, so consolidation isn't always possible), plus random noise nodes.
2. Neutral: random 2-4 line orders over the 50 scarce SKUs of the seeded network (seed.py),
   each node offering its seeded sellable stock (initial - safety_stock), customers anywhere in
   the network's box. Not tuned: it shows what the optimizer buys on ordinary orders.

Both allocators run inside the app via POST /admin/allocation/compare. "Bound hit" counts
orders where more than 30 nodes held one of the order's SKUs (the search saw only the 30 most
useful), the time budget ran out, or the optimizer fell back to greedy.

Usage: python alloc_bench.py [--orders 500] [--seed 7]   (needs a seeded database)
Exit 1 if ours ever uses more shipments than greedy.
"""
import argparse
import math
import random
import statistics
import sys

import httpx

from common import API_URL, CENTER_LAT, CENTER_LON, connect

SKUS = [f"P{i}" for i in range(12)]
MAX_CANDIDATES = 30  # OptimalAllocator.MAX_CANDIDATES
BOUND_MARKERS = ("fallback to greedy", "greedy beat the bounded search", "ms budget")


def adversarial_order(rng: random.Random) -> dict:
    lines = [{"sku": sku, "qty": rng.randint(1, 3)} for sku in rng.sample(SKUS, rng.randint(2, 4))]
    candidates = []
    for i, line in enumerate(lines):  # near "splitters", one SKU each
        candidates.append({"nodeId": f"NEAR-{i}", "distanceKm": rng.uniform(1, 10),
                           "available": {line["sku"]: line["qty"] + rng.randint(0, 2)}})
    for i in range(rng.randint(1, 2)):  # far "consolidators", sometimes one unit short
        short = rng.random() < 0.3
        candidates.append({"nodeId": f"FAR-{i}", "distanceKm": rng.uniform(15, 60),
                           "available": {l["sku"]: l["qty"] - (1 if short and j == 0 else 0)
                                         for j, l in enumerate(lines)}})
    for i in range(rng.randint(5, 20)):  # noise
        candidates.append({"nodeId": f"N-{i:02d}", "distanceKm": rng.uniform(1, 80),
                           "available": {sku: rng.randint(1, 3) for sku in rng.sample(SKUS, rng.randint(1, 4))}})
    return {"lines": lines, "candidates": candidates}


def km(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """Haversine distance, the same formula as the app's Geo.distanceKm."""
    p1, p2 = math.radians(lat1), math.radians(lat2)
    a = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(math.radians(lon2 - lon1) / 2) ** 2
    return 2 * 6371.0 * math.asin(math.sqrt(a))


def neutral_orders(rng: random.Random, count: int) -> list[dict]:
    with connect() as db:
        nodes = {n: (lat, lon) for n, lat, lon in db.execute("SELECT id, lat, lon FROM nodes")}
        stock = db.execute("""SELECT node_id, sku, initial - safety_stock FROM stock
                              WHERE sku LIKE 'SKU-%' AND initial > safety_stock""").fetchall()
    if not stock:
        sys.exit("alloc_bench: no seeded stock; run seed.py first")
    by_node: dict[str, dict[str, int]] = {}
    for node, sku, sellable in stock:
        by_node.setdefault(node, {})[sku] = sellable
    skus = sorted({sku for _, sku, _ in stock})
    orders = []
    for _ in range(count):
        lines = [{"sku": sku, "qty": rng.randint(1, 2)} for sku in rng.sample(skus, rng.randint(2, 4))]
        lat, lon = CENTER_LAT + rng.uniform(-0.3, 0.3), CENTER_LON + rng.uniform(-0.3, 0.3)
        wanted = {l["sku"] for l in lines}
        candidates = [{"nodeId": node, "distanceKm": km(lat, lon, *nodes[node]),
                       "available": {s: q for s, q in held.items() if s in wanted}}
                      for node, held in by_node.items() if wanted & held.keys()]
        orders.append({"lines": lines, "candidates": candidates})
    return orders


def run_set(client: httpx.Client, name: str, orders: list[dict]) -> int:
    ours, greedy, micros, worse, bound = [], [], [], 0, 0
    for order in orders:
        reply = client.post("/admin/allocation/compare", json=order).json()
        if "shipments" not in reply["optimal"]:
            continue  # shortage: neither allocator can serve it
        ours.append(reply["optimal"])
        greedy.append(reply["greedy"])
        micros.append(reply["planningMicros"])
        worse += len(reply["optimal"]["shipments"]) > len(reply["greedy"]["shipments"])
        bound += (len(order["candidates"]) > MAX_CANDIDATES
                  or any(m in reply["optimal"]["explanation"] for m in BOUND_MARKERS))
    micros.sort()
    print(f"{name}: {len(ours)} plannable orders")
    print(f"  {'':<8}{'split-shipment rate':>22}{'avg shipments':>16}{'avg distance km':>18}")
    for label, plans in (("greedy", greedy), ("ours", ours)):
        split = sum(1 for p in plans if len(p["shipments"]) > 1) / len(plans)
        shipments = statistics.mean(len(p["shipments"]) for p in plans)
        distance = statistics.mean(p["totalDistanceKm"] for p in plans)
        print(f"  {label:<8}{split:>21.1%}{shipments:>16.2f}{distance:>18.1f}")
    print(f"  planning time (ours): p50 {micros[len(micros) // 2] / 1000:.2f} ms, "
          f"p99 {micros[int(0.99 * len(micros)) - 1] / 1000:.2f} ms")
    print(f"  bound hit (>{MAX_CANDIDATES} candidate nodes, budget, or greedy fallback): {bound} of {len(ours)}")
    print(f"  orders where ours used MORE shipments than greedy: {worse}")
    return worse


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--orders", type=int, default=500)
    parser.add_argument("--seed", type=int, default=7)
    args = parser.parse_args()
    rng = random.Random(args.seed)
    adversarial = [adversarial_order(rng) for _ in range(args.orders)]
    neutral = neutral_orders(random.Random(args.seed + 1), args.orders)
    with httpx.Client(base_url=API_URL, timeout=30) as client:
        worse = run_set(client, f"adversarial set (seed {args.seed}, built to tempt greedy)", adversarial)
        print()
        worse += run_set(client, f"neutral set (seed {args.seed + 1}, random orders on the seeded network)", neutral)
    return 1 if worse else 0


if __name__ == "__main__":
    sys.exit(main())
