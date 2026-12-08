| Test / scenario | Proves |
|---|---|
| **SchemaConstraintsTest** (app, Postgres) | |
| sellingMoreThanInitialIsRejected | Postgres rejects sold > initial (`stock_units_conserved`) |
| sellingIntoSafetyStockIsRejected | Postgres rejects available < safety_stock (`stock_safety_kept`) |
| negativeReservedIsRejected | Postgres rejects reserved < 0 (`stock_non_negative`) |
| sellingWithinSellableStockIsAllowed | The CHECKs don't block a legal sale |
| completedIdempotencyResponseCannotBeOverwritten | Trigger freezes a COMPLETED idempotency row |
| completedIdempotencyRowMustCarryAResponse | COMPLETED without a stored response is impossible |
| healthReportsReplicaId | /health names the replica (used to see round-robin) |
| allocationCompareRunsBothAllocatorsOnTheBriefExample | Benchmark endpoint runs optimizer and greedy; brief example 1 vs 2 shipments |
| adminStockListsRows | /admin/stock returns exact rows for the harness |
| databaseSessionsUseUtcWhateverTheHostZone | JDBC sessions run in UTC; a Windows JVM zone id ("Asia/Calcutta") can't break the connection to postgres:16 |
| **ReservationTest** (app, Postgres) | |
| holdTakesStockAndExpiryReturnsIt | Hold moves available -> reserved; expiry (time moved by UPDATE) returns it with no API call |
| holdExpiresAboutFiveMinutesFromDatabaseNow | expires_at = DB now() + 5 min |
| sweeperLeavesUnexpiredHoldsAlone | Sweeper touches only expired holds |
| lastUnitRaceHasExactlyOneWinner | 50 threads, 1 unit: exactly 1 hold, 49 OUT_OF_STOCK, no oversell |
| safetyStockIsNeverReserved | Brief example: S7 (3 on hand, safety 2) not used for a request of 2 |
| safetyStockAloneCannotServeAnOrder | Safety stock alone yields 409, untouched |
| cartIsAllOrNothing | One out-of-stock line -> nothing held, 409 names the SKU |
| oppositeLineOrderDoesNotDeadlock | 400 carts locking two rows in opposite cart order: no deadlock (fixed lock order) |
| sweeperNeverExpiresAReservationThatIsCheckingOut | CHECKING_OUT holds are never swept |
| twoSweepersReleaseEachExpiredHoldExactlyOnce | Two concurrent sweepers (SKIP LOCKED): each hold released once |
| loserOfARaceForTheOneShipmentNodeIsReplannedNotRejected | Stale snapshot -> 0-row UPDATE -> savepoint rollback, re-plan -> 2-shipment plan, not 409 |
| aHundredUnitsOnFiveNodesGoToExactlyAHundredBuyers (100 and 200 buyers) | 100 units on 5 nodes: exactly 100 win; with 100 buyers all must win, so one false OUT_OF_STOCK from lost re-plan races fails it |
| **IdempotencyTest** (app, Postgres) | |
| writeWithoutKeyIsRejected | Missing Idempotency-Key -> 400, nothing written |
| twentyConcurrentCallsRunTheHandlerOnce | 20 concurrent same-key calls: 1 execution, 20 identical responses |
| replayAfterCompletionIsByteIdentical | Replay returns stored status and bytes |
| sameKeyWithDifferentBodyIsRejected | Same key, different body -> 422 IDEMPOTENCY_KEY_REUSED |
| anErrorResultIsReplayedToo | A 409 is a result: replayed identically even after stock arrives |
| abandonedClaimIsTakenOverAndCompletesOnce | Claim with expired lease (dead replica) is taken over and completes once |
| liveClaimIsNotTakenOverAndTheCallerIsToldToRetry | Live claim: wait 10 s, then 409 REQUEST_IN_PROGRESS + Retry-After, not stored |
| **CheckoutTest** (app, Postgres + mock payment) | |
| declineReturnsStockToItsExactPriorLevel | Decline -> exact prior stock, no shipments, RELEASED, not charged |
| successSellsTheHeldUnitsAndRecordsShipments | Success -> reserved -> sold at held nodes, shipments, 6 events, allocation explanation |
| replayReturnsTheSameBytesAndCreatesNoSecondOrder | Checkout replay: same bytes, 1 order, 1 charge |
| expiredReservationIsRejectedAndNothingIsCharged | Expired hold -> 409 RESERVATION_EXPIRED, no charge; sweeper returns the hold |
| twoKeysCheckingOutOneReservationMakeOneOrder | Two keys, one reservation, concurrently -> one order |
| lastUnitRaceAcrossTwoAppInstances | Two app instances, inline checkout of the last unit -> one 201, one 409 |
| timeoutReturns202AndRecoveryFinishesTheOrder | Timeout -> 202 PAYMENT_UNKNOWN, stock held; recovery confirms with exactly one charge; replay still 202 |
| unresolvedPaymentPastDeadlineIsRefundedAndReleased | Unknown past deadline -> refund + release -> FAILED, no money kept, provider shows REFUNDED |
| notFoundIsNotNotChargedAndALateOriginalChargeTakesNoSecondPayment | Provider NOT_FOUND -> re-send with same charge id; the in-flight original lands afterwards -> 1 charge, CONFIRMED, sold once |
| notFoundPastTheDeadlineIsRefundedReleasedAndALateChargeIsRefused | NOT_FOUND persists: before deadline stock stays held; past deadline refund tombstone, late charge refused (0 taken), RELEASED, FAILED, reserved 0 |
| killedMidCheckoutIsFinishedByRecoveryExactlyOnce (x6 crash points) | Crash after order created / confirmed / payment pending / charge call / paid / allocated: recovery finishes, charged once, sold once, replay stable |
| allocationFailureAfterPaymentRefundsAndNeverSells | Allocation failing after payment -> refund, FAILED, nothing sold |
| replayLandingOnTheOtherReplicaIsByteIdentical | Replay on the other replica returns the same bytes |
| sameKeyOnBothReplicasAtOnceMakesOneOrderAndOneCharge | Same key on both replicas at once -> 1 order, 1 charge, identical bodies |
| sweeperAndRecoveryRacingForOneReservationReleaseItExactlyOnce | Sweeper vs recovery on one expired hold: released once, order FAILED, replay 409 |
| inlineCheckoutOutOfStockIsA409AndCreatesNoOrder | Inline checkout without stock -> 409, no order |
| **OptimalAllocatorTest** (pure Java) | |
| briefExampleShipsOnceFromTheFartherWarehouse | Brief example: one shipment from W2; greedy gives 2; explanation names runner-up |
| safetyStockExampleSkipsTheStoreThatCanOnlyPartlyServe | Brief safety-stock example at allocator level |
| shortageNamesTheSkuNoSubsetCanCover | Infeasible order -> Shortage(first short SKU) |
| twoWeakNodesTogetherBeatSplittingThreeWays | Dominated nodes are not pruned |
| sameShipmentsLosesOnDistance | Explanation "same shipments, +18.0 km" |
| equalScoresAlwaysPickTheSamePlan | 1000 shuffled runs with ties -> same plan (lowest node ids) |
| largeNetworkFinishesWithinBudget | 205 nodes, 50 SKUs, 5 lines within the 50 ms budget |
| budgetExhaustionFallsBackAndSaysSo | Zero budget -> greedy fallback, explanation says so, order covered |
| cappedSearchThatLosesToGreedyOnDistanceReturnsGreedy | 32 nodes, cap 30: search misses the 2 near nodes; same shipment count, greedy shorter -> greedy plan returned, explanation says "capped node list" |
| **AllocatorPropertiesTest** (JUnit 5, java.util.Random seed 20261208) | |
| optimizerMatchesBruteForceAndNeverLosesToGreedy | 2000 cases (<= 4 lines, <= 12 nodes): equals brute force, <= greedy shipments, never over-allocates, always covers |
| **test_mock_payment.py** (pytest) | |
| test_same_charge_id_never_takes_money_twice | Charge idempotent by charge_id |
| test_forced_outcome_applies_to_one_charge | /admin/force affects one charge only |
| test_timeout_is_recorded_before_the_slow_answer | TIMEOUT records the outcome before the slow 504 |
| test_random_outcomes_are_reproducible_from_the_seed | Same seed -> same outcomes |
| test_refund_returns_money_and_blocks_a_late_charge | Refund returns money; refund-before-charge tombstone blocks a late charge |
| test_restart_remembers_charges | Restart keeps charges (SQLite) |
| test_in_flight_charge_is_not_found_until_it_lands_and_lands_once | IN_FLIGHT charge: NOT_FOUND until it lands; landing after a re-send takes no second payment |
| test_in_flight_charge_landing_after_a_refund_takes_no_money | A charge landing after its refund (tombstone) takes nothing |
| test_fifty_concurrent_charges_with_one_id_take_money_once | 50 concurrent identical charge_ids -> 50 x CHARGED, money taken once |
| test_concurrent_refunds_and_a_late_landing_never_take_money | Concurrent refunds racing late landings after a tombstone -> 0 taken |
| **Harness** | |
| preflight.py | Fails fast unless PG_DSN is the compose Postgres 16 with our schema, the mock answers, and nginx reaches both replicas |
| seed.py | Reproducible network: 5 WH + 200 stores + W1/S7/W2, exactly 1,200 sellable scarce units, plus CRASH-SKU (200 at W1) for the crash matrix |
| load.py | 5,000 concurrent checkouts with client retries; per-SKU sell-through (sellable, sold, reserved, left, 409s) and suspect false out-of-stock; 500 replays byte-identical, no new orders |
| load.py --hot | Same, all traffic on 3 SKUs (hot-row contention) |
| check_invariants.py | Conservation, safety, reserved = live holds, sold = shipped, shipments only for sold orders, key/response consistency, payments reconcile (--payments), reserved = 0 (--expect-no-reserved), every order final (--expect-final) |
| watch.py | Violations stay 0 every second during runs |
| crash_matrix.py / .sh | Real JVM halt (CRASH_AT) in Docker. Payments CHARGED: 6 points -> CONFIRMED, charged once. Payments DECLINED: 5 points -> PAYMENT_DECLINED, charged 0, hold RELEASED, nothing sold. Reserved 0 and replay identical after every point |
| chaos.sh (TARGET=app1 default, or app2) | docker kill -s KILL of that replica mid-load; all answered, replays match, reserved = 0 at +6 min, invariants + payments |
| kill_both.sh | docker kill -s KILL of app1 AND app2 mid-load, both started 10 s later; all answered, replays match, every order final, reserved = 0 at +6 min, invariants + payments |
| alloc_bench.py | Adversarial set (500 greedy-tempting orders) and neutral set (500 random orders on the seeded network): split rate, avg shipments/distance, p50/p99 planning, bound hits; never more shipments than greedy |
| run_all.sh | Everything above in order with a PASS/FAIL summary |
