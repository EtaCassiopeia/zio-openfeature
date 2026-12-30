# Circuit breaker model

`CircuitBreaker.tla` is a PlusCal model of `CircuitBreaker`
(`extras/src/main/scala/zio/openfeature/extras/CircuitBreaker.scala`), the lock-free state machine behind
`CircuitBreakerProvider`. One `AtomicReference` holds the circuit, the failure count and the epoch. Every operation is a
read followed by a `compareAndSet` that may fail and decide again, and the model splits each one at that point, so that
other threads interleave between the two.

```sh
../fetch-tools.sh   # the jars CI pins
java -cp tla2tools.jar pcal.trans -nocfg CircuitBreaker.tla   # after editing the algorithm
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config CircuitBreaker.cfg CircuitBreaker.tla
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config Signals.cfg CircuitBreaker.tla
java -cp tla2tools.jar tlc2.TLC -workers auto -deadlock -config Liveness.cfg CircuitBreaker.tla
python3 witness.py tla2tools.jar
python3 mutants.py tla2tools.jar
```

The PlusCal algorithm is in the comment in `CircuitBreaker.tla`, and its translation, between `BEGIN TRANSLATION` and
`END TRANSLATION`, is checked in. After editing the algorithm, run `pcal.trans` from the pinned jar and commit both: CI
re-translates and fails on any difference, and other versions translate differently.

TLC runs with `-deadlock`: the budgets end, and every caller then waits at `CArrive`. No step of the breaker itself
blocks.

## Actions and the code

`replay-map.md` maps each model action to the code it stands for, by name, and says what the replay calls at each step.
`CircuitBreakerReplaySpec` replays the model's behaviours through the real class, so the map is checked rather than
trusted.

Why the abstraction of time is safe:

- **CAS equality.** `sinceNanos` and `probeStartNanos` are not in `st`, but they only change together with the epoch, so
  equality over `st` decides each `compareAndSet` as equality over the real state does.
- **The deadlines.** A flag may flip at any moment, which covers every real schedule. An open-to-open step keeps
  `sinceNanos`, so it keeps `resetElapsed`. Any other transition clears both flags.
- **The clock read.** The code reads the clock just after the state, and the model reads both at once. It makes no
  difference: if the state moved in between, the `compareAndSet` fails and the decision is thrown away.

The ghosts are `generation`, the transitions so far, `probesInFlight`, `staleOutcomesApplied` and `staleAllowed`.
`generation` counts independently of the epoch, so a bug in the epoch cannot hide from a property that rests on it.

## What it checks

| Property | Kind | Meaning |
|:--|:--|:--|
| `AtMostOneProbe` | invariant | At most one probe occupies the half-open slot, counting a dead one, and the slot is occupied exactly while the circuit says `probing`. **The takeover rule:** a grant on an occupied slot is legal only once the occupant's `probeTimeout` has passed, and it replaces the occupant. The occupant may still be running, but its permit is of an earlier epoch, so at most one running probe's outcome can count |
| `StaleOutcomeIgnored` | invariant | An outcome whose permit is from an earlier state changes nothing (`staleOutcomesApplied = 0`) |
| `StaleFlag` | invariant | An open circuit is stale exactly when a stale trip opened it and no worse trip has landed since. A stale trip never raises the flag on a circuit that is already open |
| `ReasonRespected` | action property | The code's rules, a `restart` apart. `Open(Failures)` never closes. `Open(External)` closes only through an event READY, never a polled one. A step to half-open from open is either a probe after `resetTimeout`, or `transitionToHalfOpen`, and the latter never from `Failures`. An open circuit's reason changes only from `Polled` to `External` |
| `InterruptTeachesNothing` | action property | Recording a call its caller interrupted only clears `probing` under a current permit, and changes nothing under a stale one |
| `RestartCloses` | action property | A `restart` leaves the circuit closed with no failures, whatever it found. That it starts a new epoch is `StaleOutcomeIgnored`'s: an outcome admitted before it changes nothing |
| `SlotFreed` | under fairness | `Probing ~> ~Probing`: a dead probe cannot pin the breaker |

The three configurations share the model:

| Config | Callers, signals | Thresholds | Budgets (calls, deaths, signals) | Purpose |
|:--|:--|:--|:--|:--|
| `CircuitBreaker.cfg` | 2, 1 | failure 2, half-open 2 | 5, 1, 1 | Opening by count and recovering through two probes |
| `Signals.cfg` | 2, 2 | failure 1, half-open 2 | 2, 1, 2 | Two signals racing, for the rules that take two trips |
| `Liveness.cfg` | 2, 1 | failure 1, half-open 2 | 2, 2, 1 | `SlotFreed`: a probe that takes over a dead probe's slot can die in turn |

**`SlotFreed` and the budgets.** A slot only frees when a caller arrives, and the budgets end. So a caller may always arrive
at a slot held by no running call (`Wedged`), whatever the budget says. The budget cannot then be what pins the slot,
and the state space stays finite, because each such arrival follows a death. The property is therefore stated for
finitely many deaths: if every probe died forever, each takeover would leave `probing` set, and no finite model could
tell that apart from a pinned slot.

`witness.py` asks TLC for each race the properties rest on, stated as if it could not happen, and requires exactly that
statement violated. A race that became unreachable would leave its property holding vacuously.

| Race | Statement required violated |
|:--|:--|
| A CAS loses to another thread | `LostCasNeverHappens` |
| An outcome arrives after its permit has passed | `OutcomesAreNeverLate` |
| A probe dies holding the slot | `SlotNeverWedges` |
| A probe's caller is interrupted | `NoProbeIsInterrupted` |
| A reset meets a circuit that failures opened | `ResetNeverMeetsFailures` |
| A caller takes over an occupied slot | `NoTakeover` |
| Probes close the circuit | `ProbesNeverClose` |
| A restart meets a circuit that failures opened | `RestartNeverMeetsFailures` |
| A restart meets a running probe | `RestartNeverMeetsProbe` |
| A stale event takes over a stale poll (`Signals.cfg`) | `PollNeverHandsOverStale` |

`mutants.py` puts in each bug the design excludes:

| Bug | Caught by | Config |
|:--|:--|:--|
| A transition does not bump the epoch | `StaleOutcomeIgnored` | `CircuitBreaker.cfg` |
| An outcome is applied whatever its permit | `StaleOutcomeIgnored` | `CircuitBreaker.cfg` |
| An outcome overwrites without a CAS | `StaleOutcomeIgnored` | `CircuitBreaker.cfg` |
| `acquire` grants a second probe while probing | `AtMostOneProbe` | `CircuitBreaker.cfg` |
| `acquire` takes the slot without a CAS | `AtMostOneProbe` | `CircuitBreaker.cfg` |
| No `probeTimeout` takeover | `SlotFreed` | `Liveness.cfg` |
| An interrupted call resets the failure count | `InterruptTeachesNothing` | `CircuitBreaker.cfg` |
| An interrupted probe opens the circuit | `InterruptTeachesNothing` | `CircuitBreaker.cfg` |
| An interrupted probe keeps the slot | `InterruptTeachesNothing` | `CircuitBreaker.cfg` |
| `resetIf` resets a circuit that failures opened | `ReasonRespected` | `CircuitBreaker.cfg` |
| A polled READY closes an event trip | `ReasonRespected` | `Signals.cfg` |
| `transitionToHalfOpen` moves a circuit that failures opened | `ReasonRespected` | `CircuitBreaker.cfg` |
| A worse trip does not clear stale | `StaleFlag` | `Signals.cfg` |
| The event takeover keeps stale if either was stale | `StaleFlag` | `Signals.cfg` |
| `restart` leaves a circuit that failures opened | `RestartCloses` | `CircuitBreaker.cfg` |
| `restart` keeps the epoch | `StaleOutcomeIgnored` | `CircuitBreaker.cfg` |

`recordReachable` not freeing the slot is deliberately not in that list. Under that bug each reachable probe leaves the
slot wedged, the next caller takes it over and the epoch grows forever, so the state space is infinite and TLC does not
terminate.

## What is outside the model

- **Real time.** The model only knows whether a deadline has passed. How long `resetTimeout` and `probeTimeout` are, and
  the clock itself, are not modelled. `SlotFreed` needs a finite `probeTimeout`. `CircuitBreakerProviderConfig` derives it
  as `evaluationTimeout` plus a margin, so `evaluationTimeout = Duration.Infinity` makes it infinite, and that mode behaves
  as the "no `probeTimeout` takeover" mutant does: a probe that never returns holds the slot. That is a documented limit of
  the config, not a gap in the model: see `evaluationTimeout` in `CircuitBreakerProviderConfig`'s ScalaDoc.
- **The provider wrapper.** `CircuitBreakerProvider`'s event plumbing, its evaluation timeout and its error
  classification are not modelled. Signals arrive in any order, at any time. An outcome is a success, a reachable answer, a
  failure or an interrupted call, or there is none because the caller died. When the wrapper restarts the circuit, and when it
  trips it again right after, is not modelled either: a restart is one more signal.
- **The permit-less API.** `recordSuccess()`, `recordReachable()` and `recordFailure()` without a permit apply to whatever
  the current state is, by contract. Only direct use of the engine reaches them, so the model records with permits.
- **The returned booleans.** `didClose` and `didOpen` drive the wrapper's emissions, and are not modelled.
- **Long overflow.** Epochs and failure counts are unbounded in the model's types, and only reach the budgets.

## Replay against the code

The model's behaviours are replayed through the real class: `Generate.tla` labels each step of a random walk, TLC writes
the walks, and `CircuitBreakerReplaySpec` drives `CircuitBreaker` with the call each step stands for and compares the
state after every step. `replay-map.md` is the map. `formal/generate.py` generates the walks, then the spec replays
them:

```sh
python3 ../generate.py . tla2tools.jar CommunityModules-deps.jar /tmp/breaker-behaviours \
    --actions pluscal:CircuitBreaker.tla --num 2000 --depth 40 --seed 7
# from the repository root:
sbt "-Dzof.breaker.behaviours=/tmp/breaker-behaviours,formal/circuitbreaker/mbt-regressions" \
    "extras/testOnly zio.openfeature.extras.CircuitBreakerReplaySpec"
```

`fetch-tools.sh` downloads both jars. Without
`zof.breaker.behaviours` (or `ZOF_BREAKER_BEHAVIOURS`) the spec is ignored, unless `ZOF_BREAKER_BEHAVIOURS_REQUIRED` is
set, when it fails.

`mbt-regressions/` holds the shortest behaviours that reach each case a random walk reaches only by luck (the probes
that close the circuit, a takeover, a reset that meets `Open(Failures)`, an interrupted call, a restart of
`Open(Failures)`, an outcome a restart made late), written by `targets.py`, plus any behaviour that once failed the
replay. They are replayed on every run.

**What stays out of reach.**

- The CAS retry loops: the replay sends no input at a lost `compareAndSet`, since the code retries inside the call.
  `CircuitBreakerLincheckSpec` checks that the class is linearizable, and the replay assumes it.
- The permit-less API (`recordSuccess()` and the like), which the model does not have.
- `CircuitBreakerProvider`'s evaluation timeout, error classification and event plumbing.

## When its code changes

`code-paths` lists the code this model describes. A pull request that changes one of those files without changing this
directory states why in its description, with a line `formal/circuitbreaker: unaffected because <reason>`; the `Formal
model` workflow's `model-or-reason` job checks it.
