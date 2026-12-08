# Design: omnichannel inventory reservation and allocation
Full test names, benchmark numbers and drill details are in [design-appendix.md](design-appendix.md).

## 1. The hard core
- **Zero oversell across two replicas, without a global lock.** Both replicas sell the same units at once; a table lock or SERIALIZABLE would make every checkout queue behind every other.
- **Payment "unknown".** A timeout doesn't say whether money was taken. Calling it failed can keep money for a cancelled order; calling it paid can ship unpaid goods.
- **Allocation is set-cover-like.** Fewest shipments means the smallest node set covering the cart: NP-hard in general, and it must finish inside a request.
- **Saga recovery after kill -9.** A replica can die between any two lines, even between charging the card and recording it. Another replica must finish the order, each step once.

## 2. Components
Two identical replicas share one Postgres and one payment provider; no correctness state lives in a replica's memory. The full diagram is `docs/generated/component-diagram.mmd`.

```mermaid
flowchart LR
    client([client / load.py]) --> nginx[nginx :8080<br/>round-robin, retries only<br/>undelivered requests]
    nginx --> app1 & app2
    subgraph app1 [app1 - same image as app2]
        direction TB
        ctl[ReservationController<br/>CheckoutController, OrderController] --> idem[Idempotency]
        idem --> res[ReservationService] --> alloc[OptimalAllocator<br/>+ GreedyAllocator]
        ctl --> saga[CheckoutSaga] --> pay[PaymentClient<br/>2 s timeout]
        res --> stock[StockRepository]
        saga --> stock
        sweep[[ExpirySweeper, every 1 s]] --> stock
        rec[[RecoveryWorker, every 1 s]] --> saga
    end
    app2[app2]
    app1 & app2 --> pg[(Postgres 16)]
    pay --> mock[mock-payment<br/>FastAPI + SQLite]
    app2 --> mock
```

## 3. Data model
| Table | Key columns | Protects |
|---|---|---|
| `stock` | PK `(node_id, sku)`; `available`, `reserved`, `sold`, `safety_stock` | No oversell; safety stock kept |
| `reservations`, `reservation_lines` | `status`, `expires_at`; `(reservation_id, node_id, sku)` | Expiry; release and sale move exactly the held units |
| `orders`, `order_events` | UNIQUE `reservation_id`, `idempotency_key`; `state`, `lease_owner`, `lease_until`, `deadline_at` | One order per hold and key; one driver at a time |
| `shipments`, `shipment_lines` | UNIQUE `(order_id, node_id)` | sold = shipped |
| `idempotency_keys` | PK `key`; `request_hash`, `status`, `response_body` (bytea) | One stored result per key |

CHECKs: `stock_units_conserved` (available + reserved + sold = initial), `stock_non_negative`, `stock_safety_kept` (available >= safety_stock), `idempotency_response_iff_completed`; a trigger refuses any UPDATE of a COMPLETED key. Postgres is the one place both replicas' writes meet, so a bug in either replica fails the write instead of overselling.

## 4. Consistency model
- **Conditional updates.** A hold is `UPDATE stock ... WHERE node_id = ? AND sku = ? AND available - safety_stock >= q`: one row means I got the units, zero means another cart was first. Only touched rows are locked, always in `(node_id, sku)` order, so carts can't deadlock.
- **Re-planning.** I plan from an unlocked snapshot. On a 0-row update I roll back to a savepoint and re-plan; 409 only when the snapshot shows a real shortage. Retries are bounded by the first snapshot's units + 3, since each lost race means another cart took a unit.
- **Time.** Expiry, leases and deadlines use Postgres `now()`. A replica's clock only times an HTTP wait and the allocator's 50 ms budget; neither decides correctness.
- **Workers.** The sweeper and recovery worker run on both replicas every second with `FOR UPDATE SKIP LOCKED`. The sweeper touches only HELD holds; checkout first moves an unexpired hold to CHECKING_OUT, so they never share one.

## 5. Saga recovery
```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RESERVATION_CONFIRMED: hold HELD -> CHECKING_OUT
    PENDING --> FAILED: hold expired
    RESERVATION_CONFIRMED --> PAYMENT_PENDING: deadline_at, charge_id stored
    PAYMENT_PENDING --> PAID: CHARGED
    PAYMENT_PENDING --> PAYMENT_DECLINED: DECLINED, hold released
    PAYMENT_PENDING --> PAYMENT_UNKNOWN: timeout / error
    PAYMENT_UNKNOWN --> PAID: query CHARGED
    PAYMENT_UNKNOWN --> PAYMENT_DECLINED: query DECLINED / REFUNDED
    PAYMENT_UNKNOWN --> PAYMENT_PENDING: query NOT_FOUND, re-send
    PAYMENT_UNKNOWN --> FAILED: past deadline, refunded, released
    PAID --> ALLOCATED: held units sold, shipments written
    PAID --> FAILED: allocation failed, refunded
    ALLOCATED --> CONFIRMED
    CONFIRMED --> [*]
    PAYMENT_DECLINED --> [*]
    FAILED --> [*]
```
- **One step, one transaction.** `SELECT ... FOR UPDATE` checks the order's state and my lease; the step's writes, new state, event and any client response then commit together.
- **State first.** PAYMENT_PENDING, with the deadline and charge id (= order id), commits before the charge is sent.
- **Who resumes.** The request thread holds a 30 s lease. If its replica dies, a recovery worker on either replica takes the order once the lease expires and continues from the stored state. A charge may be sent twice, but with the same id, which the provider dedupes.

## 6. Payment unknown
- **Policy.** Timeout, network error or non-2xx means unknown, never failed: the client gets `202 PAYMENT_UNKNOWN` and the stock stays held. Recovery asks `GET /charges/{id}`: CHARGED continues, DECLINED or REFUNDED releases, NOT_FOUND re-sends with the same id.
- **NOT_FOUND isn't "not charged".** The charge may still be in flight; had I released the stock, its late arrival would take money for a cancelled order. Re-sending forces an answer, and dedupe stops a second charge.
- **Deadline.** `now()` + 4 minutes from PAYMENT_PENDING; after it I refund (a no-op if nothing was taken), release, and end FAILED. A refund for an unseen id leaves a tombstone, so a late charge takes nothing.

## 7. Allocation
In the brief's example greedy takes S7 (5 km, C), then W1 (10 km, A and B): 2 shipments. W2 (40 km) holds all three, and shipments rank above distance. A plan is a node subset: I try sizes k = 1, 2, ... and, within the first feasible k, run a depth-first search pruned on coverage and distance, with node ids breaking ties. The bound is 30 candidate nodes and 50 ms; past it I keep the best plan found or greedy's, and the explanation says so. That can cost optimality (a test shows the cap losing to greedy on distance), never correctness: 2,000 random cases match brute force. On the harness sets the split rate fell from 100% to 18.4% (adversarial) and from 99.6% to 75.2% (neutral), with p99 planning of 3.25 ms and 3.07 ms. Distance rises because consolidating pulls in farther nodes.

## 8. Idempotency
- **Claim.** `/reservations` claims its key in its own transaction with a 30 s lease, then commits the work and the stored response together. `/checkout` claims the key together with the PENDING order in one transaction; the saga or its recovery writes the response.
- **Replay while running.** It polls every 50 ms for up to 10 s, then gets `409 REQUEST_IN_PROGRESS` with `Retry-After` (not stored).
- **Takeover.** An expired `/reservations` claim is taken over by exactly one caller; a slow original finds the stored result and rolls back.
- **Written once.** Responses are written only `WHERE status = 'IN_PROGRESS'`, and the trigger blocks later changes. A different body under the same key gets 422.

## 9. Failure modes
| Failure | What happens | Tested by |
|---|---|---|
| kill -9 at each saga step | Lease expires; other replica resumes; charged once | `CheckoutTest`, crash matrix |
| One replica killed mid-load | nginx uses the survivor; sagas recovered | `chaos.sh` (app1, app2) |
| Both replicas killed | 502s; client retries; recovery after restart | `kill_both.sh` |
| Database restart | Transactions abort; no step half-done | By hand, once |
| Payment provider down | Unknown; stock held; refund at deadline | `CheckoutTest`; by hand, once |
| Duplicate replay | Stored bytes; no second order | `IdempotencyTest`, `load.py` |
| Replay to the other replica | State lives in Postgres | `CheckoutTest` |
| Clock skew | No effect: Postgres `now()` | `ReservationTest`; not injected |

## 10. What I left out, and the risk that remains
- **Hot-SKU batching:** not built; this machine caps even `GET /health` at about 35 requests/s, so no gain could be measured. Risk: holds on a hot SKU queue on a few row locks.
- **A real payment provider:** my policy needs one that dedupes by charge id and refuses a charge after its refund.
- **No auth on `/admin/*`, no idempotency-key TTL, no re-optimising at checkout.**
- **Provider down at the deadline:** the refund can't be confirmed, so stock stays held past 6 minutes.
