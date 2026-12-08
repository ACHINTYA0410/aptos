# Aptos P1 — Omnichannel inventory reservation and allocation

## What this is
A take-home assessment. I (Achintya) must be able to explain every line.
Prefer simple, explicit code over clever abstractions. No dead code.
When you make a design choice, tell me the alternative and why you didn't pick it.

## Requirements (from the brief)
- POST /reservations holds cart lines for 5 minutes; expired holds return to stock with no API call.
- POST /checkout: confirm reservation -> charge payment -> allocate nodes -> confirm order.
  Every failure undoes exactly what was done before it.
- Mock payment: 15% decline, 5% timeout with unknown result.
- Allocation: fewest shipments first, then shortest total distance. Safety stock is never sold online.
- Every write takes an Idempotency-Key header. A replay returns the original result,
  even while the first call is still running.
- Two replicas behind a load balancer. Either can be killed with kill -9 mid-checkout.

## Invariants (the harness checks these; breaking one = automatic fail)
- For every (node, sku): sold + reserved + available = initial. Enforced by a DB CHECK constraint.
- available >= safety_stock always (DB CHECK). Nothing allocated from a node without stock.
- Zero oversell across replicas, WITHOUT a global lock on the inventory table.
- Same Idempotency-Key -> byte-identical status code and body, exactly one order.
- 6 minutes after a replica is killed, reserved stock is 0.

## Stack
- app/: Java 21, Spring Boot 3, JdbcTemplate (explicit SQL), Flyway, PostgreSQL 16.
  Tests: JUnit 5 + Testcontainers.
- harness/: Python 3.11 (httpx, asyncio, psycopg). Seed, mock payment, load, invariant
  checker, chaos, crash matrix, live monitor, allocation benchmark.
- docker-compose.yml: postgres, app1, app2, nginx (round-robin), mock-payment.

## Layout
- app/src/main/java/.../reservation   holds + expiry sweeper
- app/src/main/java/.../idempotency   key claim + stored responses
- app/src/main/java/.../checkout      saga state machine + recovery worker
- app/src/main/java/.../payment       client for mock provider (charge, query, refund)
- app/src/main/java/.../allocation    optimizer (pure, no DB) + greedy baseline
- harness/                            everything that is not the application
- docs/design.md                      MY design doc (do not write it for me)

## Rules
- All stock changes are conditional UPDATEs on specific rows, locked in a fixed
  (node_id, sku) order to avoid deadlocks. No table locks, no SERIALIZABLE.
- Background workers use FOR UPDATE SKIP LOCKED so both replicas can run them safely.
- All time checks (hold expiry, leases, deadlines) use Postgres now(), never the
  replica's clock. Tests move time by UPDATEing timestamps, never by sleeping.
- Persist saga state BEFORE every external call.
- Never use in-memory state for correctness; a replica can die at any line.
- A stored idempotency response is written once and never overwritten.
- Every new behaviour gets a test aimed at how it can break, not just the happy path.
- Always run `mvn -q test` (in app/) after changes and show me the result.
- Do not commit; I review the diff and commit myself.

## Decisions (filled in after Phase 0)
- Where holds live: per node. A reservation runs the allocator and holds units at specific
  (node, sku) rows. Why: the invariant is checked per node, so it stays exact, and
  allocation can't fail after the card is charged. Cost: nodes are chosen at reservation
  time and not re-optimised at checkout.
- Zero oversell: one conditional UPDATE per line (WHERE available - safety_stock >= qty),
  lines locked in (node_id, sku) order. Only the touched rows are locked. If a line updates
  0 rows (another cart got there first), roll back to a savepoint, re-read stock and re-plan,
  until the plan reports a real shortage, bounded by the units in the first snapshot + 3
  (each lost race means another cart took a unit); 409 OUT_OF_STOCK only then. DB CHECK
  constraints back this up, so a bug can't oversell either.
- Time: every expiry, lease and deadline check uses Postgres now(), never a replica's clock.
- Expiry: a sweeper on both replicas every 1 s, using FOR UPDATE SKIP LOCKED. It only touches
  HELD rows; checkout moves a hold to CHECKING_OUT first, so the two can't race.
- Payment unknown policy: write PAYMENT_PENDING before calling, with charge_id = order id.
  A timeout -> PAYMENT_UNKNOWN; stock stays held. Reconcile by GET /charges/{id}:
  CHARGED -> continue, DECLINED -> release, NOT_FOUND -> re-send the charge with the same id
  (the provider is idempotent, so no double charge). Deadline 4 min after checkout:
  refund if charged, release, FAILED. A refund that arrives first blocks a late charge
  (tombstone).
- Saga recovery: each order has lease_owner and lease_until (30 s). A recovery worker on
  both replicas picks up non-final orders with expired leases (SKIP LOCKED) and resumes
  from the stored state. Each step claims the order row with SELECT ... FOR UPDATE and
  checks its state, so a step runs once.
- Allocation search bound: fewest shipments, then distance, then node ids. Iterative
  deepening over node subsets with branch-and-bound; at most 30 candidate nodes and a
  50 ms budget, after which the best plan found or greedy is used and the explanation
  says so. Can cost optimality, never correctness.
- Idempotency wait policy for in-progress keys: the claim is committed before the work that
  can be slow, so the other replica sees it. /reservations claims the key in its own
  transaction with a 30 s lease, and the claim is taken over if its replica died. /checkout
  claims the key together with the PENDING order in one transaction (one key, one order); that
  claim has no lease, and the saga or its recovery writes the response. A replay polls every
  50 ms for up to 10 s, then returns 409 REQUEST_IN_PROGRESS with Retry-After (not stored).
  A DB trigger stops a stored response from ever being overwritten.
