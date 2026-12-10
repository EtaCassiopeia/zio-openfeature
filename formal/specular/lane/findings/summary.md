# Specular Summary

## Result

- Run status: **Complete**

Phase 4 closed all 14 entries: 10 reproduced defects, all new; no masked or environment-limited findings; 3 false positives; and 1 dropped entry. Eight of the defects occur where provider events cross a lifecycle step (a swap, a failed swap's rollback, a swap back, re-installing a wrapper, or the switch away from a fallback); the other two are ordering races inside the circuit-breaker wrapper. Each leaves the client's reported status, its event handlers or its flag evaluations out of step with the provider's actual state, and the wrong state persists after the race that caused it. Three can leave the client failing every evaluation, and in the circuit-breaker cases the client reports Ready while every evaluation is rejected.

## Findings

- **MC-1 — A lane event written before the SDK's init check makes the SDK skip `initialize()`, and the attempt never settles** — Status: `REPRODUCED`. Impact: A provider event arriving just after a provider is bound can make the SDK skip that provider's initialization and shut down the one it replaced, leaving the client either reporting Ready while every evaluation fails or, after a later failed swap, without the provider it was serving, with re-installation of the affected providers refused for good. Evidence: The rollback path triggered through the public API alone in a small share of runs (3 of 150, then 6 of 400); the swap path needed controlled thread timing and then reproduced on every run, while a control with the same timing and no event behaved correctly.
- **MC-2 — A `CachingProvider` or `CircuitBreakerProvider` installed again after its one-shot shutdown drops every delegate event** — Status: `REPRODUCED`. Impact: Re-installing the same caching or circuit-breaker wrapper after it was shut down is accepted, but none of the wrapped provider's events get through afterwards, so the status stays Ready while the provider reports errors, error and configuration-change handlers never run, and the provider is shut down only once after two initializations. Evidence: Exercised through the public API alone, both for a swap back and for a rebuilt client; controls using a fresh wrapper delivered the same events within a few milliseconds, while the reused wrapper delivered nothing within 5 seconds.
- **MC-3 — A FATAL handler admitted before a swap applies after it, so the healthy new provider goes Fatal** — Status: `REPRODUCED`. Impact: A fatal error reported by the outgoing provider can be applied after a swap, or a failed swap's rollback, has completed, so the client becomes Fatal and fails every evaluation for a healthy provider until the application installs a provider again. Evidence: Required controlled timing (one event-handler thread paused across the swap) and then reproduced every time; 3,000 uncontrolled rounds produced no hit, and control runs with the same kind of pause stayed Ready.
- **MC-4 — An event an old cycle's callback enqueues after a swap back lands on the new registration** — Status: `REPRODUCED`. Impact: After swapping back to a provider, an error it reported during its previous installation can land on the new installation, so a healthy provider's status turns to Error and stays there, readiness waits return Error, and error handlers receive the stale error. Evidence: Required controlled timing (the provider's event thread held between two steps) on top of public API calls; 40 uncontrolled runs produced no hit, and a control that released the hold earlier stayed Ready.
- **MC-5 — The post-swap reconcile applies a stale slot read over a newer event** — Status: `REPRODUCED`. Impact: At the end of a successful, timed-out or rolled-back swap, the client can overwrite a newer provider state with an older one, so its status and readiness check report Error for a ready provider or Ready for a failed one until the provider's next event. Evidence: Required controlled timing with the library's own test hooks and then reproduced in every case; thousands of uncontrolled swaps, including runs under CPU contention, produced no hit.
- **MC-6 — `fromAcquireAsync`'s switch keeps the fallback's STALE or ERROR in the slot for the healthy stack** — Status: `REPRODUCED`. Impact: If the fallback reported a stale, error or fatal state before the real provider took over, the client keeps reporting that state for the healthy provider, the real provider's own later ready report does not clear it, and after a fatal report every evaluation fails. Evidence: Exercised through the public factory alone, on JDK 17 and JDK 21; one exact ordering additionally paused an event-handler thread, and controls with a quiet fallback, and with an ordinary provider swap, ended Ready.
- **MC-7 — A fallback event that passed the identity check before `switchTo` is applied after the stack's events** — Status: `REPRODUCED`. Impact: An error from the fallback that was in flight at the switch can be applied after the real provider's events and published under the real provider's name, leaving the client reporting Error while the real provider is ready and serving, even after it reports ready again. Evidence: The full reordering required controlled timing (the fallback's event thread held at one point); without any timing help, fallback errors still reached error handlers under the real provider's name in 139 of 140 runs.
- **MC-8 — `CircuitBreakerProvider` enqueues the delegate's READY and its own STALE out of decision order** — Status: `REPRODUCED`. Impact: When the wrapped provider recovers just as a failing call opens the circuit, the client can report Ready while the circuit breaker rejects every evaluation, until the breaker's reset timeout passes, or indefinitely if it is configured never to reset. Evidence: Required controlled timing (the wrapper's event queue briefly held) and then reproduced in every round; 4,000 uncontrolled rounds produced no hit.
- **CR-7 — Across a rollback's bindReclaiming, a lane emission of the restored provider is written to a manager no slot holds, or lands after its re-init and leaves a stale ERROR over the READY** — Status: `REPRODUCED`. Impact: After a failed swap rolls back, an error the restored provider reported before it was re-initialized can be applied afterwards, so the client reports Error for a healthy provider until that provider reports again. Evidence: Exercised through public calls, with the test controlling only its own provider's initialization, and triggered in 3 of 3 runs by a burst of provider events; only the stale-error effect in the title was confirmed as a defect, and the other effect was found harmless.
- **CR-gap-3 — Two emissions a delegate issues back to back without awaiting can reach the wrapper, and the slot, in either order** — Status: `REPRODUCED`. Impact: The circuit-breaker wrapper can end with its breaker open while the client reports Ready, so status-based readiness checks pass while every evaluation is rejected, until the breaker's reset timeout passes or, if it never resets, until the provider next reports ready. Evidence: Exercised through the public API alone (one variant only advanced the breaker's clock), in a handful of rounds out of 16,000 to 20,000 per run; the out-of-order arrival named in the title is documented SDK behaviour, and the confirmed defect is the breaker's disagreement with the reported status.
- Other dispositions: 4.

## Validation limits

- All runs used one source revision with the main code unmodified, OpenFeature Java SDK 1.23.0 and JDK 21, with some runs repeated on JDK 17.
- MC-3, MC-4, MC-5 and MC-8, the full reordering in MC-7 and the swap path of MC-1 were triggered only with controlled thread timing; uncontrolled runs of the same scenarios produced no hits.
- Some of the wrong states clear on their own: MC-5's and CR-7's when the provider next reports, MC-8's and CR-gap-3's once the circuit breaker's reset timeout passes, and one ordering of MC-4 when the provider's own ready report overwrites it.
- Not exercised: whether MC-1's refusals also reach other clients sharing the same provider object; CR-7 with a queued stale or fatal report instead of an error; and MC-8's reverse case beyond the SDK's own state, which was checked in a single round.
- MC-8's tests through the client used the plain circuit-breaker constructor, because the scoped constructor left an in-flight call stuck inside the test runtime; that was not investigated.


## Run coverage

- Source analysis was skipped.
- Independent reviews were not run.

## Run details

| Item | Value |
|---|---|
| Target | zio-openfeature |
| Original source commit | ed72250172eaf39ba68344381ce51807a8594f02 |
| Current attempt source commit | ed72250172eaf39ba68344381ce51807a8594f02 |

## Detailed reports

- [Confirmation reports](confirmation/), one per finding
- [Severity report](bug-severity.md)

## Resource usage

| Phase | Runtime |
|---|---:|
| Phase 1 | - |
| Phase 2 | 1h 44m |
| Phase 2.5 | 1h 34m |
| Phase 3 | 1h 7m |
| Phase 4a | 4h 11m |
| Phase 4b | 15m 43s |
| **Total (incomplete)** | 8h 53m |

- Configured maximum parallelism: 2
- Configured TLC limits: 12G memory; unbounded (report only) workers
