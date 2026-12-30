# CR-D-27

Status: MASKED
Run: zof-optimizely-1

## Description

When `initialize()` runs again after a failed start, `getState` keeps answering `ERROR` for as long as the retry waits for the datafile (up to `initWait`, 25 s by default). `docs/optimizely.md:38` documents `ERROR --> NOT_READY: initialize again`. The retry branch (`:124-128`) moves the lifecycle from `Failed` to `Initialized` and creates a new latch, but never stores `NOT_READY`.

The wrong state is real. In every documented flow tested, though, it changes nothing for consumers except the wording of some messages. Four things mask it, and the run shows each one working:

- **Evaluations answer the same in both states.** `decide` (`:481`) returns `PROVIDER_NOT_READY` for every state except `READY` and `STALE`.
- **A breaker whose own start failed is already open.** `CircuitBreakerProvider` is the only production code that acts differently on `ERROR` and `NOT_READY` (`CircuitBreakerProvider.scala:474`). A polled `ERROR` leaves an open circuit unchanged (`CircuitBreaker.scala:316`).
- **The `NOT_READY` gate keeps evaluations away from a closed breaker** while the SDK runs the retry (`Evaluator.scala:81`, and the Java SDK client).
- **A breaker that does open on the wrong state closes by itself.** The next poll after `READY` closes it, or its reset-timeout probe if it polls only once.

## Trigger scenario

1. The datafile URL answers 500. `FeatureFlagRegistry.getClient("checkout")` fails after `initWait`, and `getState` is correctly `ERROR`. The registry leaves the provider running for a retry (`FeatureFlagRegistry.scala:333-339`).
2. The application calls `getClient("checkout")` again, as `docs/providers.md:338-341` describes. This runs `initialize()` again, which waits for the datafile.
3. `getState` still answers `ERROR`, where the diagram says `NOT_READY`.
4. The wait ends in `READY` if the datafile loads, `ERROR` if it does not, or `NOT_READY` after a shutdown.

An application that calls `initialize()` a second time itself gets the same state.

## Developer intent

- The retry branch came with #306, which fixed #265 (a retry did nothing). Its comment (`:125-126`) says the failed start set `ERROR`, not that `ERROR` should stay.
- The diagram came later, with #557. Neither change says `ERROR` during a retry is intended.
- `OptimizelyLifecycleRaceSpec:78-135` asserts `ERROR` after the failure and `READY` after the retry, but never the state during the wait.
- Initializing again after a shutdown does show `NOT_READY` while it waits. `LongAwareMultiProvider` also starts each cycle that way (`:649`).
- None of the 582 issues and 698 pull requests, searched on 2026-12-30, reports this. The closest (#265, #646/#664, #1229/#1272) are different defects.
- `main` still had the same branch and diagram that day, so it is unfixed there.

## Reproduction result

**The wrong state reproduces at Level 0 on unmodified code (`f5621196`). No lasting harm appeared at any level up to 3.** All 100 facts that are not timings were identical in five consecutive runs.

Files are `repro/test_bugCR-D-27_retry_state.sh` and `.scala`, with the output in `repro/CR-D-27.log`:

```
cd .specular-output/repro && timeout 300 ./test_bugCR-D-27_retry_state.sh > CR-D-27.log 2>&1    # exit 0, 18 s
```

The same program also runs against a control: a copy of the provider with one added line that stores `NOT_READY` when a retry starts. Any difference in what consumers see is the defect's effect.

The state, on unmodified code (`P1` is the retry on its own, `P3` the registry's retry):

```
P1.recovers | getState 700 ms into the wait | ERROR (retry still parked in its datafile wait: true)
P1.recovers | getState after the retry | READY
P1.recovers | every state from the start of the retry | ERROR -> READY
P1.fails-again | every state from the start of the retry | ERROR
P1.shut-down | every state from the start of the retry | ERROR -> NOT_READY
P3.registry-sync | getState while the second getClient retries | ERROR (getClient still waiting: true)
P3.registry-sync | second getClient | succeeded with status Ready, getState READY
P3.registry-sync | evaluation through that client | served true
```

The control, where it differs:

```
> P1.recovers | every state from the start of the retry | ERROR -> NOT_READY -> READY
> P1.fails-again | every state from the start of the retry | ERROR -> NOT_READY -> ERROR
> P3.registry-sync | getState while the second getClient retries | NOT_READY (getClient still waiting: true)
```

The masks at work, on unmodified code:

```
P2.answers | six typed evaluations in the first wait | value=<the default> reason=ERROR errorCode=PROVIDER_NOT_READY message=PROVIDER_NOT_READY
P2.answers | six typed evaluations in the retry's wait | value=<the default> reason=ERROR errorCode=PROVIDER_NOT_READY message=PROVIDER_NOT_READY
P4.breaker-defaults | evaluations during the retry | ProviderError: Provider error: Circuit breaker rejected: open for <n>ms due to delegate reported unhealthy state, resets after 30000ms
P5.warm-up-then-register | evaluations during the retry | ProviderNotReady: Provider not ready: NotReady
P5.gate-bypassed | evaluation on the breaker during the retry | threw GeneralError: Circuit breaker rejected: open for <n>ms due to delegate state poll reported unhealthy, resets after 30000ms
P6.retry-first-breaker-idle | served within 2500 ms of READY | true
```

The comparison with the control:

```
ok    provider called directly: consumers are told the same with and without the defect (5 facts)
ok    registry retry: consumers are told the same with and without the defect (8 facts)
ok    registry retry behind a breaker: consumers are told the same with and without the defect (23 facts)
ok    first start by the application, retry by the SDK: consumers are told the same with and without the defect (6 facts)
ok    retry by the application of a provider a client already holds: consumers are told the same with and without the defect (4 facts)
```

These comparisons ignore the state's name in `track`'s message, which says `(ERROR)` instead of `(NOT_READY)`.

| Level | Tried | Result |
|---|---|---|
| 0 | The five flows above | Same answers and statuses as the control |
| 0 | An order no page documents: the application runs the retry itself and registers the provider behind a breaker while it waits | The breaker opens on the `ERROR`, then closes by itself. An idle application was served 742 ms after `READY` with default settings, and 2745 ms after with a breaker that polls once and resets after 3 s (control: 0 ms) |
| 1 | Two evaluators in a tight loop during a registry retry, breaker with a 20 ms reset | Same kinds of answer; a rejection can blame the state poll instead of consecutive failures |
| 2 | Evaluation made on the breaker itself, bypassing the gate | The breaker opens on the stale `ERROR` (`P5.gate-bypassed`), so the gate is what holds this back. A client cannot reach this state |
| 3 | 40 ms delay in `decide`, so a poll meets a half-open probe | The circuit closes as soon as the provider is `READY`; the control takes 1544 ms. Here the wrong state helps |

The log also shows `P4.breaker-defaults` not being served within 1500 ms of `READY`. That happens in the control too: it is #1229, fixed by #1272 after this commit.

Confirmation questions:

1. **Did Level 0 or 1 alone trigger it?** Yes for the wrong state, at Level 0.
2. **Was a pre-condition injected?** No. Only the Level 2 and 3 probes go beyond the public API, and the verdict does not rest on them as triggers.
3. **Which consumer observes a wrong outcome?** None in a documented flow. Only `CircuitBreakerProvider.scala:474` acts on the value. In the undocumented order above, that delays recovery by up to `stateCheckInterval` (1 s by default), or up to `resetTimeout` if it polls once.
4. **Is the bad state permanent?** No. It ends with the retry, and the masks above cover it until then.

## Recommendation

Store `NOT_READY` as soon as the retry starts:

```scala
} else if (lifecycle.compareAndSet(Lifecycle.Failed, Lifecycle.Initialized)) {
  stateRef.set(ProviderState.NOT_READY)
  initLatchRef.set(new CountDownLatch(1))
  true
```

This is the control's change, and it gave the documented sequence whether the retry recovered, failed again or was shut down. Add a case to `OptimizelyLifecycleRaceSpec` that asserts `NOT_READY` while the retry waits. If `ERROR` is preferred during a retry, correct the diagram instead.

- **Side effect:** at this commit, a breaker opened by failures during the wait recovers only after `resetTimeout` (30 s by default). Today the stale `ERROR` can let the next poll close it sooner. This showed up only in the undocumented order with a busy application, and in the Level 3 race.
- **Timing:** fix it before the provider emits its own lifecycle events (#340). On `main`, the reworked breaker also announces a polled `ERROR` as an event, so the value matters more there (read, not run).

The unresolved-finding record is `confirmation/CR-D-27/issue.json`, and it passes validation. The full evidence is in `investigation.md` next to it.

**Scope note:** one text search for `getState` also printed matching lines from earlier findings and spec notes committed under `formal/specular/`, which this task says not to read. I did not open those files, and nothing above relies on them.
