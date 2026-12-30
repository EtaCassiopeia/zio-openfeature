# Findings of the extras run

Run `zof-extras-1` (#1085): a fresh model of the deferred and file-backed providers, source at `f5621196`, guidance
`../../guidance/extras.md`. `MC.cfg` found no violation (complete search, 1,038,968 distinct states, depth 29) and all
71 recorded traces are accepted. Of the 19 entries, seventeen reproduced against the library with no change to main
code, one is masked and one is a false positive. The seventeen are tracked by ten issues.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A flag read during `reload()` answers `GENERAL` instead of its old value or `FLAG_NOT_FOUND` | #1257 |
| MC-2 | model check | A flag read during `reload()` answers `TYPE_MISMATCH`, which neither config gives | #1257 |
| MC-3 | model check | An older `reload()` replaces a newer config, and both calls succeed | #1258 |
| MC-4 | model check | A `reload()` begun after a change succeeds with the old content when another config load is running | #1258 |
| MC-5 | model check | A `reload()` begun after a property change succeeds with the old value when another one publishes last | #1258 |
| MC-6 | model check | A `reload()` that failed on an older file leaves `ERROR` over the newer config | #1258 |
| CR-D-13 | code review | A `reload()` that cannot read `application.conf`, or finds it empty, succeeds and drops every flag | #1259 |
| CR-D-14 | code review | `reload()` reads through the calling thread's class loader, not the one the provider was built with | #1260 |
| CR-D-15 | code review | `reload()` blocks a worker of ZIO's default executor while it loads | #1274 |
| CR-D-16 | code review | A config nested too deeply makes `reload()` exit the JVM instead of failing | #1274 |
| MC-7 | model check | A second registration reports `READY` while the provider is still being built | #1261 |
| MC-8 | model check | `shutdown()` never reaches a delegate whose start waits for it | #1262 |
| MC-9 | model check | The delegate is started after `shutdown()` has returned | #1262 |
| MC-10 | model check | An overtaken `initialize()` throws the delegate's error instead of `FatalError` | #1262 |
| MC-11 | model check | A failed start is never reported when the delegate's `shutdown()` blocks | #1263 |
| CR-D-18 | code review | A second `shutdown()` returns while the first one is still shutting the delegate down | #1264 |
| CR-D-19 | code review | An `Error` during the start leaves the provider `NOT_READY` without an event or a log entry | #1265 |
| MC-12 | model check | An event under way reaches `onEvent` after `detach()` has returned (masked) | not filed |
| CR-D-17 | code review | A value that does not parse as the requested type answers `TYPE_MISMATCH`, not `PARSE_ERROR` (false positive) | not filed |

The entries that are not filed:

| Finding | Reason |
|---------|--------|
| MC-12 | Masked: the wrapper's closed event lane drops the event, a shut-down wrapper refuses to start again, and each wrapper has its own channel. No supported caller sees a wrong outcome |
| CR-D-17 | False positive: `TYPE_MISMATCH` is what the project's own tests require. Only the text was wrong: `docs/extras.md` said of a value that "one Typesafe Config cannot parse is a `ParseError`", and the comment in `HoconProvider` promised the same, but no value can produce one. Both were corrected with this archive |

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification. It is the final one; a few confirmation reports state a
  different severity, given before classification. Its line "Severity-bearing findings: 1" does not match its own table,
  which gives a severity to 18 entries.
- `confirmation/<id>.md`: the confirmation report of each reproduced finding and of MC-12: trigger scenario,
  reproduction result, recommendation. CR-D-17 has none here; the reason above is all that is kept of it.
- `tlc/`: TLC output of the regression run (`MC_run1.out`, and `MC_run2.out` after an invariant was revised, with
  `../spec/MC.cfg`), `base_run1.out` (`../spec/base.cfg`), the hunts (`<config>_bfs.out` with `../spec/<config>.cfg`)
  and the side checks (`extra/`, with `../spec/extra/`).

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`,
`confirmed-bugs.md`, `modeling-brief.md`); those are not kept. The reproduction tests become regression tests in the
fixes for the issues above.
