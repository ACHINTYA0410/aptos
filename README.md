# Aptos P1: omnichannel inventory reservation and allocation

Repository: https://github.com/ACHINTYA0410/aptos

Holds cart stock for 5 minutes, checks out through a crash-safe saga (confirm hold → charge →
allocate → confirm), and allocates for fewest shipments, then shortest distance. Two replicas
sit behind nginx, and either can be killed with `kill -9` at any point.

**Start here:** [docs/design.pdf](docs/design.pdf) (3 pages; source [docs/design.md](docs/design.md)), then
[docs/decisions-notes.md](docs/decisions-notes.md). Test names, benchmark tables and drill details:
[docs/design-appendix.md](docs/design-appendix.md).

## At a glance
Measured in Docker on two replicas (details in [Latest results](#latest-results)):
- **Zero oversell:** 5,000 concurrent checkouts compete for 1,200 units; exactly 1,200 are sold,
  none twice, and none are left unsold. Postgres CHECK constraints
  enforce the invariant too, so a bug in either replica fails the write instead of overselling.
- **Crash-safe checkout:** app1 is halted at each of 11 saga steps (with every charge succeeding,
  then with every charge declined). app2 finishes every order exactly once: charged once or not
  at all, and stock exact.
- **Replica loss:** `kill -9` of app1, of app2, and of both at once under load. Every request
  gets an answer, reserved stock is back to 0 six minutes after the kill, and every invariant
  check passes.
- **Idempotency:** 500 replays per run are byte-identical and create no orders, including
  replays that land on the other replica.
- **Allocation:** split shipments fall from greedy's 100% to 18.4% on a greedy-tempting set,
  and from 99.6% to 75.2% on random orders; p99 planning time is 3.25 ms or less. The optimizer
  matches a brute-force search on 2,000 random cases.
- **Not done:** hot-SKU batching (Level 3). This machine couldn't measure a gain, so I didn't
  build it; see [Known limits](#known-limits).

Design choices worth a look:
- A payment provider's `NOT_FOUND` is not treated as "not charged": the charge may still be in
  flight, so it is re-sent with the same id, which the provider dedupes.
- A stored idempotent response can never be overwritten; a database trigger enforces it.
- A test showed that a fixed 3 retries gave false "out of stock" answers under contention (95-97
  of 100 buyers served). The retry bound now comes from the stock snapshot, and all 100 are served.

## Prerequisites
- Docker with Compose v2 (runs everything, including the Testcontainers tests)
- To build and test on the host: JDK 21 and Maven 3.9+
- To run the harness: Python 3.11, then `pip install -r harness/requirements.txt`
- On Windows, run the `.sh` scripts from Git Bash (not WSL)

Ports on the host: nginx 8080, mock payment 8000, Postgres **15432** (not 5432, so a locally
installed Postgres can't capture the harness's connections; `harness/preflight.py` checks this).

## Run
```bash
docker compose up --build -d     # postgres, mock-payment, app1, app2, nginx on :8080
python harness/seed.py --seed 42 # reproducible network and stock
```

## Tests
```bash
cd app && mvn -q test            # Testcontainers starts Postgres 16 and the mock provider
```
Without Docker, point the tests at a running Postgres and mock provider instead:
`TEST_DB_URL=jdbc:postgresql://localhost:5433/inventory TEST_PAYMENT_URL=http://127.0.0.1:8001 mvn -q test`.
Mock provider unit tests: `cd harness/mock_payment && python -m pytest`.

## Harness
Everything, in order, with a PASS/FAIL summary:
```bash
bash harness/run_all.sh   # compose up → preflight → seed → load → invariants → crash matrix → chaos → alloc bench
```
Each script on its own (run from `harness/`):

| Script | What it does |
|---|---|
| `preflight.py` | Stops the run unless the harness reaches the compose Postgres 16 (with our schema), the mock provider, and both replicas through nginx |
| `seed.py --seed N` | Wipes the database, then seeds 5 warehouses, 200 stores and 50 scarce SKUs (exactly 1,200 sellable units), the brief's W1/S7/W2 example, and CRASH-SKU (200 units at W1) for the crash matrix |
| `load.py [--n 5000] [--hot]` | Concurrent inline checkouts through nginx; prints per-SKU sell-through; then replays 500 keys and checks they are byte-identical and create no new orders |
| `check_invariants.py [--payments] [--expect-no-reserved] [--expect-final]` | Prints a PASS/FAIL table straight from Postgres (and the mock provider) |
| `watch.py` | Prints stock totals, orders by state and violations once a second |
| `crash_matrix.sh` | Halts app1 (`Runtime.halt`, like `kill -9`) at every saga step, with payments always CHARGED and then always DECLINED; app2 must finish each order exactly once |
| `chaos.sh` | `docker kill -s KILL` of one replica mid-load (`TARGET=app2 bash chaos.sh` for app2; default app1), waits until 6 minutes after the kill, then asserts reserved = 0 and all invariants hold |
| `kill_both.sh` | `docker kill -s KILL` of app1 AND app2 mid-load, starts both 10 s later, waits until 6 minutes after the kill, then asserts every order is final, reserved = 0 and all invariants hold (not part of `run_all.sh`) |
| `alloc_bench.py` | Greedy vs ours on an adversarial set (built to tempt greedy) and a neutral set (random orders on the seeded network) |

## kill -9 demo
```bash
python harness/watch.py                                   # terminal 1: violations must stay 0
CRASH_AT=AFTER_PAYMENT_PENDING docker compose up -d --no-deps --force-recreate app1
curl -s -XPOST localhost:8080/checkout -H 'Idempotency-Key: demo-1' -H 'Content-Type: application/json' \
  -d '{"customer":{"lat":12.97,"lon":77.59},"lines":[{"sku":"A","qty":1}]}'   # repeat until app1 dies (502)
# ~30 s later app2's recovery worker finishes the order; the same call now returns the stored result:
curl -s -XPOST localhost:8080/checkout -H 'Idempotency-Key: demo-1' -H 'Content-Type: application/json' \
  -d '{"customer":{"lat":12.97,"lon":77.59},"lines":[{"sku":"A","qty":1}]}'
docker compose up -d --no-deps --force-recreate app1      # back to normal (CRASH_AT unset)
bash harness/crash_matrix.sh                              # every crash point, both payment outcomes
bash harness/chaos.sh                                     # real docker kill -s KILL under load
TARGET=app2 bash harness/chaos.sh                         # same, killing app2
bash harness/kill_both.sh                                 # both replicas killed mid-load, then started
```
Crash points: `AFTER_ORDER_CREATED`, `AFTER_CHARGE_CALL`, and `AFTER_<state>` for any saga state
(`AFTER_RESERVATION_CONFIRMED`, `AFTER_PAYMENT_PENDING`, `AFTER_PAID`, `AFTER_ALLOCATED`,
`AFTER_PAYMENT_DECLINED`, ...).

## API
Every POST except `/admin/allocation/compare` needs an `Idempotency-Key` header.
```bash
# Hold stock for 5 minutes
curl -s -XPOST localhost:8080/reservations -H 'Idempotency-Key: r-1' -H 'Content-Type: application/json' \
  -d '{"customer":{"lat":12.97,"lon":77.59},"lines":[{"sku":"A","qty":1},{"sku":"B","qty":1}]}'
# -> 201 {"reservationId":..,"status":"HELD","expiresAt":..,"lines":[{"nodeId":..,"sku":..,"qty":..}]} | 409 OUT_OF_STOCK

# Check out a hold
curl -s -XPOST localhost:8080/checkout -H 'Idempotency-Key: c-1' -H 'Content-Type: application/json' \
  -d '{"reservationId":"<id from above>"}'
# -> 201 CONFIRMED + shipments | 402 PAYMENT_DECLINED | 202 PAYMENT_UNKNOWN + orderId
#    | 409 RESERVATION_EXPIRED / RESERVATION_ALREADY_CHECKED_OUT / CHECKOUT_FAILED | 404 RESERVATION_NOT_FOUND

# Reserve and check out in one call
curl -s -XPOST localhost:8080/checkout -H 'Idempotency-Key: c-2' -H 'Content-Type: application/json' \
  -d '{"customer":{"lat":12.97,"lon":77.59},"lines":[{"sku":"C","qty":1}]}'

curl -s localhost:8080/orders/<orderId>              # state + full event history
curl -s localhost:8080/orders/<orderId>/allocation   # why these nodes, and the runner-up
curl -s localhost:8080/health                        # {"status":"UP","replica":"app1"}
curl -s localhost:8080/admin/stock                   # every stock row
curl -s -XPOST localhost:8080/admin/allocation/compare -H 'Content-Type: application/json' \
  -d '{"lines":[{"sku":"A","qty":1}],"candidates":[{"nodeId":"W1","distanceKm":10,"available":{"A":1}}]}'
```
Errors common to every write endpoint: `400 IDEMPOTENCY_KEY_REQUIRED`, `400 INVALID_REQUEST`,
`422 IDEMPOTENCY_KEY_REUSED`, and `409 REQUEST_IN_PROGRESS` with `Retry-After`. That last one
is not stored, so retry with the same key.

## Brief coverage
| Item | Status | Evidence |
|---|---|---|
| **L1** Reserve with 5-minute expiry; zero oversell on two replicas | Done | `ReservationTest` (`holdTakesStockAndExpiryReturnsIt`, `lastUnitRaceHasExactlyOneWinner`, `aHundredUnitsOnFiveNodesGoToExactlyAHundredBuyers`); `CheckoutTest.lastUnitRaceAcrossTwoAppInstances`; DB CHECK constraints; load: 1,200 of 1,200 units sold, all invariants PASS |
| **L1** Checkout saga with undo on decline | Done | `CheckoutTest.declineReturnsStockToItsExactPriorLevel`; crash matrix, payments declined: stock unchanged, hold RELEASED, 0 charged |
| **L1** Idempotency keys on every write | Done | `IdempotencyTest` (7 tests); every load run: 500 replays, 0 differ, 0 new orders |
| **L2** Payment "unknown" handling | Done | `timeoutReturns202AndRecoveryFinishesTheOrder`, `notFoundIsNotNotChargedAndALateOriginalChargeTakesNoSecondPayment`, `unresolvedPaymentPastDeadlineIsRefundedAndReleased`; load: 5.3% unknown, all resolved |
| **L2** Allocation strictly beats greedy on the split-shipment set | Done | `alloc_bench.py`: split rate 18.4% vs greedy 100% (adversarial), 75.2% vs 99.6% (neutral); 0 orders with more shipments than greedy |
| **L2** Recovers after kill -9 with no leaked reservations | Done | Crash matrix 11/11 points; `chaos.sh` (app1 and app2) and `kill_both.sh`: reserved = 0 six minutes after the kill |
| **L3** Hot-SKU handling with measured gain | **Not done** | Not built: this machine caps even `GET /health` at ~35 req/s with 200 clients, so no gain could be measured, and I did not want to claim an unmeasured one |
| **L3** Allocation explanation API | Done | `GET /orders/{id}/allocation`, `POST /admin/allocation/compare`; `briefExampleShipsOnceFromTheFartherWarehouse`, `allocationCompareRunsBothAllocatorsOnTheBriefExample` |
| **DoD** 5,000 concurrent checkouts, 50 SKUs, 1,200 units; invariant holds | Done | `run_all.sh` load: 5,000 answered, 1,200 of 1,200 sold, 10/10 invariant checks PASS |
| **DoD** 500 replays identical | Done | 500 checked, 0 differ, 0 new orders |
| **DoD** Kill a replica: reserved = 0 after 6 minutes | Done | `chaos.sh`: "PASS reserved stock is 0" (app1 in `run_all.sh`; app2 run separately) |
| **DoD** Split-shipment rate at or below greedy | Done | See L2 allocation row |
| **DoD** Level 3 | Partly | Explanation API done; hot-SKU handling not done |

## Latest results
Machine: Windows 11 Home, AMD Ryzen 5 7530U, 15.4 GB RAM; Docker Desktop 4.102 (engine
29.10.1) on WSL2, VM with 12 CPUs and 7.4 GiB. **Absolute throughput is machine-bound:** on
this machine even `GET /health` through nginx tops out at ~35 req/s with 200 concurrent
clients (~68 req/s with 10), so the checkouts/s below say nothing about the application.

Tests: `mvn -q test` with Testcontainers: 61 tests, 0 failures (SchemaConstraints 10,
AllocatorProperties 1 = 2,000 random cases vs brute force, OptimalAllocator 9, Checkout 21,
Idempotency 7, Reservation 13). Mock provider: 10 pytest tests pass.

Exact counts vary from run to run (payment outcomes and timing are random). The PASS/FAIL
checks, the 1,200 of 1,200 units sold and the 0 replay mismatches must not.

### run_all.sh
All 10 steps PASS, exit 0. The numbers below are from a run from a fresh unzip on 8 Dec at
~19:31. The final submission zip was then run twice more (~20:22 and ~20:46), and all 10
steps passed both times:
```
=== SUMMARY ===
PASS  compose up
PASS  preflight
PASS  seed
PASS  load (5000 checkouts)
PASS  invariants after load
PASS  seed (fresh stock)
PASS  crash matrix
PASS  seed (fresh stock)
PASS  chaos (kill -9 app1)
PASS  allocation benchmark
```
| | load | chaos (app1 `docker kill -s KILL` mid-load) |
|---|---|---|
| 201 CONFIRMED | 432 | 421 |
| 202 PAYMENT_UNKNOWN (later resolved by recovery) | 29 | 37 |
| 402 PAYMENT_DECLINED | 83 | 72 |
| 409 OUT_OF_STOCK | 4,456 | 4,470 |
| Sellable units sold / left / reserved | 1,200 / 0 / 0 | 1,200 / 0 / 0 |
| Replays: checked / differ / new orders | 500 / 0 / 0 | 500 / 0 / 0 |
| Invariant checks | 10/10 PASS | 11/11 PASS, including reserved = 0 six minutes after the kill |
| Throughput (machine-bound, see above) | 36/s, p50 3.9 s | 36/s, p50 3.8 s |

### Crash matrix (app1 halted at each step; app2 recovers)
```
mode      crash point                  status  order state       charged  reservation  avail  resvd  sold  replay     ok
CHARGED   AFTER_ORDER_CREATED          201     CONFIRMED         1x       CONSUMED     199    0      1     identical  OK
CHARGED   AFTER_RESERVATION_CONFIRMED  201     CONFIRMED         1x       CONSUMED     198    0      2     identical  OK
CHARGED   AFTER_PAYMENT_PENDING        201     CONFIRMED         1x       CONSUMED     197    0      3     identical  OK
CHARGED   AFTER_CHARGE_CALL            201     CONFIRMED         1x       CONSUMED     196    0      4     identical  OK
CHARGED   AFTER_PAID                   201     CONFIRMED         1x       CONSUMED     195    0      5     identical  OK
CHARGED   AFTER_ALLOCATED              201     CONFIRMED         1x       CONSUMED     194    0      6     identical  OK
DECLINED  AFTER_ORDER_CREATED          402     PAYMENT_DECLINED  0x       RELEASED     194    0      6     identical  OK
DECLINED  AFTER_RESERVATION_CONFIRMED  402     PAYMENT_DECLINED  0x       RELEASED     194    0      6     identical  OK
DECLINED  AFTER_PAYMENT_PENDING        402     PAYMENT_DECLINED  0x       RELEASED     194    0      6     identical  OK
DECLINED  AFTER_CHARGE_CALL            402     PAYMENT_DECLINED  0x       RELEASED     194    0      6     identical  OK
DECLINED  AFTER_PAYMENT_DECLINED       402     PAYMENT_DECLINED  0x       RELEASED     194    0      6     identical  OK
```
avail/resvd/sold are CRASH-SKU at W1 after each point. A declined checkout leaves stock exactly
where it was, even when the replica dies mid-saga.

### Allocation (`alloc_bench.py`, 500 orders per set)
| Set | Allocator | Split-shipment rate | Avg shipments | Avg distance km |
|---|---|---|---|---|
| Adversarial (built to tempt greedy) | greedy | 100.0% | 3.09 | 15.9 |
| | ours | **18.4%** | **1.18** | 33.3 |
| Neutral (random orders, network from `seed.py --seed 44`) | greedy | 99.6% | 3.38 | 46.9 |
| | ours | **75.2%** | **1.86** | 56.8 |

Planning time (ours): adversarial p50 0.62 ms / p99 3.25 ms; neutral p50 0.64 ms / p99 3.07 ms.
Bound hit: adversarial 0 of 500; neutral 149 of 500 (more than 30 nodes held one of the order's
SKUs, so the search saw the 30 most useful). Ours never used more shipments than greedy. Fewer
shipments cost distance: consolidating pulls in farther nodes, which is the brief's priority
order (shipments first, then distance).

### Payment "unknown" and the mock's capacity
Designed: 5% of charges time out with an unknown result. Measured share of paid checkouts that
answered `202 PAYMENT_UNKNOWN` in a normal 5,000-checkout load: **5.3%** (29 of 544) in that
run. Before the mock was fixed it was 6.6-19.6%: the mock synced SQLite to disk on every charge on its
event-loop thread, so bursts queued and our 2 s client timeout fired. Every unknown was
resolved by recovery (no order left PAYMENT_UNKNOWN, reserved back to 0).

### Sell-through (`load.py`, normal run)
All 1,200 sellable units sold, 0 left, 0 reserved; 2.61 units per confirmed order; 0 SKUs that
answered 409 while units were left. The ~4,450 `409 OUT_OF_STOCK` are real: 5,000 carts ask
for roughly 12,000 units. A 200/100-buyer test on 5 nodes found that the old fixed 3 re-plan
attempts gave false 409s under contention (95-97 of 100 buyers served); re-planning is now
bounded by the units in the first snapshot + 3 and serves all 100.

### Replica kill drills (not part of `run_all.sh`; run separately on a fresh seed)
| | `TARGET=app2 bash chaos.sh` | `bash kill_both.sh` (both killed, started 14 s later) |
|---|---|---|
| Checkouts answered | 5,000 of 5,000 | 5,000 of 5,000 |
| 201 / 202 / 402 / 409 | 433 / 28 / 83 / 4,456 | 435 / 27 / 73 / 4,465 |
| Sellable units sold / left / reserved | 1,200 / 0 / 0 | 1,200 / 0 / 0 |
| Replays: checked / differ / new orders | 500 / 0 / 0 | 500 / 0 / 0 |
| Every order final 6 minutes after the kill | not checked | PASS |
| Reserved = 0 six minutes after the kill | PASS | PASS |
| Invariant checks | 11/11 PASS | 12/12 PASS |

While both replicas are down nginx answers 502 and `load.py` retries with the same key; after
the restart the recovery workers finish the orphaned orders. A Postgres restart and a 30 s
payment outage mid-load were each run once by hand (reserved back to 0 about 40 s and 70 s
later, invariants held) and are not scripted.

### Hot-SKU handling (Level 3): measured "not built"
Not built. Every throughput number on this machine is capped by the client/network path (see
the `/health` ceiling above), so a batching gain could not be measured, and the brief asks for
a measured gain. Row-lock waits on hot rows were not sampled under `load.py --hot`.

## Known limits
- **Unknown payments can hold stock past 6 minutes.** While a payment is unknown its stock
  stays held, and it is released only once a refund is confirmed. If the provider is still down
  at the 4-minute deadline, reserved stock can stay above 0 beyond the 6-minute mark.
- **Nodes are chosen once, at reservation time.** Checkout sells exactly the held units and does
  not re-optimise.
- **The allocation search sees at most 30 candidate nodes** (and 50 ms); past that it keeps the
  best plan found or greedy's, and the explanation says so. It is never worse than greedy.
- **Pricing is flat:** 10.00 per unit.
- **Requests are hashed as raw bytes.** The same JSON with different whitespace under the same
  key returns 422.
- **Idempotency keys are never deleted.** There is no TTL cleanup.
- **Admin endpoints have no authentication.**
- **A refund that arrives before a late charge relies on the provider** refusing a charge id that
  was already refunded. The mock does this with a tombstone record; a real provider must too.
- **The mock provider is one process** (its test controls and seeded RNG live in memory).
- **Hot-SKU batching is not built** (see above).

## With another week
- Measure `load.py --hot` on a Linux host with pg_stat_activity sampling; build per-SKU batching
  only if row-lock waits dominate.
- Script the Postgres restart and payment outage drills (so far run once by hand).
- TTL cleanup job for idempotency keys and old events.
- Re-optimise allocation at checkout, keeping the original hold as the fallback.
- Metrics: saga state counts, lease takeovers, payment-unknown age, sweeper lag.
- Authentication on `/admin/*`.

## How this was built
I built this with Claude Code as an AI assistant, which the guidelines allow. The design
decisions are mine and are recorded in `docs/decisions-notes.md`. I worked uncommitted at
first, so the first 7 commits were made together at 19:42 on 8 Dec; later commits are
incremental.
