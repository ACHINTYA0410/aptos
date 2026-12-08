# Design appendix

Detail behind [design.md](design.md). All numbers are from the 8 Dec 2026 runs listed in the README, on the
machine described in the README.

## A. Failure modes: full test names
| Failure | Tested by |
|---|---|
| kill -9 at each saga step | `CheckoutTest.killedMidCheckoutIsFinishedByRecoveryExactlyOnce` (6 crash points); `crash_matrix.py` in Docker (11 points: 6 with every charge succeeding, 5 with every charge declined) |
| One replica killed mid-load | `chaos.sh` (app1, in `run_all.sh`); `TARGET=app2 bash chaos.sh` |
| Both replicas killed | `kill_both.sh` |
| Database restart | By hand, once (section C) |
| Payment provider down | `CheckoutTest.timeoutReturns202AndRecoveryFinishesTheOrder`, `CheckoutTest.unresolvedPaymentPastDeadlineIsRefundedAndReleased`; by hand, once (section C) |
| Charge in flight, provider says NOT_FOUND | `CheckoutTest.notFoundIsNotNotChargedAndALateOriginalChargeTakesNoSecondPayment`, `CheckoutTest.notFoundPastTheDeadlineIsRefundedReleasedAndALateChargeIsRefused` |
| Duplicate replay | `IdempotencyTest.replayAfterCompletionIsByteIdentical`, `IdempotencyTest.twentyConcurrentCallsRunTheHandlerOnce`; 500 replays in every `load.py` run |
| Replay sent to the other replica | `CheckoutTest.replayLandingOnTheOtherReplicaIsByteIdentical`, `CheckoutTest.sameKeyOnBothReplicasAtOnceMakesOneOrderAndOneCharge` |
| Clock skew between replicas | `ReservationTest.holdExpiresAboutFiveMinutesFromDatabaseNow` (expiry comes from the database clock); no skew was injected |
| Sweeper and checkout on the same hold | `ReservationTest.sweeperNeverExpiresAReservationThatIsCheckingOut`, `CheckoutTest.sweeperAndRecoveryRacingForOneReservationReleaseItExactlyOnce` |
| Lost race for stock | `ReservationTest.loserOfARaceForTheOneShipmentNodeIsReplannedNotRejected`, `ReservationTest.aHundredUnitsOnFiveNodesGoToExactlyAHundredBuyers` (with a fixed limit of 3 retries only 95-97 of 100 buyers were served; now all 100 are) |
| Capped search loses to greedy | `OptimalAllocatorTest.cappedSearchThatLosesToGreedyOnDistanceReturnsGreedy` (32 nodes, cap 30: the two nearest are cut, greedy's plan is returned and the explanation says "capped node list") |

## B. Allocation benchmark (`alloc_bench.py`, 500 orders per set)
| Set | Allocator | Split-shipment rate | Avg shipments | Avg distance km |
|---|---|---|---|---|
| Adversarial (built to tempt greedy) | greedy | 100.0% | 3.09 | 15.9 |
| | mine | 18.4% | 1.18 | 33.3 |
| Neutral (random orders, network from `seed.py --seed 44`) | greedy | 99.6% | 3.38 | 46.9 |
| | mine | 75.2% | 1.86 | 56.8 |

- **Planning time (mine):** adversarial p50 0.62 ms / p99 3.25 ms; neutral p50 0.64 ms / p99 3.07 ms.
- **Bound hit:** adversarial 0 of 500; neutral 149 of 500 (more than 30 nodes held one of the order's SKUs).
- **Shipments:** mine never used more than greedy.

## C. Drills
| Drill | How | Result |
|---|---|---|
| kill -9 app1 under load | `chaos.sh` in `run_all.sh` | 5,000 of 5,000 answered (421 / 37 / 72 / 4,470 for 201 / 202 / 402 / 409); 500 replays identical; reserved 0 at +6 min; 11/11 checks PASS |
| kill -9 app2 under load | `TARGET=app2 bash chaos.sh` | 5,000 answered (433 / 28 / 83 / 4,456); 500 replays identical; reserved 0 at +6 min; 11/11 PASS |
| Both replicas killed, started 14 s later | `kill_both.sh` | 5,000 answered (435 / 27 / 73 / 4,465); 500 replays identical; every order final; reserved 0 at +6 min; 12/12 PASS |
| Postgres restarted mid-load | By hand, once, on a local (non-Docker) Postgres | All checkouts answered, 300 replays matched, reserved 0 about 40 s later, invariants held |
| Payment provider stopped for 30 s mid-load | By hand, once, on the same local (non-Docker) setup | 325 orders went PAYMENT_UNKNOWN, all resolved and reconciled with the provider, reserved 0 about 70 s after it came back |
