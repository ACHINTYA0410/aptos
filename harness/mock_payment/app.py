"""Mock payment provider.

Charges are idempotent by charge_id: the first request for an id decides the outcome and
records it; every later request for that id returns the recorded outcome and never takes
money again. Outcomes for new ids: 80% CHARGED, 15% DECLINED, 5% TIMEOUT. A TIMEOUT is
recorded as charged or not (50/50) *before* the slow answer, exactly like a real provider
that took the money but whose reply got lost.

IN_FLIGHT (tests only, via /admin/mode or /admin/force) is a charge that has not reached the
provider yet: nothing is recorded, the client gets the slow 504, and queries say NOT_FOUND.
POST /admin/land/{charge_id} makes it arrive later, under the same rules as any charge: an
id that is already charged, declined or refunded (tombstone) takes no money.

Concurrency: "look up, decide, record" for a charge contains no await, so on the single
event-loop thread it runs to completion before any other request starts it: per charge_id it
is atomic without a lock. Each SQLite call takes microseconds because the database runs in
WAL mode with synchronous=NORMAL: a commit appends to the WAL without a disk sync. (The first
version synced every INSERT on the event-loop thread, so bursts of charges queued behind disk
syncs and our 2 s client timeout turned them into PAYMENT_UNKNOWN: 6.6-19.6% of paid
checkouts instead of the designed 5%. With this version a 5,000-checkout load gives 5.6%.
A connection per request on worker threads was tried and rejected: SQLite allows one writer,
so the threads mostly sleep in its busy handler.) One process on purpose: /admin/mode,
/admin/force and the seeded RNG live in memory, and several worker processes would each have
their own copy.

Charges live in SQLite (on a Docker volume), so a restart never forgets one; forgetting a
charge would let a retry take money twice. WAL with synchronous=NORMAL keeps every commit
across a process crash or container restart (only an OS crash could lose the last commits).

Env: MOCK_DB (SQLite path), MOCK_SEED (RNG seed), MOCK_TIMEOUT_SECONDS (default 10).
"""
import asyncio
import os
import random
import sqlite3
from typing import Literal, Optional

from fastapi import FastAPI
from fastapi.responses import JSONResponse
from pydantic import BaseModel

Outcome = Literal["CHARGED", "DECLINED", "TIMEOUT", "IN_FLIGHT"]


class ChargeRequest(BaseModel):
    charge_id: str
    amount: int


class RefundRequest(BaseModel):
    charge_id: str


class ForceRequest(BaseModel):
    charge_id: str
    outcome: Outcome


class ModeRequest(BaseModel):
    always: Optional[Outcome] = None


def create_app(db_path: str, seed: int, timeout_seconds: float) -> FastAPI:
    app = FastAPI()
    db = sqlite3.connect(db_path, check_same_thread=False, isolation_level=None)
    db.execute("PRAGMA journal_mode=WAL")
    db.execute("PRAGMA synchronous=NORMAL")
    db.execute("""
            CREATE TABLE IF NOT EXISTS charges (
                charge_id     TEXT PRIMARY KEY,
                amount        INTEGER NOT NULL,
                status        TEXT NOT NULL,      -- CHARGED | DECLINED | REFUNDED
                times_charged INTEGER NOT NULL    -- money actually taken (must never exceed 1)
            )""")
    rng = random.Random(seed)
    forced: dict[str, str] = {}
    mode: dict[str, Optional[str]] = {"always": None}

    # Called only from the event-loop thread. Never put an await between row() and record()
    # for the same id: that is what keeps a charge_id from being decided twice.
    def row(charge_id: str):
        return db.execute("SELECT status, times_charged FROM charges WHERE charge_id = ?", (charge_id,)).fetchone()

    def record(charge_id: str, amount: int, status: str, times_charged: int) -> None:
        db.execute("INSERT INTO charges (charge_id, amount, status, times_charged) VALUES (?, ?, ?, ?)",
                   (charge_id, amount, status, times_charged))

    def decide(charge_id: str) -> str:
        if charge_id in forced:
            return forced.pop(charge_id)
        if mode["always"]:
            return mode["always"]
        r = rng.random()
        return "CHARGED" if r < 0.80 else "DECLINED" if r < 0.95 else "TIMEOUT"

    @app.get("/health")
    async def health():
        return {"status": "UP"}

    @app.post("/charges")
    async def charge(req: ChargeRequest):
        existing = row(req.charge_id)
        if existing:
            return {"charge_id": req.charge_id, "status": existing[0]}
        outcome = decide(req.charge_id)
        if outcome == "CHARGED":
            record(req.charge_id, req.amount, "CHARGED", 1)
        elif outcome == "DECLINED":
            record(req.charge_id, req.amount, "DECLINED", 0)
        elif outcome == "TIMEOUT":
            took_money = rng.random() < 0.5
            if took_money:
                record(req.charge_id, req.amount, "CHARGED", 1)
            # Not taking money records nothing: a later retry is a fresh attempt.
        # IN_FLIGHT records nothing either; /admin/land/{id} delivers it later.
        if outcome not in ("TIMEOUT", "IN_FLIGHT"):
            return {"charge_id": req.charge_id, "status": outcome}
        await asyncio.sleep(timeout_seconds)
        return JSONResponse(status_code=504, content={"charge_id": req.charge_id, "status": "TIMEOUT"})

    @app.get("/charges/{charge_id}")
    async def query(charge_id: str):
        existing = row(charge_id)
        return {"charge_id": charge_id, "status": existing[0] if existing else "NOT_FOUND"}

    @app.post("/refunds")
    async def refund(req: RefundRequest):
        existing = row(req.charge_id)
        if existing is None:
            # Tombstone: a charge that arrives after its refund must not take money.
            record(req.charge_id, 0, "REFUNDED", 0)
        elif existing[0] == "CHARGED":
            db.execute("UPDATE charges SET status = 'REFUNDED' WHERE charge_id = ?", (req.charge_id,))
        return {"charge_id": req.charge_id, "status": row(req.charge_id)[0]}

    @app.post("/admin/land/{charge_id}")
    async def land(charge_id: str, amount: int = 1):
        """An in-flight charge reaches the provider now. Never takes money for a known id."""
        if row(charge_id) is None:
            record(charge_id, amount, "CHARGED", 1)
        status, times_charged = row(charge_id)
        return {"charge_id": charge_id, "status": status, "count": times_charged}

    @app.post("/admin/force")
    async def force(req: ForceRequest):
        forced[req.charge_id] = req.outcome
        return {"charge_id": req.charge_id, "outcome": req.outcome}

    @app.post("/admin/mode")
    async def set_mode(req: ModeRequest):
        mode["always"] = req.always
        return {"always": req.always}

    @app.get("/admin/charges/{charge_id}/count")
    async def count(charge_id: str):
        existing = row(charge_id)
        return {"charge_id": charge_id, "count": existing[1] if existing else 0,
                "status": existing[0] if existing else "NOT_FOUND"}

    @app.get("/admin/charges")
    async def all_charges():
        rows = db.execute("SELECT charge_id, status, times_charged FROM charges").fetchall()
        return [{"charge_id": r[0], "status": r[1], "count": r[2]} for r in rows]

    return app


def from_env() -> FastAPI:
    """Entry point for `uvicorn --factory app:from_env`."""
    return create_app(
        db_path=os.environ.get("MOCK_DB", "charges.db"),
        seed=int(os.environ.get("MOCK_SEED", "42")),
        timeout_seconds=float(os.environ.get("MOCK_TIMEOUT_SECONDS", "10")),
    )
