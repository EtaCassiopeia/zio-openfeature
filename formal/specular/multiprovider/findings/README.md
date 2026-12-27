# Findings of the multiprovider run

Run `zof-multiprovider-1` (#1083): a fresh model of the multi-provider chain, source at `eefde76`, guidance
`../../guidance/multiprovider.md`. `MC.cfg` found no violation (complete search, 45,060,388 distinct states, depth 68) and
all 44 recorded traces are accepted. All nineteen findings reproduced against the library with no change to main code.
Fifteen are tracked by an issue; four are not filed.

| Finding | Source | What it is | Issue |
|---------|--------|------------|-------|
| MC-1 | model check | A chain shut down while it initializes ends `READY` and keeps its members' event channels | #1189 |
| MC-2 | model check | A member that comes up after the chain's shutdown stays up for good | #1190 |
| MC-3 | model check | A `shutdown()` just before the first statement of `initialize` is lost | not filed |
| MC-4 | model check | A `shutdown()` during the attach loop leaves event channels held | #1189 |
| MC-5 | model check | A second `shutdown()` returns while members are still shutting down | #1191 |
| MC-6 | model check | The previous `shutdown()` takes down members of a chain that is initialized again | #1192 |
| MC-7 | model check | Status changes are re-emitted in any order, which leaves the owner with a wrong status | #1193 |
| MC-8 | model check | A re-emission is delivered after `shutdown()` or after the next `initialize` | #1193 |
| MC-9 | model check | A member's `ERROR` or `FATAL` is dropped while another member still initializes | #1194 |
| MC-10 | model check | An event of the previous cycle sets a member's status in the new cycle | #1195 |
| CR-D-11 | code review | A nested chain whose event channel is already held makes `initialize` fail | #1184 |
| CR-D-12 | code review | A fatal error or an interrupt in a member's `shutdown()` is not reported | #1185 |
| CR-D-13 | code review | A fatal error in one member's `track` keeps the event from the members after it | not filed |
| CR-D-14 | code review | An `Error` during initialization leaves the members attached and not shut down | #1186 |
| CR-D-15 | code review | An `Error` while the shutdown threads are started leaves members up | not filed |
| CR-D-16 | code review | `shutdown()` deadlocks if its caller holds a lock a member's `shutdown()` needs | not filed |
| CR-D-17 | code review | A chain whose first build failed cannot be built again | #1184 |
| CR-D-18 | code review | A domain-scoped member can be bound to a second domain | #1187 |
| CR-5 | code review | A chain that cannot start reports a member's `shutdown()` error instead of the start failure | #1185 |
The findings that are not filed:

| Finding | Reason |
|---------|--------|
| CR-D-13 | Decided behaviour: #553, which added `track` to chains, lets fatal throwables propagate at once. The exception is missing from `docs/tracking.md` and the ScalaDoc of `FeatureFlags.multiProvider` |
| CR-D-15 | A failing `getMetadata` is covered by the fix for CR-D-14 (#1186). The other trigger is a process at its thread limit, which the library treats as fatal; the closest call of the four |
| CR-D-16 | Needs the application to register the chain itself with `setProviderAndWait`, and a member whose `shutdown()` calls back into the same API, which no known provider does. Members shut down on their own threads by design (#1125) |
| MC-3 | Covered by #1055: a `shutdown()` after the call is counted as entered is treated as overtaking a running `initialize()` |

Porting the model behind these into `formal/multiprovider` is a porting issue under #1078.

## Files

- `summary.md`: the run's result, validation limits and phase runtimes.
- `bug-severity.md`: the run's severity classification. It is the final one; a few confirmation reports state a
  different severity, given before classification.
- `confirmation/<id>.md`: each finding's confirmation report: trigger scenario, reproduction result, recommendation.
- `tlc/`: TLC output of the regression run (`MC_round1.out` with `../spec/MC.cfg`) and of the hunts. The first line of
  a hunt's output names the config and what was switched off or changed for that run (`../spec/hunt.py`).
  `<config>.<property>.out` ends at that property's violation, `<config>.rest.out` is the run with the remaining
  properties.

The reports cite paths in the run's own output directory (`repro/`, `confirmation/<id>/`, `spec/output/`, `traces/`,
`confirmed-bugs.md`, `bug-report.md`); those are not kept. The reproduction tests become regression tests in the fixes
for the issues above.
