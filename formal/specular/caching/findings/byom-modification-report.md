# BYOM Modification Report: zio-openfeature

**Nothing supplied was modified.** All 22 files of `formal/caching` are byte-identical (SHA-256) to their mirror in `byom/formal/caching/`, and so are the 8 that were also copied to `spec/`. The supplied folder still matches commit 85046bc, which is also the commit of the target source.

Paths are relative to `.specular-output/`.

## Supplied assets reused without modification

| Supplied | Copied to | Use in this run |
|---|---|---|
| `Caching.tla`, `Caching.cfg` | `spec/` and the mirror | Model-checked as supplied: `modeling-brief.md` records no error and 747,310 distinct states. `spec/RefinesCaching.tla` uses the module as its reference |
| `witness.py`, `mutants.py`, `cachingcheck.py` | `spec/` and the mirror | Both check scripts were run: the brief records 6 of 6 for each. The new `spec/basecheck.py` imports `edit` from `cachingcheck.py` |
| `Generate.tla`, `Generate.cfg.in`, `targets.py` | `spec/` and the mirror | Copied, not run |
| `README.md`, `replay-map.md`, `code-paths`, `codemutants.py`, `mbt-regressions/` (10 files) | the mirror only | Kept for reference, not run |

`formal/generate.py` lies outside the supplied folder. It was copied unchanged to `byom/formal/generate.py`, where the README's replay command (`../generate.py`) finds it from the mirror. That path does not resolve from `spec/`.

## Supplied assets modified

None.

Three statements in the supplied `README.md` did not hold up in this run. They were left as they are; `modeling-brief-environment.md`, Section 6 has the details.

- Lines 111-113, "Nothing interrupts the fiber `runtime.unsafe.run` starts here": a waiting caller's fiber is interrupted, which is what MC-1 is about.
- Line 108, eviction "only removes entries": it can remove the entry of a lookup that is still running. A second lookup then runs beside it, and the older answer can win.
- Line 62, a stranded write stays "until TTL or eviction drops it": the ttl does not drop it, only an eviction or the next invalidation does.

## Verification assets added by Specular

| Added | Why |
|---|---|
| `spec/base.tla`, `spec/base.cfg` | `Caching.tla` has no expiry, eviction, `shutdown()`, direct `invalidateAll`, `initialize()` or event re-emission, which this run was asked to cover. `base.tla` is a separate module that repeats the supplied caller and invalidation steps and adds these |
| `spec/RefinesCaching.tla`, `spec/RefinesCaching.cfg` | Tie the new model to the supplied one: with its additions switched off, every behaviour of `base.tla` is a behaviour of `Caching.tla` |
| `spec/MC.tla`, `spec/MC.cfg`, 21 `spec/MC_hunt_*.cfg` | Model checking with a bound on each fault: one group of configs per scenario, and one that combines them |
| `spec/Trace.tla`, `spec/Trace.cfg`, `spec/instrumentation-spec.md`, `spec/trace-fixtures/` | No trace validation was supplied. The fixtures are 10 recordings to accept and 11 to reject |
| `harness/`, 31 recordings in `traces/` | No recorded traces were supplied. The recorder works from the test side, so main code is not instrumented |
| `spec/basecheck.py` | Does for `base.tla` what `witness.py` and `mutants.py` do for `Caching.tla`, and also checks candidate fixes on the model |
| `spec/experiments/` | Measurements on the real code, which the defect ledger and the notes on zio-cache cite |
| `repro/`, `confirmation/`, `spec/finding-confirmation/`, `spec/persistent-findings/` | Tests and evidence for the 12 entries of `confirmed-bugs.md`. The target source tree is unchanged |
| `modeling-brief*.md`, `defect-ledger.json`, `spec/brief-coverage.md`, `spec/changelog.md`, `spec/bug-report.md`, `spec/findings.json`, `spec/candidates.json` | Records of the analysis, the coverage and the candidate findings |

## Relationships that could not be determined reliably

- **How completely `base.tla` covers `Caching.tla`.** The refinement check goes one way, for three evaluations and one change, and covers safety only. It does not show that `base.tla` still allows everything `Caching.tla` does. That the steps match one for one rests on reading both.
- **`NoStaleAfterInvalidate` is not the same claim in both models.** In `base.tla` an evaluation is also held to the config events that handlers have already been given, so the claim is stronger there. `NoCachedFailure` and `JoinersGetARun` keep their meaning.
- **The supplied replay and the new traces are not linked.** The replay drives the code with walks of `Caching.tla`; the traces are recorded from the code and checked against `base.tla`. The replay was neither rerun nor extended to the new steps, and nothing maps `mbt-regressions/` to `traces/`.
- **CR-4 and CR-6 have no counterpart in either model.** `spec/candidates.json` ties them to ledger rows D-5 and D-4, but the defect reproduced under both is a different one: a `shutdown()` on an interrupted thread never reaches the provider. Neither the ledger nor `base.tla`, whose only interrupt is a waiting caller's, has it.
- **The same IDs mean different things.** `MC-1` to `MC-10` in `modeling-brief.md`, Section 6.1, are questions for the model. `MC-1` to `MC-4` in `confirmed-bugs.md` are findings, for ledger rows D-1, D-2, D-3 and D-5.
