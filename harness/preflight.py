"""Fail fast if the harness is not talking to the system under test.

Checks that PG_DSN reaches OUR Postgres (version 16 with the stock table), that the mock
provider answers, and that nginx reaches both replicas. Without this, a local Postgres on the
same port makes every later step fail with a confusing error, or worse, check the wrong data.
"""
import sys

import httpx
import psycopg

from common import API_URL, PAYMENT_URL, PG_DSN


def fail(message: str) -> None:
    print(f"PREFLIGHT FAIL: {message}")
    sys.exit(1)


def main() -> None:
    try:
        with psycopg.connect(PG_DSN, autocommit=True, connect_timeout=5) as conn:
            version = conn.execute("SHOW server_version_num").fetchone()[0]
            has_stock = conn.execute("SELECT to_regclass('public.stock') IS NOT NULL").fetchone()[0]
    except psycopg.OperationalError as e:
        fail(f"cannot connect to {PG_DSN} ({str(e).strip()}). Is another Postgres using that port?")
    if not version.startswith("16"):
        fail(f"{PG_DSN} is Postgres {version}, not the compose Postgres 16. Another server owns the port.")
    if not has_stock:
        fail(f"{PG_DSN} has no stock table: not the application's database (migrations not run?)")
    print(f"postgres  OK  {PG_DSN} (server_version_num {version})")

    try:
        httpx.get(f"{PAYMENT_URL}/health", timeout=5).raise_for_status()
    except httpx.HTTPError as e:
        fail(f"mock payment at {PAYMENT_URL} not answering: {e}")
    print(f"payment   OK  {PAYMENT_URL}")

    replicas = set()
    for _ in range(6):
        try:
            replicas.add(httpx.get(f"{API_URL}/health", timeout=5).json()["replica"])
        except (httpx.HTTPError, ValueError, KeyError) as e:
            fail(f"{API_URL}/health not answering: {e}")
    if len(replicas) < 2:
        fail(f"nginx at {API_URL} reached only {sorted(replicas)}; expected two replicas")
    print(f"replicas  OK  {sorted(replicas)} via {API_URL}")


if __name__ == "__main__":
    main()
