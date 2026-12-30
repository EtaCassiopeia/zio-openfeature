# MC-2

Status: REPRODUCED
Run: zof-caching-1

- **Source**: MC
- **Novelty**: NEW
- **Severity**: Medium
- **Location**: extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala:317 (same removal at :312 and :329)

## Description

`CachingProvider.cached` removes the cache entry after an answer it must not keep: `DEFAULT`, an error code, or a thrown failure. Every caller that saw the answer does this, not only the one whose lookup produced it. zio-cache's `invalidate` removes whatever the key holds at that moment, including a pending lookup.

A caller that joined a lookup is resumed later on a ZIO executor. By then another caller may have started the next lookup, and the late removal deletes that one's entry. This has two effects:

- **Overlapping calls:** the next read calls the provider beside the call already in flight, where the docs promise one shared call.
- **Reads that go back:** if the flag changed between the two calls, the older answer can overwrite the newer one in the cache.

## Trigger scenario

1. A reads a flag and its provider call is in flight. B reads the same flag and joins that lookup.
2. The call answers `DEFAULT`, an error code, or throws. A removes the entry and returns.
3. C reads the flag, misses, and starts the next lookup.
4. B resumes and removes the entry, which is now C's.
5. D reads the flag, finds no entry, and calls the provider beside C's call. This is the `SingleFlight` violation.
6. If the flag changed after C's call read it, D caches the new value and C's lookup then writes the old one over it. This is the `CachedReadsNeverGoBack` violation.

No invalidation, expiry, eviction, interrupt or shutdown is involved. The steps match the counterexample states, with one difference: in the log the second caller hits the stored result, while here B joins the lookup.

## Developer intent

- **Promised in the class doc:** `CachingProvider.scala:109-110` says that if N fibers evaluate the same flag simultaneously, the provider "is called exactly once". Lines 143-146 say callers of an absent flag "all await the single in-flight evaluation".
- **Promised in the user docs:** `docs/extras.md:109` says "concurrent callers for the same entry share one provider call, even with different defaults".
- **The one written exception:** a caller that shared a *failed* call evaluates once more itself. That is not what is counted here, because with the fix the 500 load also stays at one request at a time.
- **Not an accepted limit:** I found no comment, commit or test that accepts the extra calls. The triage comment on #449 rejects another design because "the `invalidate` can delete a concurrent newer entry".
- **Prior reports:** none of the 545 issues and 657 pull requests (open, closed and merged, up to #1202), the git history or the changelog describes this. The nearest are #449/#483, #586/#611 and #722/#769, which are different defects. Upstream `main` (af72b28) has the same file, and no open pull request touches the caching files.

## Reproduction result

Reproduced at level 0 (public API, ordinary load) and, deterministically, at level 1 (timing control only). The main code is unchanged at `85046bc`.

Command: `bash .specular-output/repro/test_bugMC-2_run.sh` (about 50 s, exit 0 means reproduced). It runs two specs through the project's own build. They assert the documented behaviour, so they fail on this code.

**Level 0** runs `FeatureFlags` → SDK → `CachingProvider` with default config → the library's OFREP provider → HTTP → a flag server that takes 20 ms per request. Each load is 2000 reads/s of one flag for 3 s.

```
  200 STATIC (control)            5910 reads ->    1 requests to the flag server (one at a time: at most 150), at most  1 at once,    0 sent while another was in flight
  404 FLAG_NOT_FOUND              6006 reads ->  185 requests to the flag server (one at a time: at most 150), at most  5 at once,   95 sent while another was in flight
  200 with reason DEFAULT         6016 reads ->  189 requests to the flag server (one at a time: at most 150), at most  4 at once,  103 sent while another was in flight
  500                             6128 reads ->  179 requests to the flag server (one at a time: at most 150), at most  3 at once,   94 sent while another was in flight
  120 rollouts: in 19, a read got the old value from the cache after the new one had been served; 3 s later 7 of those still answer the old one (false, Cached) while the server holds true
1 tests passed. 4 tests failed. 0 tests ignored.
```

**Level 1** replays the counterexample. The only control is a busy ZIO worker, so B resumes late:

```
  [DEFAULT] A misses and calls the provider (call 1); B joins A's lookup
  [DEFAULT] call 1 ends; A returns false/DEFAULT and has removed its entry: entry absent
  [DEFAULT] C misses and calls the provider (call 2), which reads the flag as false: entry held
  [DEFAULT] B resumes and returns false/CACHED
  [DEFAULT] C's call 2 is still in flight, but its pending entry is now: entry absent
  [DEFAULT] the flag is changed to true at the provider
  [DEFAULT] D calls the provider (call 3) beside C's: 2 calls of one key in flight
  [DEFAULT] call 3 ends; D returns true/STATIC
  [DEFAULT] E returns true/CACHED
  [DEFAULT] C's call 2 ends; C returns false/STATIC
  [DEFAULT] F returns false/CACHED; for the next second every read returns false/CACHED, while the provider holds true
  ...
  [after one late removal] provider calls in flight after each of the next ten reads: 2 2 2 2 2 2 2 2 2 2
3 tests passed. 4 tests failed. 0 tests ignored.
```

The error-code and exception cases fail the same way. The three controls, where B resumes on time, pass: `D made no call of its own: it shares C's`.

**With the fix below, the same specs pass** (7 of 7 and 5 of 5):

| Load | Unmodified, 4 runs: requests, most at once | Fixed, 2 runs: requests, most at once |
|---|---|---|
| STATIC (control) | 1, 1 | 1, 1 |
| 404 | 156–226, 3–5 | 120, 1 |
| 200 `DEFAULT` | 133–189, 3–5 | 113–117, 1 |
| 500 | 136–271, 2–7 | 119–122, 1 |
| Rollouts where a read went back | 19–33 of 120 | 0 of 120 |

### Checklist

1. **Did level 0 or level 1 alone trigger it?** Yes, level 0 alone. Level 1 makes it deterministic.
2. **Injected state or source patch?** None used.
3. **Who observes the wrong outcome?**
   - The flag server gets overlapping requests for one flag, through `CachingProvider.scala:349` and `ofrep/src/main/scala/zio/openfeature/ofrep/OFREPFeatureProvider.scala:64`.
   - The application gets `false` with reason `Cached` after `true` had been served, through `FeatureFlags.booleanDetails` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:41`).
4. **Is it permanent, or masked later?** Nothing masks it.
   - In the replay, one late removal kept two calls in flight after each of the next ten reads.
   - The old value is an ordinary entry, served until `ttl` (5 minutes by default) or an invalidation. In 4 to 10 of the rollouts that went back it was still served 3 s later; in the others the new value had returned.
   - A provider that emits `PROVIDER_CONFIGURATION_CHANGED` clears the old value but not the overlapping calls. A plain provider such as OFREP never emits it.

### Limits

- **Who is affected:** the effect grows with the number of callers sharing one entry. In-process, `FeatureFlags` made up to 3 calls at once at 200 reads/s and up to 15 at 4000 reads/s. Entries that only one user reads are rarely affected.
- **The finding's 711–797 calls for 8 callers:** this holds for 8 threads calling the wrapper directly (219–862 here). Eight fibers going through `FeatureFlags` made 120–126 calls, one at a time.
- **Staleness:** serving an old value for up to `ttl` is documented for plain providers. What is new is seeing the new value and then the old one again.

## Recommendation

Let only the caller whose lookup ran remove the entry. `ran` already records that.

```diff
-        .onError(_ => cache.invalidate(ck))
+        .onError(_ => ZIO.when(ran.get())(cache.invalidate(ck)))
...
-        .tap(r => ZIO.when(r.getErrorCode != null || r.getReason == DefaultReason)(cache.invalidate(ck)))
+        .tap(r =>
+          ZIO.when(ran.get() && (r.getErrorCode != null || r.getReason == DefaultReason))(cache.invalidate(ck))
+        )
...
-        val _ = run(cache.invalidate(ck))
         Exit.attempt(ck.evaluate())
```

- **All three sites need it.** Leaving either :312 or :329 as it is still fails the exception case.
- **Checked:** the 77 tests in six existing caching specs pass with the fix.
- **Not run on the fix:** `CachingReplaySpec`, `codemutants.py` and the model checker.
- **Tests:** move the late-removal cases into `CachingJoinedLookupSpec`.
- **Model:** `formal/caching` covers this file. Make the removals in `CTail` and `CRetry` owner-only, and add an invariant that one key has one lookup in flight.
- **Remaining gap, from reading zio-cache and not tested:** the owner still writes and removes by key. If its pending entry is evicted from a full cache, the same overlap could start.

`issue.json` passes validation. The output, repeat runs, measurements and full diff are in `confirmation/MC-2/evidence/`. No tracked file in the worktree changed, and nothing was committed or posted.
