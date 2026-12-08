"""Wipe the database and seed a reproducible network.

5 warehouses + 200 stores, 50 scarce SKUs with exactly 1,200 online-sellable units in total
(sellable = available - safety_stock), random safety stock, plus the brief's worked example:
W1 (10 km, A+B), S7 (5 km, C, and 3 A with safety 2), W2 (40 km, A+B+C) around the centre,
and the crash matrix's CRASH-SKU (200 units at W1).

Usage: python seed.py --seed 42
"""
import argparse
import random

from common import CENTER_LAT, CENTER_LON, CRASH_NODE, CRASH_SKU, CRASH_UNITS, connect

SCARCE_SKUS = [f"SKU-{i:02d}" for i in range(50)]
SELLABLE_PER_SKU = 24  # 50 x 24 = 1,200


def km_north(km: float) -> float:
    """Latitude offset for a point `km` north of the centre."""
    return km / 111.0


def seed(rng: random.Random) -> None:
    nodes = []
    for i in range(5):
        nodes.append((f"WH-{i}", "WAREHOUSE", CENTER_LAT + rng.uniform(-0.6, 0.6), CENTER_LON + rng.uniform(-0.6, 0.6)))
    for i in range(200):
        nodes.append((f"ST-{i:03d}", "STORE", CENTER_LAT + rng.uniform(-0.3, 0.3), CENTER_LON + rng.uniform(-0.3, 0.3)))
    # The brief's example, due north of the centre at the stated distances.
    nodes += [("W1", "WAREHOUSE", CENTER_LAT + km_north(10), CENTER_LON),
              ("S7", "STORE", CENTER_LAT + km_north(5), CENTER_LON),
              ("W2", "WAREHOUSE", CENTER_LAT + km_north(40), CENTER_LON)]

    stock = {}  # (node, sku) -> (sellable, safety)
    warehouses = [n[0] for n in nodes if n[0].startswith("WH-")]
    stores = [n[0] for n in nodes if n[0].startswith("ST-")]
    for sku in SCARCE_SKUS:
        # Scarce: a few nodes each, warehouses holding bigger chunks.
        holders = rng.sample(warehouses, 2) + rng.sample(stores, rng.randint(6, 10))
        cuts = sorted(rng.sample(range(1, SELLABLE_PER_SKU), len(holders) - 1))
        parts = [b - a for a, b in zip([0] + cuts, cuts + [SELLABLE_PER_SKU])]
        for node, units in zip(holders, parts):
            stock[(node, sku)] = (units, rng.randint(0, 2))
    stock[("W1", "A")] = (10, 0)
    stock[("W1", "B")] = (10, 0)
    stock[("S7", "C")] = (10, 0)
    stock[("S7", "A")] = (1, 2)       # 3 on hand, safety 2
    stock[("W2", "A")] = (10, 0)
    stock[("W2", "B")] = (10, 0)
    stock[("W2", "C")] = (10, 0)
    stock[(CRASH_NODE, CRASH_SKU)] = (CRASH_UNITS, 0)

    with connect() as db:
        db.execute("TRUNCATE nodes, stock, reservations, reservation_lines, orders, order_events, "
                   "shipments, shipment_lines, idempotency_keys CASCADE")
        with db.cursor() as cur:
            cur.executemany("INSERT INTO nodes (id, type, name, lat, lon) VALUES (%s, %s, %s, %s, %s)",
                            [(i, t, i, lat, lon) for i, t, lat, lon in nodes])
            cur.executemany(
                "INSERT INTO stock (node_id, sku, initial, available, reserved, sold, safety_stock) "
                "VALUES (%s, %s, %s, %s, 0, 0, %s)",
                [(node, sku, sellable + safety, sellable + safety, safety)
                 for (node, sku), (sellable, safety) in stock.items()])
        scarce = db.execute("SELECT sum(available - safety_stock) FROM stock WHERE sku LIKE 'SKU-%'").fetchone()[0]
    print(f"seeded {len(nodes)} nodes, {len(stock)} stock rows, {scarce} sellable units across {len(SCARCE_SKUS)} scarce SKUs")
    assert scarce == len(SCARCE_SKUS) * SELLABLE_PER_SKU


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--seed", type=int, default=42)
    seed(random.Random(parser.parse_args().seed))
