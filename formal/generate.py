"""Generate random behaviours of a TLA+ model for a replay against the code.

Usage: python3 generate.py <model dir> <tla2tools.jar> <CommunityModules-deps.jar> <out dir> --actions KIND:FILE[:OP]
       [--num N] [--depth D] [--seed S] [--set key=value ...]

TLC (with the community modules' Json) walks `<model dir>/Generate.tla` at random: `num`
behaviours of `depth` states each, from `seed`. Each behaviour is written to `<out dir>/<n>.ndjson`, one state per line
with every variable of the model and `act`, the action that produced the state. The model's TLC configuration is
`<model dir>/Generate.cfg.in`, in which `{out}`, `{depth}` and each `--set key=value` (as `{key}`) are replaced.

`--actions` says where the model's actions are discovered, so that each can be required to have a label in Generate.tla
(`name |-> "Action"`): `next:FILE:OP` takes the names `OP == ...` in FILE disjoins. `pluscal:FILE` takes the labels
that `pc[...] = "Label"` guards test in FILE; a PlusCal GNext labels a step with the pc label it ran from, so what must
appear in Generate.tla is each process of the translation's `Next` (`Caller`, `Clock`, ...), and the labels are only
counted. Exits non-zero when a behaviour is missing or shorter than `depth`, or when an action has no label; prints
how often each action was generated.
"""
import argparse
import collections
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

TIMEOUT_SECS = int(os.environ.get("GENERATE_TIMEOUT_SECS", "1800"))


def read(model_dir, name):
    with open(os.path.join(model_dir, name)) as f:
        return f.read()


def declared(keyword, module):
    """The names a module declares with `keyword`, singular or plural: those after it on its line or on the indented
    lines below it."""
    names = set()
    for head, body in re.findall(rf"^{keyword}S?\b([^\n]*)\n((?:[ \t]+[^\n]*\n)*)", module, re.M):
        text = re.sub(r"\\\*[^\n]*", "", head + "\n" + body)
        names.update(re.findall(r"\b([A-Za-z_][A-Za-z0-9_]*)\b", text))
    return names


def constants_of(module):
    return declared("CONSTANT", module)


def next_actions(module, operator):
    """The action names that `operator` disjoins in `module`: its capitalised names, but for the sets its quantifiers
    range over (`\\E i \\in Instances`), the module's constants and TLA+'s own `BOOLEAN`."""
    block = re.search(rf"^{re.escape(operator)} ==\n(.*?)\n\n", module, re.S | re.M).group(1)
    names = set(re.findall(r"\b([A-Z][A-Za-z0-9]+)\b", re.sub(r'"[^"]*"|\\in\s+\w+', "", block)))
    return names - constants_of(module) - {"BOOLEAN", "All"}


def discover_next(model_dir, file, operator):
    """The action names that `operator` disjoins."""
    return next_actions(read(model_dir, file), operator)


def discover_pluscal(model_dir, file):
    """The labels that the translation's `pc[...] = "Label"` guards test, but for PlusCal's own final `Done`."""
    return set(re.findall(r'pc\[[^\]]*\]\s*=\s*"([A-Za-z0-9_]+)"', read(model_dir, file))) - {"Done"}


DISCOVERERS = {"next": discover_next, "pluscal": lambda model_dir, file, _operator: discover_pluscal(model_dir, file)}


def actions_of(model_dir, spec):
    """The model's action names, and what they were discovered from, for a `KIND:FILE[:OP]` setting."""
    kind, _, rest = spec.partition(":")
    if kind not in DISCOVERERS:
        sys.exit(f"--actions: unknown kind {kind!r}, expected one of {sorted(DISCOVERERS)}")
    file, _, operator = rest.partition(":")
    if not file or (kind == "next" and not operator):
        sys.exit(f"--actions: expected {'next:FILE:OP' if kind == 'next' else 'pluscal:FILE'}, got {spec!r}")
    return DISCOVERERS[kind](model_dir, file, operator or None), operator or file


def unlabelled_of(model_dir, spec, actions):
    """The actions that Generate.tla does not label."""
    kind, _, rest = spec.partition(":")
    if kind == "pluscal":
        file = rest.partition(":")[0]
        block = re.search(r"^Next ==(.*?)\n\n", read(model_dir, file), re.S | re.M).group(1)
        processes = set(re.findall(r"\b([A-Z][A-Za-z0-9]+)\b", re.sub(r"\bself\b", "", block))) - {"Terminating"}
        code = re.sub(r"\\\*.*", "", re.sub(r"\(\*.*?\*\)", "", read(model_dir, "Generate.tla"), flags=re.S))
        return sorted(p for p in processes if not re.search(rf"\b{p}\b", code))
    return sorted(actions - labels_of(model_dir))


def labels_of(model_dir):
    return set(re.findall(r'name \|-> "([A-Za-z]+)"', read(model_dir, "Generate.tla")))


def configuration(model_dir, out, depth, keys):
    text = read(model_dir, "Generate.cfg.in").replace("{out}", out).replace("{depth}", str(depth))
    for key, value in keys.items():
        text = text.replace("{" + key + "}", value)
    left = re.findall(r"\{[a-z_]+\}", text)
    if left:
        sys.exit(f"Generate.cfg.in has placeholders without a value: {sorted(set(left))}")
    return text


def generate(model_dir, tla_jar, cm_jar, out, num, depth, seed, keys):
    os.makedirs(out, exist_ok=True)
    if os.listdir(out):
        sys.exit(f"{out} is not empty")
    config = configuration(model_dir, out, depth, keys)
    with tempfile.TemporaryDirectory() as d:
        for name in os.listdir(model_dir):
            if name.endswith(".tla"):
                shutil.copy(os.path.join(model_dir, name), d)
        with open(os.path.join(d, "Generate.cfg"), "w") as f:
            f.write(config)
        run = subprocess.run(
            ["java", "-XX:+UseParallelGC", "-cp", f"{tla_jar}{os.pathsep}{cm_jar}", "tlc2.TLC", "-workers", "1",
             "-deadlock", "-generate", f"num={num}", "-depth", str(depth), "-seed", str(seed),
             "-config", "Generate.cfg", "Generate.tla"],
            cwd=d, capture_output=True, text=True, timeout=TIMEOUT_SECS)
    if run.returncode != 0 or "traces generated" not in run.stdout:
        sys.exit("TLC failed:\n" + run.stdout[-1500:] + run.stderr[-500:])


def check(out, num, depth, variables):
    """Every behaviour is there with `depth` states of exactly `variables`; returns how often each action occurs, and
    what is wrong with a behaviour."""
    counts = collections.Counter()
    short = []
    for n in range(1, num + 1):
        path = os.path.join(out, f"{n}.ndjson")
        if not os.path.exists(path):
            short.append(f"{n}: missing")
            continue
        with open(path) as f:
            states = [json.loads(line) for line in f if line.strip()]
        if len(states) != depth:
            short.append(f"{n}: {len(states)} states")
        differing = sorted(set().union(*(variables ^ s.keys() for s in states)))
        if differing:
            sys.exit(f"{path}: Written in Generate.tla and the declared variables differ on {differing}")
        counts.update(s["act"]["name"] for s in states[1:])
    return counts, short


def classify_never(never, by_design):
    """Splits the actions never generated into those absent by design and the rest.

    `by_design` maps an action to `(reason, holds)`: it is absent by design only while `holds` is true. Returns the
    by-design `(action, reason)` pairs and the other actions, each sorted by action.
    """
    expected = [(a, by_design[a][0]) for a in sorted(never) if a in by_design and by_design[a][1]]
    unexpected = sorted(a for a in never if not (a in by_design and by_design[a][1]))
    return expected, unexpected


def run(model_dir, tla_jar, cm_jar, out, actions_spec, num, depth, seed, keys, note="", by_design=None):
    """Generates and checks; `note` is added to the summary line after the seed. Returns the exit status.

    With `by_design` (see `classify_never`), an action never generated that is not absent by design fails the run.
    Without it, never-generated actions are only printed.
    """
    model_dir = os.path.abspath(model_dir)
    actions, source = actions_of(model_dir, actions_spec)
    unlabelled = unlabelled_of(model_dir, actions_spec, actions)
    if unlabelled:
        sys.exit(f"{source} has actions Generate.tla does not label: {unlabelled}")

    out = os.path.abspath(out)
    generate(model_dir, os.path.abspath(tla_jar), os.path.abspath(cm_jar), out, num, depth, seed, keys)
    variables = declared("VARIABLE", read(model_dir, actions_spec.split(":")[1]))
    variables |= declared("VARIABLE", read(model_dir, "Generate.tla"))
    counts, short = check(out, num, depth, variables)
    print(f"{num} behaviours of {depth} states, seed {seed}{note}, in {out}")
    for name, count in sorted(counts.items(), key=lambda kv: -kv[1]):
        print(f"  {name:24} {count}")
    never = sorted(actions - set(counts))
    missing = []
    if by_design is None:
        if never:
            print(f"never generated: {never}")
    else:
        expected, missing = classify_never(never, by_design)
        if expected:
            print("not generated, by design: " + ", ".join(f"{a} ({reason})" for a, reason in expected))
        if missing:
            print(f"never generated: {missing}")
    for s in short:
        print(f"SHORT {s}")
    return 1 if short or missing else 0


def key_value(text):
    key, sep, value = text.partition("=")
    if not sep or not key:
        raise argparse.ArgumentTypeError(f"expected key=value, got {text!r}")
    return key, value


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("model_dir")
    parser.add_argument("tla_jar")
    parser.add_argument("cm_jar")
    parser.add_argument("out")
    parser.add_argument("--actions", required=True, help="KIND:FILE[:OP], see the module docstring")
    parser.add_argument("--num", type=int, default=2000)
    parser.add_argument("--depth", type=int, default=20)
    parser.add_argument("--seed", type=int, default=7)
    parser.add_argument("--set", dest="keys", type=key_value, action="append", default=[],
                        help="a value for a {key} of Generate.cfg.in")
    args = parser.parse_args()
    keys = dict(args.keys)
    note = "".join(f", {k}={v}" for k, v in keys.items())
    sys.exit(run(args.model_dir, args.tla_jar, args.cm_jar, args.out, args.actions, args.num, args.depth, args.seed,
                 keys, note))


if __name__ == "__main__":
    main()
