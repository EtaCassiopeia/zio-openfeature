# MC-1

Status: REPRODUCED
Run: zof-extras-1

# MC-1: A flag read during `HoconProvider.reload()` answers GENERAL

- **Source**: MC
- **Novelty**: NEW
- **Status**: REPRODUCED (Level 0, unmodified code)
- **Severity**: Medium
- **Location**: extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala:124
- **Reproduction test**: `repro/test_bugMC-1_hocon_reload_general.sh`, which runs `repro/test_bugMC-1_hocon_reload_general.scala`

## Description

`config` is a `def` (`HoconProvider.scala:38`), so every getter reads `configRef` twice: in `present` (`:98-100`), then in the typed read (`:124`, `:134`, `:174`, and `:65` for the three number getters). If `reload()` stores a config without the flag in between (`:221`), the second read throws `ConfigException.Missing` or `Null`. `typedRead` (`:49-54`) translates neither, so the SDK reports GENERAL. The old config alone gives the value, and the new one alone gives `FLAG_NOT_FOUND`.

What callers see:
- **Typed tier:** it fails with `ProviderError` instead of the value or `FlagNotFound`.
- **`firstMatch` chain:** the lookup ends at the HOCON provider. `booleanOrDefault` then serves `false` for a flag that is `true` under both configs.
- **`CircuitBreakerProvider`:** with `failureThreshold = 1` the circuit opens and rejects every flag for 30 s. **At the default of 5 it never opened in 12,000 reloads**, so this part of the finding only holds for low thresholds.

Without a chain, the total tier serves the default either way, and only its error code is wrong.

The window is small, about 0.8 µs per evaluation. A flag read 1,000 times a second would be hit in roughly 1 of 1,250 reloads that remove it.

## Trigger scenario

1. `application.conf` has `new-checkout = true`, and the application is reading it.
2. An operator removes the flag or sets it to `null`, and the application calls `reload()`.
3. An evaluation has already found the flag in the old config (`EvalPresent`, state 5).
4. `reload()` installs the new config (`Install`, state 11).
5. The evaluation reads the flag from the new config and ends in GENERAL (`EvalRead`, state 12).

## Developer intent

- **Docs:** "An absent key is `FLAG_NOT_FOUND`, so a provider chain moves on" (`docs/extras.md:64`).
- **Code comment:** `typedRead` exists so callers don't get "a GENERAL error wrapping a ConfigException" (`:47-48`).
- **Precedent:** #643 had the same consequence from another cause (invalid path keys) and was fixed as a defect.
- **Tests:** none reads a flag during a reload, and none asserts today's behaviour.
- **Prior reports:** I found none in open or closed issues and PRs. Upstream `main` still has the identical file, and no open PR touches it.
- **#1085:** this run's own task issue names the suspicion in its triage comment. It also says "Nothing is broken" and asks for a separate issue per reproduced finding, so I count it as a hypothesis, not a report.

## Reproduction result

**PASS: the bug triggered at Level 0**, so I did not escalate. The spec asserts the documented contract, so red tests are the bug. It uses only the public API, with no sleeps, latches or source changes.

Command: `bash repro/test_bugMC-1_hocon_reload_general.sh`. Excerpt, with temp paths shortened:

```
source:    f5621196ce3d0a6a8e4ec08432adf559a6006c52, main code unmodified
[the provider itself, null] 24515 evaluations on 3 fibers and 232 reloads, 116 of which took the flags out, in 0.3 s
  new-checkout: FLAG_NOT_FOUND 2167 times, value 1915 times, ConfigException$Null 4 times
    first: application.conf: 3: Configuration key 'new-checkout' is set to null but expected BOOLEAN, thrown through getBooleanEvaluation$$anonfun$1(HoconProvider.scala:124) <- typedRead(HoconProvider.scala:50) <- getBooleanEvaluation(HoconProvider.scala:124)
[typed tier, null] 24064 evaluations on 3 fibers and 3592 reloads, 1796 of which took the flags out, in 1.6 s
  new-checkout: value 2012 times, FlagNotFound 1990 times, General 9 times
  42 of 42 wrong answers overlapped such a reload()
[typed tier, absent] 3908 evaluations on 3 fibers and 672 reloads, 336 of which took the flags out, in 0.2 s
  new-checkout: value 328 times, FlagNotFound 322 times, General 2 times
    first: ProviderError(zio.openfeature.internal.ProviderReportedError: application.conf: 1: No configuration setting found for key 'new-checkout')
[firstMatch chain] 9747 evaluations on 3 fibers and 1480 reloads, 740 of which took the flags out, in 0.5 s
  new-checkout: on 9737 times, OFF 10 times
[circuit breaker, failureThreshold = 1] 178 evaluations on 3 fibers and 88 reloads, 44 of which took the flags out, in 0.0 s
  after the last reload, `steady`: the provider itself answers true, the breaker Left(ProviderError(zio.openfeature.internal.ProviderReportedError: Circuit breaker rejected: open for 4ms due to consecutive failures, resets after 30000ms))
0 tests passed. 5 tests failed.
BUG MC-1 REPRODUCED at Level 0
```

- **Expected:** only the value or `FlagNotFound`, and the chain always `on`.
- **Coverage:** all six getters fail, for both `null` and absent flags.
- **Reliability:** 20 of 20 repeat runs were red, and all five tests are also red on Scala 2.13.
- **Same bug as the counterexample:** line 124 is reached only after `hasPath` returned true, and every wrong answer overlapped a `reload()` that removed the flag.
- **Control:** with one read per evaluation, the same tests gave 0 wrong answers in 5.8 million evaluations and 30,000 reloads.

**Checklist**
1. Level 0 or 1 alone? **Yes**, Level 0.
2. Injected state? None.
3. Who observes it? The caller of `boolean` (`Evaluator.scala:512-516`), the caller of `booleanOrDefault` behind a chain (`FeatureFlags.scala:165-171`), and `CircuitBreakerProvider.scala:399-404`.
4. Permanent or masked? The wrong answer is final for that evaluation, because nothing retries it. The provider itself recovers, and the next evaluation is correct. An opened circuit outlasts the reload.

## Recommendation

Read `configRef` once per evaluation and pass that `Config` to both `present` and the typed read. `confirmation/MC-1/fix-check.patch` does this; it is not applied to the worktree. With it, all five tests pass, as do `HoconProviderSpec`, `HoconDifferentialSpec` and `AbsentKeyChainSpec`.

Mapping `Missing` to `FLAG_NOT_FOUND` in `typedRead` would only hide this symptom, because an evaluation could still mix two configs. The spec can go into `extras/src/test` as the regression test.

The evidence record, logs and a validated `issue.json` are in `confirmation/MC-1/`.
