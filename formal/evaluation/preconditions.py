"""Check that every guard the trace check rests on is exercised by a reject fixture, both ways.

Usage: python3 preconditions.py <tla2tools.jar> <CommunityModules-deps.jar>.  For each guard below (a precondition of an
action a line records, or a check a trace module adds, among them the point a silent step waits for), its reject fixture
under traces/reject must be rejected as the model stands and accepted once the guard is deleted: that shows the fixture
is the run the guard rules out, and that the check is not passing for some other reason. Exits non-zero when a guard is
not exercised.
"""
import os
import shutil
import sys
import tempfile

import trace_labels
import validate
from tracecheck import ACCEPTED, REJECTED, TOOL

here = os.path.dirname(os.path.abspath(__file__))
MODEL, TRACE = "Evaluation.tla", "EvaluationTrace.tla"
TIMED, TIMED_TRACE = "TimedCall.tla", "TimedCallTrace.tla"
FILES = (MODEL, TRACE, TIMED, TIMED_TRACE)


def without(name, text, fixture, file, new=""):
    return name, text, new, fixture, file


def unconditional(name, branch, fixture, file):
    """A branch of a CASE that asks nothing."""
    return name, branch, branch.split(" -> ")[0] + " -> TRUE", fixture, file


guards = [
    # Preconditions of the recorded actions of Evaluation.
    without("OpenTx: the fiber is between evaluations", "OpenTx(f) ==\n    /\\ Ready(f)\n",
            "tx-opened-during-a-read", MODEL, "OpenTx(f) ==\n"),
    without("OpenTx: a new transaction only outside one", "\\/ /\\ cur = None\n          /\\ \\E t",
            "second-transaction-inside-one", MODEL, "\\/ /\\ \\E t"),
    without("OpenTx: Reuse only inside one", "cur /= None                        \\* NestedPolicy.Reuse",
            "reuse-outside-a-transaction", MODEL, "TRUE                        \\* NestedPolicy.Reuse"),
    without("OpenCtx: the fiber is between evaluations", "Ready(f) /\\ budget.ctx < MaxCtx",
            "context-opened-during-a-read", MODEL, "budget.ctx < MaxCtx"),
    without("Fork: the parent is between evaluations", "Fork(p) ==\n    /\\ Ready(p)\n",
            "forked-during-a-read", MODEL, "Fork(p) ==\n"),
    without("Fork: the fiber was not forked before", "life[Step.child] = \"unborn\" /\\ ", "forked-twice", TRACE),
    without("Join: the joiner is between evaluations", "Join(f) ==\n    /\\ Ready(f)\n",
            "joined-during-a-read", MODEL, "Join(f) ==\n"),
    without("Join: the joined fiber was forked", " /\\ life[Step.child] /= \"unborn\"", "join-of-an-unforked-fiber",
            TRACE),
    without("EndFiber: the fiber runs", "EndFiber(f) ==\n    /\\ life[f] \\in {\"running\", \"unwinding\"} /\\ ",
            "fiber-ended-twice", MODEL, "EndFiber(f) ==\n    /\\ "),
    without("EndFiber: no evaluation under way", "ev[f].pc = \"Idle\" /\\ frames[f] = <<>>",
            "fiber-ended-during-a-read", MODEL, "frames[f] = <<>>"),
    without("EndFiber: no block open", " /\\ frames[f] = <<>>", "fiber-ended-inside-a-block", MODEL),
    without("Before: the stage is due", "    /\\ ev[f].pc = \"Before\"\n", "before-ran-twice", MODEL),
    without("After: the stage is due", "    /\\ ev[f].pc = \"After\"\n", "after-ran-twice", MODEL),
    without("ErrorDies: between the error stage and finallyAfter",
            "ev[f].pc = \"Finally\" /\\ ev[f].ran.e /= {} /\\ ev[f].ran.f = {} /\\ ", "error-died-after-finally",
            MODEL),
    without("Finally: the stage is due", "    /\\ ev[f].pc = \"Finally\"\n", "finally-ran-twice", MODEL),
    without("Done: the evaluation is over", "    /\\ ev[f].pc = \"Done\"\n", "read-ended-before-finally", MODEL),
    # Preconditions of the recorded actions of TimedCall.
    without("Enter: the call has started", "fiber[c] = \"started\" /\\ Fb(c, \"inProvider\")",
            "provider-entered-twice", TIMED, "Fb(c, \"inProvider\")"),
    without("Return: the call is in the provider", "fiber[c] = \"inProvider\" /\\ ~hung[c]",
            "provider-returned-twice", TIMED, "~hung[c]"),
    without("Release: the provider is hung", "Release(c) == hung[c] /\\ ", "provider-released-twice", TIMED,
            "Release(c) == "),
    # The points Evaluation's trace module checks.
    without("ContextMerged: the contexts were read", "ev[F].pc = \"Select\" /\\ ", "contexts-merged-after-the-lookup",
            TRACE),
    without("BeforeHooks: before is due", "ev[F].pc = \"Before\" /\\ ", "before-hooks-reached-again", TRACE),
    without("TransactionLookup: the lookup is due", "ev[F].pc = \"Lookup\" /\\ ", "lookup-reached-again", TRACE),
    without("StatusGate: the read missed", "ev[F].pc = \"Call\" /\\ ", "cache-hit-behind-the-gate", TRACE),
    without("AfterHooks: after is due", "ev[F].pc = \"After\" /\\ ", "after-hooks-on-an-error-code", TRACE),
    without("ErrorHooks: the error stage ran", "ev[F].ran.e /= {} /\\ ", "error-hooks-on-a-clean-answer", TRACE),
    without("FinallyAfter: finallyAfter is due", "ev[F].pc = \"Finally\" /\\ ", "finally-reached-after-it-ran",
            TRACE),
    without("Rejected: inside a transaction", "Current(F) /= None /\\ ", "rejected-outside-a-transaction", TRACE),
    without("SetEnd: the change has happened", "Step.target \\notin pend /\\ ", "old-value-after-the-change-returned",
            TRACE),
    without("End: no evaluation under way", "    /\\ \\A f \\in Fibers : ev[f].pc = \"Idle\"\n",
            "run-ends-during-a-read", TRACE),
    without("Closed: the block has closed", "    /\\ blk[F] \\notin {\"\", \"closing\"}\n", "context-used-after-its-block",
            TRACE),
    without("an entry: none recorded", "THEN ent[t] = <<>>", "recorded-entry-missing", TRACE, "THEN TRUE"),
    without("an entry: its value", "ELSE ent[t][1].val = Step.val", "entry-with-another-value", TRACE, "ELSE TRUE"),
    without("an entry: error-coded or not", "         /\\ ent[t][1].err = (Step.coded = 1)\n",
            "clean-entry-shown-as-coded", TRACE),
    without("Observe: inTransaction", "    /\\ (Current(F) /= None) = (Step.intx = 1)\n",
            "no-transaction-inside-a-block", TRACE),
    without("Observe: no entries outside a transaction", "THEN Step.present = 0 ELSE EntryFits",
            "entry-outside-a-transaction", TRACE, "THEN TRUE ELSE EntryFits"),
    # What the stages were given.
    without("Before: the hooks that ran", "    /\\ ev'[F].ran.b = SetOf(Step.hooks)\n", "before-skips-a-hook", TRACE),
    without("Before: their order", "    /\\ Ascending(Step.hooks)\n", "before-runs-downwards", TRACE),
    without("Before: a dying hook ends the evaluation",
            "    /\\ Ascending(Step.hooks)\n    /\\ budget'.defect = budget.defect + Step.died\n",
            "evaluation-went-on-past-a-dying-before", TRACE, "    /\\ Ascending(Step.hooks)\n"),
    without("Before: the context levels", "    /\\ ev[F].levels = <<Step.g, Step.c>>\n",
            "context-level-before-it-was-set", TRACE),
    without("Before: the scoped context", "    /\\ ev[F].ctx = Step.s\n", "scoped-context-not-seen", TRACE),
    without("After: the hooks that ran", "    /\\ ev'[F].ran.a = SetOf(Step.hooks)\n", "after-skips-a-hook", TRACE),
    without("After: their order",
            "ran.a = SetOf(Step.hooks)\n    /\\ Descending(Step.hooks)\n", "after-runs-upwards", TRACE,
            "ran.a = SetOf(Step.hooks)\n"),
    without("After: a dying hook ends the evaluation",
            "    /\\ budget'.defect = budget.defect + Step.died\n    /\\ ev[F].val = Step.val\n",
            "evaluation-went-on-past-a-dying-after", TRACE, "    /\\ ev[F].val = Step.val\n"),
    without("After: the value served", "    /\\ ev[F].val = Step.val\n", "after-given-another-value", TRACE),
    without("Errors: the hooks that ran", "    /\\ ev[F].ran.e = SetOf(Step.hooks)\n", "error-skips-a-hook", TRACE),
    without("Errors: their order", "ran.e = SetOf(Step.hooks)\n    /\\ Descending(Step.hooks)\n",
            "error-runs-upwards", TRACE, "ran.e = SetOf(Step.hooks)\n"),
    without("Errors: the error's code", "    /\\ CodeFits(ev[F].orig, Step.code)\n", "error-given-another-code", TRACE),
    without("Finally: the hooks that ran", "    /\\ ev'[F].ran.f = SetOf(Step.hooks)\n", "finally-skips-a-hook", TRACE),
    without("Finally: their order", "ran.f = SetOf(Step.hooks)\n    /\\ Descending(Step.hooks)\n",
            "finally-runs-upwards", TRACE, "ran.f = SetOf(Step.hooks)\n"),
    unconditional("Finally: nothing for a call with no answer", "det = \"None\" -> Step.present = 0",
                  "details-for-a-call-with-no-answer", TRACE),
    unconditional("Finally: the answer", "det = \"ok\" -> Step.present = 1 /\\ Step.code = \"\" /\\ e.val = Step.val",
                  "finally-given-another-value", TRACE),
    unconditional("Finally: an error-coded answer",
                  "det = \"coded\" -> Step.present = 1 /\\ CodeFits(\"coded\", Step.code)",
                  "no-details-for-a-coded-answer", TRACE),
    unconditional("Finally: the code of the served default", "OTHER -> Step.present = 1 /\\ Step.code = det",
                  "finally-given-another-code-after-a-defect", TRACE),
    # What the caller got.
    unconditional("EvalEnd: a clean value",
                  "Step.exit = \"success\" /\\ Step.code = \"\" -> e.out = \"ok\" /\\ e.val = Step.val",
                  "served-a-value-the-provider-never-had", TRACE),
    unconditional("EvalEnd: an absorbed failure",
                  "Step.exit = \"success\" -> e.out \\in Failures \\cup {\"died\"} /\\ CodeFits(e.out, Step.code)",
                  "code-on-a-clean-total-read", TRACE),
    unconditional("EvalEnd: a failure", "Step.exit = \"failure\" -> e.out \\in Failures /\\ CodeFits(e.out, Step.code)",
                  "failure-of-a-cached-read", TRACE),
    unconditional("EvalEnd: a defect", "Step.exit = \"die\" -> e.out = \"died\"", "defect-of-a-cached-read", TRACE),
    unconditional("EvalEnd: an interruption", "OTHER -> e.out = \"interrupted\"", "interrupted-read-nobody-interrupted",
                  TRACE),
    without("EvalEnd: the reason Cached", "    /\\ CachedFits(ev[F])\n", "a-miss-reported-as-cached", TRACE),
    without("TxBegin: a new transaction or the enclosing one",
            "       /\\ fr.k = IF Step.reuse = 1 THEN \"reuse\" ELSE \"tx\"\n", "new-transaction-recorded-as-reused",
            TRACE),
    without("TxBegin: the override", "ELSE (fr.t \\in OvTxs) = (Step.ov = 1)", "override-in-the-wrong-transaction",
            TRACE, "ELSE TRUE"),
    # The silent steps of Evaluation: what each waits for.
    without("Start: the kind asked for", " /\\ ev'[f].kind = want[f]", "cache-hit-across-kinds", TRACE),
    without("Record: after GateRechecked",
            "          \\/ /\\ phase[f] = \"rechecked\" \\/ (phase[f] = \"lookup\" /\\ ev[f].t \\in OvTxs)\n"
            "             /\\ Record(f)", "answer-cached-before-it-arrived", TRACE, "          \\/ /\\ Record(f)"),
    without("Close: once the body has ended", "blk[f] = \"closing\" /\\ Close(f)", "closed-before-the-body-ended",
            TRACE, "blk[f] # \"ctx\" /\\ Close(f)"),
    without("Interrupt: a caller that was sent one", "f \\in intr /\\ ", "interrupted-read-nobody-interrupted",
            TRACE),
    without("ChangeFlag: a change under way", "\"flag\" \\in pend /\\ ", "new-value-before-the-change", TRACE),
    without("MoveHook: a change under way", "Tiers[k] \\in pend /\\ ", "hooks-gone-before-the-change", TRACE),
    without("SetLevel: a change under way", "Levels[k] \\in pend /\\ ", "context-set-without-a-write", TRACE),
    without("FlipType: a change under way", "Types[k] \\in pend /\\ ", "type-refused-before-the-change", TRACE),
    without("TearDownHooks: a teardown under way", "\"teardown\" \\in pend /\\ TearDownHooks",
            "hooks-cleared-before-the-teardown", TRACE, "TearDownHooks"),
    # TimedCall's trace module.
    without("CallStarting: before the call starts", "fiber[C] = \"forked\" /\\ ", "call-started-again", TIMED_TRACE),
    without("CallForked: the call was not given up first", "state[C] = \"Running\" /\\ ", "skipped-call-forked",
            TIMED_TRACE),
    without("CallReturned: the caller has its outcome", "caller[C] \\in Gone /\\ ",
            "call-returned-before-the-provider", TIMED_TRACE),
    unconditional("CallEnd: a timeout", "Step.why = \"timeout\" -> caller[C] = \"left\"",
                  "timeout-reported-for-an-answered-call", TIMED_TRACE),
    unconditional("CallEnd: a rejection", "Step.why = \"rejected\" -> caller[C] = \"rejected\"",
                  "rejection-reported-under-the-cap", TIMED_TRACE),
    unconditional("CallEnd: an interruption", "Step.exit = \"interrupt\" -> caller[C] \\in {\"left\", \"answered\"}",
                  "interrupt-of-a-rejected-call", TIMED_TRACE),
    unconditional("CallEnd: an answer", "OTHER -> caller[C] = \"answered\"", "value-served-by-a-timed-out-call",
                  TIMED_TRACE),
    without("Abandoned: the count", "Count == Step.n = count /\\ ", "answered-call-counted", TIMED_TRACE, "Count == "),
    without("End: every call is over",
            "    /\\ \\A c \\in Calls : fiber[c] \\in {\"none\", \"ended\"} /\\ caller[c] \\in Gone \\cup {\"idle\"}\n",
            "run-ends-with-a-call-in-the-provider", TIMED_TRACE),
    without("End: the count", "    /\\ Step.n = count\n", "run-ends-with-a-call-counted", TIMED_TRACE),
    # The silent steps of TimedCall.
    without("StartCall: after CallStarting", "ph[c] = \"starting\" /\\ StartCall(c)", "forked-without-starting",
            TIMED_TRACE, "StartCall(c)"),
    without("Timeout: the timer may have fired", "c \\in due /\\ ", "timeout-without-its-timer", TIMED_TRACE),
    without("Interrupt: a caller that was sent one", "c \\in intr /\\ ", "caller-gone-before-its-interrupt",
            TIMED_TRACE),
]


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    unexercised = []
    for name, old, new, fixture, file in guards:
        spec = open(os.path.join(here, file)).read()
        if spec.count(old) != 1:
            sys.exit(f"{name}: its text no longer occurs exactly once in {file}")
        actions = trace_labels.labels(trace_labels.read(os.path.join(here, "traces", "reject", fixture + ".ndjson")))
        validate.here = here
        baseline, why, _ = validate.check(tla_jar, cm_jar, actions)
        if baseline == TOOL:
            sys.exit(f"reject/{fixture}: {why}")
        if baseline != REJECTED:
            sys.exit(f"reject/{fixture}: {baseline} by the model as it stands, so it shows nothing")
        with tempfile.TemporaryDirectory() as d:
            for f in FILES:
                shutil.copy(os.path.join(here, f), d)
            with open(os.path.join(d, file), "w") as f:
                f.write(spec.replace(old, new))
            validate.here = d
            verdict, why, _ = validate.check(tla_jar, cm_jar, actions)
        if verdict == TOOL:
            sys.exit(f"reject/{fixture} without {name}: {why}")
        ok = verdict == ACCEPTED
        print(f"{name}: {'exercised by' if ok else 'NOT exercised by'} reject/{fixture} ({verdict})", flush=True)
        if not ok:
            unexercised.append(name)
    used = {g[3] for g in guards}
    unused = sorted(f[:-7] for f in os.listdir(os.path.join(here, "traces", "reject")) if f[:-7] not in used)
    if unused:
        print("fixtures no guard names (rejected by --selftest only): " + ", ".join(unused))
    if unexercised:
        sys.exit("not exercised: " + ", ".join(unexercised))
    print(f"{len(guards)} guards exercised")


if __name__ == "__main__":
    main()
