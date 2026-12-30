# Cache model

`Caching.tla` is a PlusCal model of `CachingProvider` (`extras/.../CachingProvider.scala`) and its cache
(`AnswerCache.scala`), for one flag key and one context. It checks that an invalidation holds against every order of
call start, finish, clear and joiner, that a failed or `DEFAULT` answer is never kept, that calls for one key do not
overlap, and that a caller is not handed another call's failure. It is also a small model to learn from: about 90 lines
of PlusCal, with the rest of the file its translation.

```sh
../fetch-tools.sh   # the jars CI pins
java -cp tla2tools.jar pcal.trans -nocfg Caching.tla   # after editing the algorithm
java -cp tla2tools.jar tlc2.TLC -workers auto -config Caching.cfg Caching.tla
java -cp tla2tools.jar tlc2.TLC -workers auto -config Sharing.cfg Caching.tla
python3 witness.py tla2tools.jar
python3 mutants.py tla2tools.jar
```

The PlusCal algorithm is in the comment at the top of `Caching.tla`, and its translation, between `BEGIN TRANSLATION` and
`END TRANSLATION`, is checked in. After editing the algorithm, run `pcal.trans` from the pinned jar and commit both. TLC's
deadlock check stays **on**: every process ends, so a state with no step that is not the end is an error.

## Actions and the code

| Action | Code |
|:--|:--|
| `Change` | the delegate changes its configuration, then emits `PROVIDER_CONFIGURATION_CHANGED`, which queues the event |
| `IQueued` | the delegate's pool runs `onDelegateEvent` for that event, in any order |
| `IClear` | `answers.clear()`. The ghosts `clears` and `invalidatedAt` record that the clear completed |
| `CGet` | `AnswerCache.get` under its lock: a hit takes the kept answer, an absent key gets the caller's own pending entry, a pending entry is joined |
| `CEval` | `attempt(call)`: the delegate, on the calling thread |
| `CFinish` | `finish` in `run`: an answer that is not kept removes the entry, if it is still the caller's own, and the waiters are answered |
| `CAwait` | `await`: a sharing caller takes the answer, or its thread is interrupted and it gives up (`cut`) |
| `CShared` | what `cached` does with a shared answer: it returns it, or, for a failure, goes on to evaluate itself |
| `CRetryEval` | `AnswerCache.attempt(call)` in `cached`: the delegate, called directly |

`CFinish` joins the removal and `complete` into one step. No behaviour is lost: a waiter cannot proceed before
`complete`, and its wake-up is its own step (`CAwait`), which may come arbitrarily later. A kept answer's entry is
pending until `complete`, so a caller that comes in between joins it, as it would have before `CFinish` in the model.

## What it checks

`Caching.cfg`: three callers and one configuration change. Three callers are what a retry through the cache needs to be
answered by another caller's failure. `Sharing.cfg`: four callers and no change, which is what dropping someone else's
entry after a shared answer needs to make two calls overlap. `witness.py` adds two overlapping changes, with two callers.

| Property | Kind | Meaning |
|:--|:--|:--|
| `NoStaleAfterInvalidate` | invariant | A caller that started once an invalidation had completed never returns a value older than the version that invalidation covers. |
| `OnlyGoodAnswersKept` | invariant | The cache never holds a failed or `DEFAULT` answer, nor one from before the last clear. |
| `OneLookupPerKey` | invariant | No two calls made through the cache since the same clear run at once. It holds across an invalidation too. |
| `JoinersGetARun` | invariant | A caller that returns a failure ran the delegate itself. |
| deadlock | TLC's check | No caller waits forever. |

`soft` is a `DEFAULT` answer: it is shared and not kept. `fail` is an exception or an answer with an error code: it is not
kept, and a caller that shared it evaluates itself.

`witness.py` checks that the documented limits stay reachable, each with exactly the expected verdict:

| Witness | Expected |
|:--|:--|
| `InFlightNeverStale` | violated. A caller already in flight across an invalidation may return its own call's older value. This is allowed: it overlapped the invalidation |
| `NoClearedLookupFinishes` | violated. A call whose entry was cleared still finishes, so `OnlyGoodAnswersKept` is not vacuous |
| `NoWaiterGivesUp` | violated. An interrupted waiter gives up |
| `NoJoinerRetries` | violated. The retry is reachable, so `JoinersGetARun` is not vacuous |
| Two callers and two changes, with overlapping handlers | no error |

`mutants.py` puts in each bug the design excludes:

| Bug | Caught by |
|:--|:--|
| A failure is not dropped | `OnlyGoodAnswersKept` |
| A `DEFAULT` answer is not dropped | `OnlyGoodAnswersKept` |
| A cleared call's answer is written back | `OnlyGoodAnswersKept` |
| A bad answer drops another caller's entry | `OneLookupPerKey` |
| A joiner drops the key | `OneLookupPerKey`, with `Sharing.cfg` |
| An interrupted waiter drops the key | `OneLookupPerKey` |
| A joiner is not retried | `JoinersGetARun` |
| The retry goes back through the shared cache | `JoinersGetARun` |

**The retry was a real bug, found by this model.** It used to go back through the shared cache, where it could be
answered by another caller's failing call, and return that failure without having called the delegate. The retry calls
the delegate directly, and `CachingJoinedLookupSpec` has the regression test. The old behaviour stays as a mutant.

## What is outside the model

- **TTL expiry.** Time is not modelled. Only a finished, kept answer expires, so expiry only makes a later read miss.
- **Capacity eviction.** It can drop a pending entry, so that a second call for one key runs beside the first. The first
  still answers its own waiters and never puts its entry back.
- **The context fingerprint.** There is one flag key and one context.
- **An interrupted thread that is not waiting.** The delegate is called on the caller's thread and sees the flag; what it
  does with it is one of the answers `CEval` has. A sharing caller whose thread is already interrupted does not retry
  and takes a shared failure as its answer. `JoinersGetARun` is about the other callers.
- **A reentrant read.** A delegate call that reads its own key through the same cache waits for itself.
- **A delegate that emits before it applies its change.** `Change` comes first. A delegate that emits early can be read
  at its old version after the invalidation, and no cache could tell.
- **`shutdown` and direct `invalidateAll` calls.** They run the same clear as `Invalidator`.

## The replay through the code

`Generate.tla` labels each step of the model, and `../generate.py` writes random behaviours of it, which
`CachingReplaySpec` (extras) replays through the real `CachingProvider` under a schedule the test controls, comparing
the state once settled. `replay-map.md` maps each action to the code. `targets.py` writes the targeted behaviours in
`mbt-regressions/`, and `codemutants.py` requires four bugs put into the source to turn the replay red.

```sh
python3 ../generate.py . tla2tools.jar CommunityModules-deps.jar behaviours --actions pluscal:Caching.tla --depth 30
sbt -Dzof.caching.behaviours=formal/caching/behaviours,formal/caching/mbt-regressions \
  "extras/testOnly zio.openfeature.extras.CachingReplaySpec"
python3 codemutants.py formal/caching/behaviours,formal/caching/mbt-regressions
```

The community modules are needed for `generate.py` and `targets.py`. The replay cannot split a joiner's wake-up, so
`GNext` lets only the joiners in the middle of one step until it ends, and a waiter gives up only before the call it
shares has finished; every generated behaviour is still one of `Caching`. Late joiner wake-ups, TTL and eviction stay out
of reach of the replay.

## When its code changes

`code-paths` lists the code this model describes. A pull request that changes one of those files without changing this
directory states why in its description, with a line `formal/caching: unaffected because <reason>`; the `Formal model`
workflow's `model-or-reason` job checks it.
