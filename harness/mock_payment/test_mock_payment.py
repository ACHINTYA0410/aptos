"""Run: python -m pytest harness/mock_payment"""
import asyncio
import time

import httpx
from fastapi.testclient import TestClient

from app import create_app


def client(tmp_path, seed=1, timeout_seconds=0.2, db_name="charges.db"):
    return TestClient(create_app(str(tmp_path / db_name), seed, timeout_seconds))


def test_same_charge_id_never_takes_money_twice(tmp_path):
    c = client(tmp_path)
    c.post("/admin/mode", json={"always": "CHARGED"})
    first = c.post("/charges", json={"charge_id": "o1", "amount": 100}).json()
    c.post("/admin/mode", json={"always": "DECLINED"})
    second = c.post("/charges", json={"charge_id": "o1", "amount": 100}).json()

    assert first["status"] == second["status"] == "CHARGED"
    assert c.get("/admin/charges/o1/count").json()["count"] == 1


def test_forced_outcome_applies_to_one_charge(tmp_path):
    c = client(tmp_path)
    c.post("/admin/mode", json={"always": "CHARGED"})
    c.post("/admin/force", json={"charge_id": "o2", "outcome": "DECLINED"})

    assert c.post("/charges", json={"charge_id": "o2", "amount": 1}).json()["status"] == "DECLINED"
    assert c.post("/charges", json={"charge_id": "o3", "amount": 1}).json()["status"] == "CHARGED"
    assert c.get("/admin/charges/o2/count").json()["count"] == 0


def test_timeout_is_recorded_before_the_slow_answer(tmp_path):
    c = client(tmp_path, timeout_seconds=0.3)
    c.post("/admin/mode", json={"always": "TIMEOUT"})
    started = time.monotonic()
    reply = c.post("/charges", json={"charge_id": "o4", "amount": 1})

    assert reply.status_code == 504
    assert time.monotonic() - started >= 0.3
    # Charged or not is decided 50/50; either way the query agrees with the money count.
    status = c.get("/charges/o4").json()["status"]
    count = c.get("/admin/charges/o4/count").json()["count"]
    assert (status, count) in {("CHARGED", 1), ("NOT_FOUND", 0)}


def test_random_outcomes_are_reproducible_from_the_seed(tmp_path):
    def outcomes(seed, db):
        c = client(tmp_path, seed=seed, timeout_seconds=0, db_name=db)
        return [c.post("/charges", json={"charge_id": f"x{i}", "amount": 1}).json()["status"] for i in range(200)]

    first, second = outcomes(7, "a.db"), outcomes(7, "b.db")
    assert first == second
    assert {"CHARGED", "DECLINED"} <= set(first)


def test_refund_returns_money_and_blocks_a_late_charge(tmp_path):
    c = client(tmp_path)
    c.post("/admin/mode", json={"always": "CHARGED"})
    c.post("/charges", json={"charge_id": "o5", "amount": 1})

    assert c.post("/refunds", json={"charge_id": "o5"}).json()["status"] == "REFUNDED"
    assert c.get("/charges/o5").json()["status"] == "REFUNDED"
    # Refund of a charge the provider never saw leaves a tombstone: a late charge takes nothing.
    assert c.post("/refunds", json={"charge_id": "o6"}).json()["status"] == "REFUNDED"
    assert c.post("/charges", json={"charge_id": "o6", "amount": 1}).json()["status"] == "REFUNDED"
    assert c.get("/admin/charges/o6/count").json()["count"] == 0


def test_restart_remembers_charges(tmp_path):
    c = client(tmp_path)
    c.post("/admin/mode", json={"always": "CHARGED"})
    c.post("/charges", json={"charge_id": "o7", "amount": 1})

    restarted = client(tmp_path)  # same SQLite file, fresh process state, random mode
    assert restarted.get("/charges/o7").json()["status"] == "CHARGED"
    assert restarted.post("/charges", json={"charge_id": "o7", "amount": 1}).json()["status"] == "CHARGED"
    assert restarted.get("/admin/charges/o7/count").json()["count"] == 1


def test_in_flight_charge_is_not_found_until_it_lands_and_lands_once(tmp_path):
    c = client(tmp_path)
    c.post("/admin/mode", json={"always": "IN_FLIGHT"})
    assert c.post("/charges", json={"charge_id": "o8", "amount": 1}).status_code == 504
    assert c.get("/charges/o8").json()["status"] == "NOT_FOUND"

    # The client re-sends with the same id and that charge goes through first...
    c.post("/admin/mode", json={"always": "CHARGED"})
    assert c.post("/charges", json={"charge_id": "o8", "amount": 1}).json()["status"] == "CHARGED"
    # ...then the original request finally arrives: no second charge.
    assert c.post("/admin/land/o8").json() == {"charge_id": "o8", "status": "CHARGED", "count": 1}


def test_in_flight_charge_landing_after_a_refund_takes_no_money(tmp_path):
    c = client(tmp_path)
    c.post("/admin/mode", json={"always": "IN_FLIGHT"})
    c.post("/charges", json={"charge_id": "o9", "amount": 1})

    assert c.post("/refunds", json={"charge_id": "o9"}).json()["status"] == "REFUNDED"
    assert c.post("/admin/land/o9").json() == {"charge_id": "o9", "status": "REFUNDED", "count": 0}


def test_fifty_concurrent_charges_with_one_id_take_money_once(tmp_path):
    app = create_app(str(tmp_path / "charges.db"), 1, 0.2)

    async def race():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://mock") as c:
            await c.post("/admin/mode", json={"always": "CHARGED"})
            replies = await asyncio.gather(*(c.post("/charges", json={"charge_id": "same", "amount": 1})
                                             for _ in range(50)))
            return [r.json()["status"] for r in replies], (await c.get("/admin/charges/same/count")).json()["count"]

    statuses, count = asyncio.run(race())
    assert statuses == ["CHARGED"] * 50
    assert count == 1


def test_concurrent_refunds_and_a_late_landing_never_take_money(tmp_path):
    app = create_app(str(tmp_path / "charges.db"), 1, 0.2)

    async def race():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://mock") as c:
            await c.post("/refunds", json={"charge_id": "r1"})  # tombstone first
            await asyncio.gather(*(c.post("/refunds", json={"charge_id": "r1"}) for _ in range(25)),
                                 *(c.post("/admin/land/r1") for _ in range(25)))
            return (await c.get("/admin/charges/r1/count")).json()

    assert asyncio.run(race()) == {"charge_id": "r1", "count": 0, "status": "REFUNDED"}
