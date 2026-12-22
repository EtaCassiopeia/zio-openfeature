#!/usr/bin/env python3
"""Turn a behaviour of the lifecycle model into a probe choreography: a script that forces the same order of steps on
the real runtime (testkit's `Choreography`, run by `ChoreographyReplaySpec`).

Usage:
  python3 choreography.py mutant <tla2tools.jar> <CommunityModules-deps.jar> "<model mutant>" <Invariant> <name>
                                 [--where '<state predicate>']
  python3 choreography.py reach  <tla2tools.jar> <CommunityModules-deps.jar> '<state predicate>' <name>
  python3 choreography.py all

`mutant` plants one of `mutants.py`'s bugs in the model and takes TLC's counterexample to `<Invariant>`: the schedule
that breaks the invariant in the model, which the code must survive. With `--where`, the counterexample is TLC's
shortest among those that break the invariant in a state where the predicate holds: the way to ask for the schedule
that gets past a second defence the code has and the model does not. `reach` takes TLC's shortest behaviour of the
model as it is that reaches the predicate: the code must end in the model's last status and installed provider. Both
run TLC (1.8, for `-dumpTrace json`) on Generate.tla, whose ghost `act` names the action behind each state, write the
behaviour to `choreographies/<name>.ndjson`, list it in `choreographies/index.json`, and write the choreography to
testkit's test resources. `all` converts every listed behaviour again, without TLC: run it after a change to the table.

Each action becomes the steps that take it on the real runtime (`TABLE`): a `drive` for what the test does (start a
swap, emit an event, let a hanging `initialize()` return), a `release` for a step the library or the SDK takes past a
probe point, and an `await` for the point where the step is over. The points in `GATES` are held at every visit, so
the code takes none of those steps before the script does. An action that cannot be scripted is refused by name
(`REFUSED`, each with its reason); so is a behaviour that starts from an async build or on an API the instance does not
own, since the replay builds a synchronous instance that owns its API. `test_choreography.py` checks that every action
Generate.tla labels is in one of the two tables, and that every label `trace_labels.py` reads from a recorded run maps
to actions here.

A delivered event has no probe point after its status write, so a `settle` (a short wait) follows it; that is the one
step whose effect the script does not see land.
"""
import ast
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
BEHAVIOURS = os.path.join(here, "choreographies")
RESOURCES = os.path.join(here, "..", "..", "testkit", "src", "test", "resources", "choreographies")

# The SDK's executor, which runs its queued shutdown of a replaced provider; the library's own calls are not held.
SDK_THREAD = "openfeature-provider-thread-"

# Held at every visit: the code passes none of these before the script lets it.
GATES = [
    {"point": "SwapBind"},
    {"point": "SdkBind"},
    {"point": "GateDown"},
    {"point": "SwapDone"},
    {"point": "DeliverEvent"},
    {"point": "InitOutcome"},
    {"point": "ProviderShutDown", "caller": SDK_THREAD},
    # Held and never released: a settle the model has not taken must not run, and one it takes is refused below.
    {"point": "OrphanResolved"},
]


def drive(kind, **fields):
    return dict({"drive": kind}, **fields)


def await_(point, provider=None, parked=1):
    """Wait until `parked` reaches of the point (of the provider) are held."""
    return dict({"await": point}, **({"provider": provider} if provider else {}),
                **({"parked": parked} if parked != 1 else {}))


def release(point, provider=None):
    return dict({"release": point}, **({"provider": provider} if provider else {}))


SETTLE = {"settle": True}

def handed_over(act, state, held):
    """The SDK records an event's state, then hands the event to the bridge, where it is held: the step that caused the
    event is over once one more of that provider's events is held there. The SDK hands over only an event of the
    provider the slot binds, while the bridge is on. `held` counts the events held per provider."""
    p = act["p"]
    if not (state["bridgeOn"] and state["bound"] == p):
        return []
    held[p] = held.get(p, 0) + 1
    return [await_("DeliverEvent", p, held[p])]


def init_ok(act, state, held):
    # The replay's providers other than p0 hang in initialize() until told to return. The SDK reports the provider
    # READY once it has, an event like any other.
    return [drive("InitReturns", provider=act["p"]), release("InitOutcome", act["p"])] + handed_over(act, state, held)


def emit(act, state, held):
    return [drive("Emit", provider=act["p"], event=act["e"])] + handed_over(act, state, held)


def deliver(act, state, held):
    # The earliest held event of the provider goes. The bridge applies the SDK's state for the slot, not the event's
    # type, so which of a provider's held events it is does not change the status.
    held[act["p"]] = held.get(act["p"], 1) - 1
    return [release("DeliverEvent", act["p"]), SETTLE]


# Each action of Generate.tla the replay can take, as the steps that take it: (act, the state after it, the events
# held per provider) -> steps. The swap's own steps wait at a gate: the start at SwapBind, the SDK's bind at SdkBind,
# an outcome at GateDown (applied, the gate still up), and the reconcile ends at SwapDone, which is let go at once so
# the swap frees its lock.
TABLE = {
    "SwapStart": lambda a, s, held: [drive("SetProvider", provider=a["p"]), await_("SwapBind")],
    "SdkBind": lambda a, s, held: [release("SwapBind"), await_("SdkBind")],
    "SdkInitOk": init_ok,
    "SwapDone": lambda a, s, held: [release("SdkBind"), await_("GateDown")],
    # The wait starts once SdkBind is let go, and runs to the instance's initTimeout.
    "SwapTimeout": lambda a, s, held: [release("SdkBind"), await_("GateDown")],
    "SwapReconcile": lambda a, s, held: [release("GateDown"), release("SwapDone")],
    "SdkShutDownOld": lambda a, s, held: [release("ProviderShutDown", a["p"]), SETTLE],
    "Emit": emit,
    "Deliver": deliver,
    # The event reaches no bridge: nothing to let go. If the SDK hands it over anyway, it stays held.
    "Discard": lambda a, s, held: [],
}

_FAILING = "it needs an initialize() or a registration that fails on demand, which the replay's providers do not script"
_TEARDOWN = ("a teardown shuts providers down on the library's threads and the SDK's at once, and the replay does not "
             "script that yet")

# The choreographies are taken at the pull-request bounds (LifecyclePR.cfg), which turn no optional branch on.
_BRANCH = "an optional branch (Branches), which the pull-request bounds the choreographies come from leave off"

# The actions that are refused, each with why.
REFUSED = {
    "SdkBindFail": _FAILING,
    "SdkInitFail": _FAILING,
    "SwapRollback": _FAILING,
    "SwapRollbackRefused": _FAILING,
    "SwapRollbackUnbound": _FAILING,
    "SwapFailNoRollback": _FAILING,
    "EmitStaleWhileStarting": "the provider emits from inside its initialize(), which the replay's providers do not script",
    "OrphanResolved": "the settle's wait for the SDK's shutdown is not scripted yet; its claim is held so it never runs early",
    "ShutdownStart": _TEARDOWN,
    "ShutdownDone": _TEARDOWN,
    "ScopeClose": _TEARDOWN,
    "CallerInterrupt": "it is no step of the lifecycle: the swap body runs uninterruptibly, so the model never takes it",
    "Die": "a silent death changes only a ghost variable the library never reads: there is nothing to drive or hold",
    "SdkShutDownOldAbsorbed": _BRANCH,
    "OrphanResolvedWaitElapsed": _BRANCH,
    "SwapRollbackTimeout": _BRANCH,
    "ShutdownReturnsLate": _BRANCH,
    "SiblingMovesOff": _BRANCH,
    "SdkShutDownSibling": _BRANCH,
    "SiblingOwnerTearDown": _BRANCH,
    "BuildSeed": _BRANCH,
}

# The label trace_labels.py gives a recorded step, and the actions of Generate.tla it stands for.
LABELS = {
    "SwapStart": ["SwapStart"],
    "SdkBind": ["SdkBind"],
    "SwapDone": ["SwapDone"],
    "SwapTimeout": ["SwapTimeout"],
    "SwapReconcile": ["SwapReconcile"],
    "SwapRollback": ["SwapRollback"],
    "SwapRollbackRefused": ["SwapRollbackRefused"],
    "SwapRollbackUnbound": ["SwapRollbackUnbound"],
    "SwapFailNoRollback": ["SwapFailNoRollback"],
    "Deliver": ["Deliver"],
    "OrphanResolved": ["OrphanResolved"],
    "InitOutcome": ["SdkInitOk", "SdkInitFail"],
    "ShutDownOld": ["SdkShutDownOld"],
    "ShutdownStart": ["ShutdownStart"],
    "ShutdownDone": ["ShutdownDone"],
    "ScopeClose": ["ScopeClose"],
    "SwapRollbackTimeout": ["SwapRollbackTimeout"],
    "OrphanResolvedWaitElapsed": ["OrphanResolvedWaitElapsed"],
    # A setProvider the run saw refused: no step, a check that SwapStart's guards refuse it.
    "SwapRefused": ["SwapStart"],
    "ShutdownReturnsLate": ["ShutdownReturnsLate"],
    "SiblingMovesOff": ["SiblingMovesOff"],
    "SdkShutDownSibling": ["SdkShutDownSibling"],
    "SiblingOwnerTearDown": ["SiblingOwnerTearDown"],
    "BuildSeed": ["BuildSeed"],
}


class Refused(Exception):
    """The behaviour has a step the replay cannot take."""

    def __init__(self, step, action, reason):
        super().__init__(f"step {step}, {action}: {reason}")
        self.step, self.action, self.reason = step, action, reason


def convert(behaviour, name, source, invariant):
    """The choreography of `behaviour` (its states in order, each with `act`), or `Refused`.

    With an `invariant`, the behaviour is a counterexample from a model with a bug planted, and the code must keep the
    invariant at the end of the script. Without one it is a behaviour of the model as it is, and the code must end in
    its last state's status and installed provider.
    """
    if not behaviour or behaviour[0]["act"]["name"] != "Init":
        raise ValueError("a behaviour starts with Init")
    first = behaviour[0]
    if first["pending"] != "None":
        raise Refused(0, "Init", "the initial provider is still initializing (an async build); the replay builds a "
                                 "synchronous instance")
    if not first["owns"]:
        raise Refused(0, "Init", "the instance does not own its API; the replay builds one that does")
    steps, held = [], {}
    for k, state in enumerate(behaviour[1:], 1):
        act = state["act"]
        action = act["name"]
        if action in TABLE:
            steps += TABLE[action](act, state, held)
        else:
            raise Refused(k, action, REFUSED.get(action, "the table has no entry for it"))
    last = behaviour[-1]
    return {
        "name": name,
        "source": source,
        "invariant": invariant,
        "expect": None if invariant else {"status": last["status"], "installed": last["installed"]},
        "holds": GATES,
        "steps": steps,
    }


def render(choreography):
    """The file's text: one hold and one step per line, so a diff of a regenerated file reads step by step."""
    head = {k: choreography[k] for k in ("name", "source", "invariant", "expect")}
    lines = [f"  {json.dumps(k)}: {json.dumps(v)}," for k, v in head.items()]
    for key in ("holds", "steps"):
        items = ",\n".join("    " + json.dumps(item) for item in choreography[key])
        lines.append(f"  {json.dumps(key)}: [\n{items}\n  ]" + ("," if key == "holds" else ""))
    return "{\n" + "\n".join(lines) + "\n}\n"


def read_json(path):
    with open(path) as f:
        return json.load(f)


def read(path):
    """A behaviour: one state per line."""
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


def model_mutant(name):
    """The edits of one of mutants.py's invariant mutants, as (old, new) pairs. mutants.py runs TLC when imported, so
    its table is read from its source."""
    with open(os.path.join(here, "mutants.py")) as f:
        tree = ast.parse(f.read())
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "mutants" for t in node.targets):
            edits = ast.literal_eval(node.value)[name]
            return [tuple(e) for e in (edits if isinstance(edits, list) else [edits])]
    raise ValueError("mutants.py has no `mutants` table")


def constants():
    """The pull-request bounds, with the constants Generate.tla adds: no behaviour is exported, and a shutdown may come
    at any level."""
    with open(os.path.join(here, "LifecyclePR.cfg")) as f:
        cfg = f.read()
    block = re.search(r"^CONSTANTS\n((?:    .*\n)+)", cfg, re.M).group(1)
    return f'CONSTANTS\n{block}    OutDir = "unused"\n    Depth = 1000\n    ShutdownFrom = 0\n'


# The replay builds a synchronous instance that owns its API, so TLC starts from that initial state alone.
MODULE = """---- MODULE Choreography ----
EXTENDS Generate
CInit == GInit /\\ owns /\\ pending = None
CSpec == CInit /\\ [][GNext]_GVars
%s====
"""


def tlc(tla_jar, cm_jar, invariant, definitions="", edits=()):
    """TLC's counterexample to `invariant`, from the initial state the replay builds, as the list of its states.
    `definitions` are added to the module TLC checks; `edits` change Lifecycle.tla first. Exits when TLC reports no
    violation of that invariant."""
    with tempfile.TemporaryDirectory() as d:
        for file in os.listdir(here):
            if file.endswith(".tla"):
                shutil.copy(os.path.join(here, file), d)
        lifecycle = os.path.join(d, "Lifecycle.tla")
        with open(lifecycle) as f:
            text = f.read()
        for old, new in edits:
            if text.count(old) != 1:
                sys.exit(f"the edit no longer applies to Lifecycle.tla: {old!r}")
            text = text.replace(old, new)
        with open(lifecycle, "w") as f:
            f.write(text)
        with open(os.path.join(d, "Choreography.tla"), "w") as f:
            f.write(MODULE % definitions)
        with open(os.path.join(d, "Choreography.cfg"), "w") as f:
            f.write(constants() + f"SPECIFICATION CSpec\nINVARIANTS\n    {invariant}\n")
        trace = os.path.join(d, "trace.json")
        run = subprocess.run(
            ["java", "-XX:+UseParallelGC", "-cp", f"{tla_jar}{os.pathsep}{cm_jar}", "tlc2.TLC", "-workers", "1",
             "-deadlock", "-dumpTrace", "json", trace, "-config", "Choreography.cfg", "Choreography.tla"],
            cwd=d, capture_output=True, text=True, timeout=1800)
        if not os.path.exists(trace) or f"Invariant {invariant} is violated" not in run.stdout:
            sys.exit(f"TLC found no behaviour that breaks {invariant}:\n{run.stdout[-1500:]}")
        with open(trace) as f:
            return [state for _, state in json.load(f)["counterexample"]["state"]]


def commit(name, source, invariant, behaviour):
    """Convert first, so a refused behaviour leaves nothing behind; then write the behaviour, the index and the file."""
    converted = convert(behaviour, name, source, invariant)
    os.makedirs(BEHAVIOURS, exist_ok=True)
    os.makedirs(RESOURCES, exist_ok=True)
    with open(os.path.join(BEHAVIOURS, name + ".ndjson"), "w") as f:
        for state in behaviour:
            f.write(json.dumps(state, separators=(",", ":"), sort_keys=True) + "\n")
    index_path = os.path.join(BEHAVIOURS, "index.json")
    index = read_json(index_path) if os.path.exists(index_path) else []
    index = [e for e in index if e["name"] != name] + [{"name": name, "source": source, "invariant": invariant}]
    with open(index_path, "w") as f:
        json.dump(sorted(index, key=lambda e: e["name"]), f, indent=2)
        f.write("\n")
    with open(os.path.join(RESOURCES, name + ".json"), "w") as f:
        f.write(render(converted))
    print(f"{name}: {len(behaviour)} states, {len(converted['steps'])} steps")


def main():
    args = sys.argv[1:]
    try:
        if len(args) == 6 and args[0] == "mutant":
            _, tla_jar, cm_jar, mutant, invariant, name = args
            behaviour = tlc(os.path.abspath(tla_jar), os.path.abspath(cm_jar), invariant, edits=model_mutant(mutant))
            commit(name, f"the model with the bug '{mutant}' planted, which breaks {invariant}", invariant, behaviour)
        elif len(args) == 8 and args[0] == "mutant" and args[6] == "--where":
            _, tla_jar, cm_jar, mutant, invariant, name, _, where = args
            behaviour = tlc(os.path.abspath(tla_jar), os.path.abspath(cm_jar), "BrokenWhere",
                            definitions=f"BrokenWhere == ({where}) => {invariant}\n", edits=model_mutant(mutant))
            commit(name, f"the model with the bug '{mutant}' planted, which breaks {invariant}, where {where}",
                   invariant, behaviour)
        elif len(args) == 5 and args[0] == "reach":
            _, tla_jar, cm_jar, predicate, name = args
            behaviour = tlc(os.path.abspath(tla_jar), os.path.abspath(cm_jar), "NeverReached",
                            definitions=f"NeverReached == ~({predicate})\n")
            commit(name, f"the model's shortest behaviour reaching {predicate}", None, behaviour)
        elif args == ["all"]:
            for entry in read_json(os.path.join(BEHAVIOURS, "index.json")):
                behaviour = read(os.path.join(BEHAVIOURS, entry["name"] + ".ndjson"))
                commit(entry["name"], entry["source"], entry["invariant"], behaviour)
        else:
            sys.exit(__doc__)
    except Refused as e:
        sys.exit(f"refused: {e}")


if __name__ == "__main__":
    main()
