"""validate.py's verdicts when TLC cannot run: a tool error, never a rejection.

Usage: python3 -m unittest test_validate (from formal/lifecycle; needs java on the path, not the TLC jars).
"""
import os
import subprocess
import sys
import tempfile
import unittest

import trace_labels
import validate

here = os.path.dirname(os.path.abspath(__file__))
missing = os.path.join(tempfile.gettempdir(), "no-such-tla2tools.jar")


def run(*args):
    return subprocess.run([sys.executable, os.path.join(here, "validate.py"), missing, missing, *args],
                          cwd=here, capture_output=True, text=True)


class ToolError(unittest.TestCase):
    def test_a_tlc_that_cannot_start_is_a_tool_error(self):
        actions = trace_labels.labels(trace_labels.read(os.path.join(here, "traces", "reject", "swap-inside-a-swap.ndjson")))
        verdict, why, _ = validate.check(missing, missing, actions)
        self.assertEqual(verdict, "tool error")
        self.assertTrue(why.startswith("TLC failed"), why)
        self.assertIn("tlc2.TLC", why)

    def test_a_missing_java_is_a_tool_error(self):
        actions = trace_labels.labels(trace_labels.read(os.path.join(here, "traces", "reject", "swap-inside-a-swap.ndjson")))
        path = os.environ["PATH"]
        os.environ["PATH"] = ""
        try:
            verdict, _, _ = validate.check(missing, missing, actions)
        finally:
            os.environ["PATH"] = path
        self.assertEqual(verdict, "tool error")

    def test_the_selftest_fails_both_halves_when_tlc_cannot_run(self):
        result = run("--selftest", "traces")
        self.assertEqual(result.returncode, 1)
        self.assertIn("WRONG reject/swap-inside-a-swap.ndjson was tool error", result.stdout)
        self.assertIn("WRONG accept/swap-then-shutdown.ndjson was tool error", result.stdout)

    def test_a_run_over_traces_fails_and_counts_tool_errors(self):
        result = run(os.path.join("traces", "reject", "swap-inside-a-swap.ndjson"))
        self.assertEqual(result.returncode, 1)
        self.assertIn("0 rejected", result.stdout)
        self.assertIn("1 tool error", result.stdout)


class DroppedDeliveries(unittest.TestCase):
    """A delivery the swap's gate drops is carried on the swap's SwapReconcile label, by kind."""

    def swap(self, provider):
        rec = [
            {"seq": 0, "point": "Begin", "provider": "p0", "providerInstance": "a0"},
            {"seq": 1, "point": "SwapStart", "provider": "p1", "providerInstance": "a1"},
            {"seq": 2, "point": "SdkBind"},
            {"seq": 3, "point": "DeliverEvent", "arg": "PROVIDER_STALE", "provider": provider},
            {"seq": 4, "point": "GateDown"},
            {"seq": 5, "point": "SwapReconcile"},
            {"seq": 6, "point": "SwapDone"},
        ]
        return next(a for a in trace_labels.labels(rec) if a["action"] == "SwapReconcile")

    def test_a_delivery_from_the_bound_provider_under_the_gate_is_dropped(self):
        self.assertEqual(self.swap("p1")["dropped"], ["STALE"])

    def test_a_delivery_from_another_provider_is_not(self):
        self.assertEqual(self.swap("p0")["dropped"], [])

    def test_validation_bounds_the_events_by_the_dropped_ones_too(self):
        path = os.path.join(here, "traces", "accept", "recorded-emit-dropped-under-the-gate-read-by-the-reconcile.ndjson")
        actions = trace_labels.labels(trace_labels.read(path))
        self.assertEqual(sum(len(a["dropped"]) for a in actions), 2)
        self.assertFalse(any(a["action"] == "Deliver" for a in actions))



# The shape TLC prints for an accepted trace check: TraceValidation's history variable `took` names each step.
BEHAVIOUR = """Error: Invariant TraceNotDone is violated.
Error: The behavior up to this point is:
State 1: <Initial predicate>
/\\ i = 0
/\\ took = ""
State 2: <TraceStep line 166, col 5 to line 170, col 22 of module TraceValidation>
/\\ i = 1
/\\ took = "SwapStart"
State 3: <TraceStep line 166, col 5 to line 170, col 22 of module TraceValidation>
/\\ i = 2
/\\ took = ""
State 4: <TraceStep line 166, col 5 to line 170, col 22 of module TraceValidation>
/\\ i = 2
/\\ took = "SdkInitOk"
18 states generated, 9 distinct states found, 0 states left on queue.
The depth of the complete state graph search is 4.
Finished in 00s at (2026-11-30 21:00:00)
"""


class ActionCoverage(unittest.TestCase):
    """--actions fails on a reachable action no run takes, and on an allowlist entry that is stale or names nothing."""

    def coverage(self, runs, unreachable=None):
        return validate.tracecheck.action_coverage(
            runs, {"SwapStart", "SdkInitOk", "Die"}, {"Die": "never generated"} if unreachable is None else unreachable)

    def test_a_run_that_pins_init_outcomes_takes_the_sdk_steps_its_behaviour_names(self):
        labels = [{"action": "SwapStart", "pinInits": True}, {"action": "InitOutcome"}]
        self.assertEqual(validate.taken(BEHAVIOUR, labels), {"SwapStart", "SdkInitOk"})

    def test_a_run_that_leaves_init_outcomes_free_is_not_credited_with_one(self):
        labels = [{"action": "SwapStart", "pinInits": False}]
        self.assertEqual(validate.taken(BEHAVIOUR, labels), {"SwapStart"})

    def test_tlcs_closing_summary_is_not_part_of_the_last_state(self):
        last = validate.tracecheck.states(BEHAVIOUR)[-1]
        self.assertEqual(last, {"i": "2", "took": '"SdkInitOk"'})

    def test_an_uncredited_action_is_left_out_of_the_verdict(self):
        status, lines = validate.tracecheck.action_coverage(
            [{"SwapStart"}], {"SwapStart", "Emit"}, {}, {"Emit": "placed by the search"})
        self.assertEqual(status, 0, lines)
        self.assertIn("  Emit                     -  (not counted: placed by the search)", lines)

    def test_every_reachable_action_taken_passes(self):
        status, lines = self.coverage([{"SwapStart"}, {"SdkInitOk"}])
        self.assertEqual(status, 0, lines)

    def test_removing_the_only_run_that_takes_an_action_fails_naming_it(self):
        status, lines = self.coverage([{"SwapStart"}])
        self.assertEqual(status, 1)
        self.assertIn("NEVER TAKEN by an accepted run: SdkInitOk", lines)

    def test_an_unreachable_entry_a_run_takes_is_stale(self):
        status, lines = self.coverage([{"SwapStart", "SdkInitOk", "Die"}])
        self.assertEqual(status, 1)
        self.assertIn("TAKEN although listed as unreachable (remove the entry): Die", lines)

    def test_an_unreachable_entry_that_names_no_action_fails(self):
        status, lines = self.coverage([{"SwapStart", "SdkInitOk"}], {"Die": "x", "Gone": "renamed"})
        self.assertEqual(status, 1)
        self.assertIn("listed as unreachable or not counted, but not an action of the model: Gone", lines)

    def test_no_accepted_run_fails(self):
        status, _ = self.coverage([])
        self.assertEqual(status, 1)

    def test_the_allowlists_name_only_actions_of_the_model(self):
        self.assertLessEqual(set(validate.UNREACHABLE) | set(validate.UNCREDITED), validate.model_actions())


class RollbackOutcome(unittest.TestCase):
    """The rollback's initialize() may record its outcome just before the rollback's bind is recorded."""

    def steps(self, provider_instance):
        records = trace_labels.read(os.path.join(here, "traces", "accept", "rollback-wait-times-out.ndjson"))
        bind = next(i for i, r in enumerate(records) if r["point"] == "RollbackBind")
        outcome = {"seq": records[bind]["seq"] - 0.5, "point": "InitOutcome", "arg": "false",
                   "providerInstance": provider_instance}
        changed = records[:bind] + [outcome] + records[bind:]
        begin = next(i for i, r in enumerate(changed) if r["point"] == "Begin")
        return changed, trace_labels._rollback_timeouts(changed, begin)[0]

    def test_the_restored_providers_outcome_before_the_bind_settles_the_rollback(self):
        _, timeouts = self.steps("1a018b1b")
        self.assertEqual(timeouts, set())

    def test_another_providers_outcome_before_the_bind_leaves_the_rollback_timed_out(self):
        records, timeouts = self.steps("0ther")
        self.assertEqual([records[k]["point"] for k in timeouts], ["SwapRollback"])


class LateDelivery(unittest.TestCase):
    """The READY of a build retired before its seed may arrive, and be applied, while the owner's teardown still runs."""

    def test_a_late_ready_does_not_end_the_owners_teardown(self):
        for name in ("build-retired-before-seed-with-its-ready-undelivered.ndjson",
                     "build-retired-before-seed-with-its-ready-applied-late.ndjson"):
            with self.subTest(name):
                steps = trace_labels.labels(trace_labels.read(os.path.join(here, "traces", "accept", name)))
                self.assertEqual([s["action"] for s in steps],
                                 ["InitOutcome", "SiblingOwnerTearDown", "BuildSeed", "ScopeClose"])
                self.assertEqual((steps[1]["shuts"], steps[1]["returned"], steps[1]["status"]), (1, 1, "NotReady"))


if __name__ == "__main__":
    unittest.main()
