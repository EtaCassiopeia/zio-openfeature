# Changelog - spec validation of zio-openfeature (extras)

## Round 1 - Trace Validation
- All 71 traces (1986 records) pass with the spec as generated. No fix to the spec, the traces or the harness.
- Coverage recounted on this spec: 49 of 49 model actions, 36 of 49 without the actions that only an event shows. `harness/trace-coverage.md` came out identical.
- Negative controls: a wrong value in 73 of the 74 compared fields is rejected. The exception is `Read.call`, because all five read methods take the same model step.
- Acceptance form: `Trace.cfg` keeps `POSTCONDITION TraceMatched` and not the `PROPERTIES TraceMatched` that Phase 0 step 5 names. The traces hold intervals, so a trace passes when some order of the overlapping steps explains it. A temporal property asks that of every order and rejects 13 of the 71 real traces (channel-contended-2, channel-race-3 and -4, deferred-hand-over-1, -3 and -4, hocon-older-properties-last, hocon-reloads-2 and -4 to -8). The postcondition fails when no order consumes the whole trace, as the negative controls show.

## Round 1 - Model Checking
- `MC.cfg`: no violation. The search finished: 3,780,208 states generated, 1,038,968 distinct, depth 29, deadlock check on (`output/MC_run1.out`). No fix to the spec or to an invariant.
- Converged: both phases passed in this round and the spec did not change.

## Bug Hunting
- All 31 `MC_hunt_*.cfg` ran breadth-first: the 27 safety configs with the deadlock check, then the 4 `_live` ones. Every search that met no violation finished, and so did all four liveness searches, so no simulation was needed. Outputs: `output/MC_hunt_*_bfs.out`; numbers: "Coverage" in `bug-report.md`.
- Configs added: `MC_hunt_s2_other_load_c1.cfg` and `MC_hunt_s2_other_load_c2.cfg`. They go on past the violation of `MC_hunt_s2_other_load.cfg`, which had no continuation. Both hold.
- [fix-inv] LastReturnedSuccessIsReady: it asked for READY whenever the `reload()` that returned last succeeded. No implementation can meet that, because a call can always return after another one has failed on a newer file, also under a lock (`output/extra/extra_locked_last_return.cfg`). It is in no config any more. `NoOlderFailureOverSuccess` replaces it in `MC_hunt_s2_overlapping_reloads.cfg` and `_c2.cfg`: with no `reload()` running, ERROR does not stand over a config read from a newer file than the one that failed (`docs/extras.md:75-76`, `HoconProvider.scala:213-214`). With one `reload()`, `LastStoredSuccessIsReady` says the same, so `MC_hunt_s1_two_reads.cfg`, `_c1`, `_c2` and `MC_hunt_s2_other_load.cfg` just lost it.
- That changes what D-6 is. The recorded run `hocon-failure-stored-last`, listed as harmless before, breaks the new invariant in every accepted order (Bug 6). The other case, a newer failure that returns first (`hocon-error-after-success`), is no defect. `Breaks` in `Trace.tla`, `harness/coverage.py`, two rows of `harness/trace-coverage.md`, `brief-coverage.md` and `instrumentation-spec.md` (3.5, 3.6) follow. No action changed.
- Run again after that change: 71 of 71 traces pass, coverage is unchanged (49 of 49, 36 of 49 without event-only actions), the negative controls reject 73 of 74 fields as before, and `MC.cfg` has the same counts (`output/MC_run2.out`). `base.cfg` holds as well (`output/base_run1.out`). All 31 hunting configs and the runs in `output/extra/` were done again too: the same verdicts, and the same counts in every complete search. Where a search of Scenarios 3 to 5 stops at a violation, the counts differ slightly from its first run, because that one used two workers. The saved outputs use one and are reproducible.
- Liveness: each of the two violations also occurs with two domains instead of one, and each of the two configs that hold reaches its premise (`output/extra/*_raised.out`, `*_premise.out`).
- [bug] EvalRead: the typed read runs on a config in which the flag is `null` or gone (`NoMissingAsGeneral`; D-1, Bug 1).
- [bug] EvalRead: the same with a scalar in place of the flag's parent (`AnswerFromOneConfig`; D-2, Bug 2).
- [bug] Install: a `reload()` stores the older config over a newer one (`ConfigNeverOlder`; D-3, Bug 3).
- [bug] LastCheck, PutAndLeave: a running load adopts the new copy of the properties and stores its old result under it (`ReloadSeesChange`; D-4, Bug 4).
- [bug] PublishProps: an older copy of the properties is published last (`ReloadSeesChange`; D-5, Bug 5).
- [bug] StoreStateError: ERROR of an older failure over a newer success (`NoOlderFailureOverSuccess`; D-6, Bug 6).
- [bug] LosingRead, StoreReady: a second `initialize()` returns normally during `Constructing` (`ReadyImpliesServing`, `ReadyHandlersOnlyWhenServing`, `SettledReadyServes`, `HooksMatchAnswer`; D-7, Bug 7).
- [bug] ShutdownSwap, StartDelegate: the delegate waits for a `shutdown()` that nobody passes on (`BuiltDelegateEventuallyShutDown`, and a deadlock; D-8, Bug 8).
- [bug] StartDelegate: the delegate is started after `shutdown()` has returned (`NoInitAfterShutdown`; D-9, Bug 9).
- [bug] ConstructThrow, DelegateFails: the delegate's error leaves an overtaken `initialize()` (`OvertakenInitIsFatal`; D-10, Bug 10).
- [bug] TeardownStart: a blocked `shutdown()` of the delegate keeps back the failure of its start (`FailedStartIsReported`; D-11, Bug 11).
- [bug] EmitRead, CallbackStart: an emission calls `onEvent` after `detach()` has returned (`NoEventAfterDetach`; D-12, Bug 12).

## Result
Converged in 1 round. Bug hunting: 12 bugs found.
