"""Turn a recorded run of one multi-provider chain into the records MultiProviderTrace.tla reads.

Input: ndjson lines {"seq": n, "point": "<name>", "arg": "", ...}, possibly out of order (several threads record).
The run has a Begin line with the chain's `members` and whether one is listed `twice`, is a `nested` chain or `stated`
its own status; then the chain's probe points (LifecycleProbe.Point, `Chain...`) and a Deliver line per event its owner
received; and an End line with what the test observed: the chain's `status`, the last status its owner was told
(`owner`, "" for none), per member whether it is `up` and how often its `shutdown()` was called ("" when not observed),
and `unmodelled`, a reason the recorder itself found.
Output: a list of records {"action": name, ...}, each with the constants of the run, or a string, the reason the model
does not cover the run. A run without its Begin or End line raises ValueError: the recording is broken.
formal/multiprovider/trace-map.md has the map.
"""
import json
import sys

FLAGS = ("joined", "kept", "refused", "ok", "ends", "failed", "again", "interrupted", "returned", "round", "due")
POINTS = ("ChainBegin", "ChainAttached", "ChainNotAttached", "ChainMemberStart", "ChainMemberReturned",
          "ChainMemberNoted", "ChainInitEnd", "ChainClaim", "ChainMemberShutdown", "ChainLanesClosed",
          "ChainShutdownReturned", "ChainEvent", "ChainEmit", "Deliver")


MAX_MEMBERS = 3


def labels(records):
    records = sorted(records, key=lambda r: r["seq"])
    begins = [r for r in records if r["point"] == "Begin"]
    if len(begins) != 1:
        raise ValueError(f"the run has {len(begins)} Begin markers")
    ends = [r for r in records if r["point"] == "End"]
    if len(ends) != 1:
        raise ValueError(f"the run has {len(ends)} End markers")
    begin, end = begins[0], ends[0]
    n = int(begin["members"])
    if end.get("unmodelled"):
        return end["unmodelled"]
    if n == 0:
        return "a chain with no members"
    if begin.get("twice") == "true":
        return "a member listed twice"
    if begin.get("nested") == "true":
        return "a nested chain"
    if begin.get("stated") == "true":
        return "a member that states its own status"
    # The search grows with every order the members can start in: eleven members are undecided after five minutes.
    if n > MAX_MEMBERS:
        return f"a chain of more than {MAX_MEMBERS} members"
    steps = [r for r in records if r["point"] in POINTS]
    if any("FATAL" in (r.get("kind"), r.get("status")) for r in steps + [end]):
        return "a member reported FATAL"
    if not any(r["point"] == "ChainBegin" for r in steps):
        return "never initialized"
    if any(r["point"] == "ChainClaim" and r["cycle"] == "0" for r in steps):
        return "a shutdown() before the first initialize()"

    claims = [r for r in steps if r["point"] == "ChainClaim"]
    failed = [r for r in claims if r["failed"] == "true"]
    common = {
        "members": n,
        "inits": sum(r["point"] == "ChainBegin" for r in steps),
        "shuts": sum(r["failed"] == "false" and r["again"] == "false" for r in claims),
        "events": sum(r["point"] == "ChainEvent" for r in steps),
        "fails": len(failed) + sum(r["point"] == "ChainMemberReturned" and r["ok"] == "false" for r in steps),
        "interrupts": len(failed),
    }

    out = []
    for r in steps:
        record = {"action": r["point"]}
        for key in ("kind", "status"):
            if key in r:
                record[key] = r[key]
        if "cycle" in r:
            record["cycle"] = int(r["cycle"])
        if "member" in r:
            record["member"] = int(r["member"]) + 1
        for key in FLAGS:
            if key in r:
                record[key] = r[key] == "true"
        if r["point"] == "ChainClaim":
            record["members"] = [int(m) + 1 for m in r["members"].split(",") if m]
        out.append(record)

    def observed(text, value):
        cells = text.split(",")
        if len(cells) != n:
            raise ValueError(f"End observes {len(cells)} members of {n}")
        return [value(c) if c else -1 for c in cells]

    out.append({"action": "End", "status": end["status"], "owner": end["owner"],
                "up": observed(end["up"], lambda c: 1 if c == "true" else 0),
                "shutdowns": observed(end["shutdowns"], int)})
    # `members` is the claim's list on a claim, the chain's size elsewhere: the constants go under their own key.
    for record in out:
        record["run"] = common
    return out


def read(path):
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


if __name__ == "__main__":
    print(labels(read(sys.argv[1])))
