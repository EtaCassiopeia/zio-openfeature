"""Tests of choreography.py: what a behaviour converts to, what it refuses, and that its table cannot drift from the
model's actions or from the labels trace validation reads. Run: python3 -m unittest test_choreography (no TLC needed).
"""
import json
import os
import re
import unittest

import choreography

here = os.path.dirname(os.path.abspath(__file__))
resources = os.path.join(here, "..", "..", "testkit", "src", "test", "resources", "choreographies")

GATES = [
    {"point": "SwapBind"},
    {"point": "SdkBind"},
    {"point": "GateDown"},
    {"point": "SwapDone"},
    {"point": "DeliverEvent"},
    {"point": "InitOutcome"},
    {"point": "ProviderShutDown", "caller": "openfeature-provider-thread-"},
    {"point": "OrphanResolved"},
]


def state(act, **variables):
    """A model state with the variables the converter reads, as TLC writes them."""
    base = {"pending": "None", "owns": True, "status": "Ready", "installed": "p0", "bound": "p0", "bridgeOn": True}
    base.update(variables)
    return dict(base, act=act)


INIT = state({"name": "Init"})


class Convert(unittest.TestCase):
    def test_the_swap_gate_counterexample(self):
        behaviour = [
            INIT,
            state({"name": "SwapStart", "p": "p1"}, status="NotReady"),
            state({"name": "Emit", "p": "p0", "e": "READY"}, status="NotReady"),
            state({"name": "Deliver", "p": "p0", "e": "READY"}, status="Ready"),
        ]
        self.assertEqual(
            choreography.convert(behaviour, "no-swap-gate", "the source", invariant="NotReadyDuringSwap"),
            {
                "name": "no-swap-gate",
                "source": "the source",
                "invariant": "NotReadyDuringSwap",
                "expect": None,
                "holds": GATES,
                "steps": [
                    {"drive": "SetProvider", "provider": "p1"},
                    {"await": "SwapBind"},
                    {"drive": "Emit", "provider": "p0", "event": "READY"},
                    {"await": "DeliverEvent", "provider": "p0"},
                    {"release": "DeliverEvent", "provider": "p0"},
                    {"settle": True},
                ],
            })

    def test_a_whole_swap_and_what_the_model_ends_in(self):
        behaviour = [
            INIT,
            state({"name": "SwapStart", "p": "p1"}),
            state({"name": "SdkBind"}, bound="p1"),
            state({"name": "SdkInitOk", "p": "p1"}, bound="p1"),
            state({"name": "SwapDone", "settled": "READY"}, bound="p1"),
            state({"name": "Emit", "p": "p1", "e": "STALE"}, bound="p1"),
            state({"name": "SwapReconcile"}, bound="p1"),
            state({"name": "Deliver", "p": "p1", "e": "STALE"}, bound="p1"),
            state({"name": "SdkShutDownOld", "p": "p0"}, bound="p1"),
            # The slot binds p1 by now: the SDK hands p0's event to no one, so the emit waits for nothing.
            state({"name": "Emit", "p": "p0", "e": "ERROR"}, bound="p1"),
            state({"name": "Discard", "p": "p0", "e": "ERROR"}, status="Ready", installed="p1", bound="p1"),
        ]
        converted = choreography.convert(behaviour, "swap", "s", invariant=None)
        self.assertEqual(converted["expect"], {"status": "Ready", "installed": "p1"})
        self.assertIsNone(converted["invariant"])
        self.assertEqual(converted["steps"], [
            {"drive": "SetProvider", "provider": "p1"},
            {"await": "SwapBind"},
            {"release": "SwapBind"},
            {"await": "SdkBind"},
            {"drive": "InitReturns", "provider": "p1"},
            {"release": "InitOutcome", "provider": "p1"},
            # The SDK's own READY for p1 is held at the bridge: one event held.
            {"await": "DeliverEvent", "provider": "p1"},
            {"release": "SdkBind"},
            {"await": "GateDown"},
            {"drive": "Emit", "provider": "p1", "event": "STALE"},
            # Two held now: the emit is over only once the second is.
            {"await": "DeliverEvent", "provider": "p1", "parked": 2},
            {"release": "GateDown"},
            {"release": "SwapDone"},
            {"release": "DeliverEvent", "provider": "p1"},
            {"settle": True},
            {"release": "ProviderShutDown", "provider": "p0"},
            {"settle": True},
            {"drive": "Emit", "provider": "p0", "event": "ERROR"},
        ])

    def test_a_timed_out_swap(self):
        behaviour = [INIT, state({"name": "SwapStart", "p": "p2"}), state({"name": "SdkBind"}),
                     state({"name": "SwapTimeout"}, status="Error", installed="p2")]
        self.assertEqual(choreography.convert(behaviour, "t", "s", invariant=None)["steps"][2:], [
            {"release": "SwapBind"},
            {"await": "SdkBind"},
            {"release": "SdkBind"},
            {"await": "GateDown"},
        ])

    def test_an_emit_after_the_bridge_is_gone_waits_for_nothing(self):
        behaviour = [INIT, state({"name": "Emit", "p": "p0", "e": "STALE"}, bridgeOn=False)]
        self.assertEqual(choreography.convert(behaviour, "e", "s", invariant=None)["steps"],
                         [{"drive": "Emit", "provider": "p0", "event": "STALE"}])

    def test_a_behaviour_must_start_at_init(self):
        with self.assertRaises(ValueError):
            choreography.convert([state({"name": "SdkBind"})], "n", "s", invariant=None)


class Refuse(unittest.TestCase):
    def refused(self, behaviour):
        with self.assertRaises(choreography.Refused) as raised:
            choreography.convert(behaviour, "n", "s", invariant=None)
        return raised.exception

    def test_an_action_with_no_mapping_is_refused_by_name(self):
        e = self.refused([INIT, state({"name": "SwapStart", "p": "p1"}), state({"name": "ShutdownStart"})])
        self.assertEqual(e.action, "ShutdownStart")
        self.assertEqual(e.step, 2)
        self.assertIn("ShutdownStart", str(e))
        self.assertIn("step 2", str(e))

    def test_every_refused_action_says_why(self):
        for action in ("SdkBindFail", "SdkInitFail", "SwapRollback", "SwapRollbackRefused", "SwapRollbackUnbound",
                       "SwapFailNoRollback", "OrphanResolved", "EmitStaleWhileStarting", "CallerInterrupt", "Die",
                       "ShutdownStart", "ShutdownDone", "ScopeClose"):
            e = self.refused([INIT, state({"name": action})])
            self.assertEqual(e.action, action)
            self.assertGreater(len(e.reason), 20, action)

    def test_an_async_build_is_refused(self):
        e = self.refused([state({"name": "Init"}, pending="p0")])
        self.assertEqual((e.action, e.step), ("Init", 0))
        self.assertIn("still initializing", e.reason)

    def test_an_instance_that_does_not_own_its_api_is_refused(self):
        e = self.refused([state({"name": "Init"}, owns=False)])
        self.assertEqual(e.action, "Init")
        self.assertIn("own", e.reason)

    def test_an_action_the_table_has_never_heard_of_is_refused(self):
        e = self.refused([INIT, state({"name": "Teleport"})])
        self.assertEqual(e.action, "Teleport")


class Drift(unittest.TestCase):
    def test_every_action_of_the_generator_is_in_the_table_and_nothing_else_is(self):
        with open(os.path.join(here, "Generate.tla")) as f:
            generate = f.read()
        actions = set(re.findall(r'name \|-> "(\w+)"', generate)) - {"Init"}
        self.assertIn("SwapStart", actions)
        self.assertEqual(actions, set(choreography.TABLE) | set(choreography.REFUSED))
        self.assertEqual(set(choreography.TABLE) & set(choreography.REFUSED), set())

    def test_every_label_trace_validation_reads_maps_to_actions_of_the_table(self):
        with open(os.path.join(here, "trace_labels.py")) as f:
            source = f.read()
        labels = set(re.findall(r'\bact\(\s*"(\w+)"', source)) | set(re.findall(r'\["action"\] = "(\w+)"', source))
        # Labels built by a conditional expression, which the patterns above do not read.
        labels |= {"SwapRollbackUnbound", "OrphanResolved"}
        self.assertIn("ShutDownOld", labels)
        self.assertEqual(labels, set(choreography.LABELS))
        # The three labels that are not the action's own name.
        self.assertEqual(choreography.LABELS["InitOutcome"], ["SdkInitOk", "SdkInitFail"])
        self.assertEqual(choreography.LABELS["ShutDownOld"], ["SdkShutDownOld"])
        self.assertEqual(choreography.LABELS["SwapRefused"], ["SwapStart"])
        for label, actions in choreography.LABELS.items():
            if label not in ("InitOutcome", "ShutDownOld", "SwapRefused"):
                self.assertEqual(actions, [label])
        known = set(choreography.TABLE) | set(choreography.REFUSED)
        for label, actions in choreography.LABELS.items():
            self.assertTrue(actions, label)
            self.assertLessEqual(set(actions), known, label)

    def test_the_gates(self):
        self.assertEqual(choreography.GATES, GATES)


class ModelMutant(unittest.TestCase):
    def test_reads_the_edit_of_a_model_mutant(self):
        self.assertEqual(choreography.model_mutant("no swap gate"), [
            ('    /\\ gate\' = TRUE\n    /\\ status\' = "NotReady"',
             '    /\\ gate\' = FALSE\n    /\\ status\' = "NotReady"')])

    def test_reads_a_mutant_made_of_several_edits(self):
        edits = choreography.model_mutant("an interrupted swap leaves its gate up")
        self.assertEqual(len(edits), 2)
        self.assertEqual(edits[0], ('Interruptible == {}', 'Interruptible == {"reconcile"}'))

    def test_an_unknown_mutant_is_an_error(self):
        with self.assertRaises(KeyError):
            choreography.model_mutant("no such mutant")


class Committed(unittest.TestCase):
    """The committed choreographies are what the committed behaviours convert to: none was edited by hand."""

    def test_every_committed_behaviour_converts_to_its_committed_choreography(self):
        index = choreography.read_json(os.path.join(here, "choreographies", "index.json"))
        self.assertIn("no-swap-gate", [entry["name"] for entry in index])
        for entry in index:
            behaviour = choreography.read(os.path.join(here, "choreographies", entry["name"] + ".ndjson"))
            converted = choreography.convert(behaviour, entry["name"], entry["source"], entry["invariant"])
            with open(os.path.join(resources, entry["name"] + ".json")) as f:
                text = f.read()
            self.assertEqual(choreography.render(converted), text, entry["name"])

    def test_the_committed_counterexamples_of_the_swap_gate(self):
        # TLC's shortest: an event of the provider being replaced, before the SDK binds the new one. The code drops it
        # for a second reason (it is not from the installed provider), so it does not tell the code's bug apart.
        before = choreography.read(os.path.join(here, "choreographies", "no-swap-gate-before-bind.ndjson"))
        self.assertEqual([s["act"]["name"] for s in before], ["Init", "SwapStart", "Emit", "Deliver"])
        self.assertEqual((before[-1]["status"], before[-1]["swap"]["phase"]), ("Ready", "bind"))
        # The shortest once the new provider is bound: its own READY, delivered while the swap still waits.
        bound = choreography.read(os.path.join(here, "choreographies", "no-swap-gate.ndjson"))
        self.assertEqual([s["act"]["name"] for s in bound], ["Init", "SwapStart", "SdkBind", "SdkInitOk", "Deliver"])
        self.assertEqual((bound[-1]["status"], bound[-1]["swap"]["phase"]), ("Ready", "wait"))
        self.assertEqual(bound[-1]["bound"], bound[-1]["swap"]["new"])

    def test_every_choreographed_code_mutant_has_a_committed_choreography_of_its_invariant(self):
        import codemutants
        index = choreography.read_json(os.path.join(here, "choreographies", "index.json"))
        invariants = {name: invariant for name, invariant, _, _, _, _ in codemutants.MUTANTS}
        self.assertEqual(codemutants.CHOREOGRAPHED, {"bridge events move the status during a swap"})
        for mutant in codemutants.CHOREOGRAPHED:
            self.assertIn(invariants[mutant], [entry["invariant"] for entry in index], mutant)
        self.assertEqual(invariants["bridge events move the status during a swap"], "NotReadyDuringSwap")

    def test_no_choreography_is_committed_without_its_behaviour(self):
        index = choreography.read_json(os.path.join(here, "choreographies", "index.json"))
        committed = sorted(f[:-5] for f in os.listdir(resources) if f.endswith(".json"))
        self.assertEqual(committed, sorted(entry["name"] for entry in index))


if __name__ == "__main__":
    unittest.main()
