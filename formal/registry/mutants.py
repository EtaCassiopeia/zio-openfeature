"""Put each ownership bug back into the registry model and check that each property named for it catches it.

Usage: python3 mutants.py <path to tla2tools.jar>.  Exits non-zero when a named property does not catch its mutant.
"""
import os, re, subprocess, sys, tempfile

here = os.path.dirname(os.path.abspath(__file__))
spec = open(os.path.join(here, 'Registry.tla')).read()
cfg = open(os.path.join(here, 'Registry.cfg')).read()

# Create's refusals up to the release of the semaphore: the text that tells its guards from SwapStart's.
BUILD_CLAIMS = ("    /\\ ~SwappedOffUnheld(p) /\\ ~ReplacedUnheld(p)\n"
                "    \\* One whose shutdown the SDK has decided and not yet run is refused too (ManagedProvider.oweSdkShutDown).\n"
                "    /\\ p \\notin queued\n    /\\ lock' = None\n")

# Each mutant names the properties it exists to exercise, and each is checked alone: a mutant usually breaks several,
# and with several in one run TLC reports whichever its workers reach first.  A property not named may break as well.
mutants = {
    # A non-owner's close tears the API down: siblings lose their provider (the slot of a closed sibling is empty before
    # the owner closes), and the owner shuts it down again.
    'a non-owner tears the API down': (
        ('ClosedNonOwnerKeepsSlot', 'SiblingsUnaffected'), [
        ("    /\\ phase' = [phase EXCEPT ![i] = \"closed\"]\n"
         "    /\\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,\n"
         "                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>",
         "    /\\ phase' = [phase EXCEPT ![i] = \"closed\"]\n"
         "    /\\ bound' = [d \\in Domains |-> None]\n"
         "    /\\ registered' = {}\n"
         "    /\\ userOwned' = {}\n"
         "    /\\ shuts' = [p \\in Providers |-> shuts[p] + (IF p \\in registered THEN 1 ELSE 0)]\n"
         "    /\\ by' = [p \\in Providers |-> IF p \\in registered THEN \"sdk\" ELSE by[p]]\n"
         "    /\\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced >>")]),
    # A domain client shuts its own provider down when it closes: a sibling sharing it loses it, and the owner shuts
    # it down again.
    'a domain client shuts its provider down directly': (
        ('RegisteredNotShutDown', 'ForeignNeverShutByLibrary', 'SharedShutDownOnce'), [
        ("    /\\ phase' = [phase EXCEPT ![i] = \"closed\"]\n"
         "    /\\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,\n"
         "                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>",
         "    /\\ phase' = [phase EXCEPT ![i] = \"closed\"]\n"
         "    /\\ shuts' = [shuts EXCEPT ![bound[domainOf[i]]] = @ + 1]\n"
         "    /\\ by' = [by EXCEPT ![bound[domainOf[i]]] = \"library\"]\n"
         "    /\\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced >>")]),
    # A non-owner's close retires its siblings, as only the owner's may.
    'a non-owner retires its siblings': (
        ('SiblingsUnaffected',), [
        ("    /\\ phase' = [phase EXCEPT ![i] = \"closed\"]\n"
         "    /\\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,\n"
         "                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>",
         "    /\\ phase' = [j \\in Instances |-> IF phase[j] = \"open\" THEN \"closed\" ELSE phase[j]]\n"
         "    /\\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,\n"
         "                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>")]),
    # getClient looks the domain up and inserts its promise without the semaphore: two callers build two clients.
    'getClient without the semaphore': (
        ('OneInstancePerDomain',), [
        ("    /\\ lock = None\n"
         "    /\\ ~\\E j \\in Instances : Holds(j, d)\n"
         "    /\\ lock' = i\n",
         "    /\\ ~\\E j \\in Instances : Holds(j, d) /\\ phase[j] # \"checking\"\n"
         "    /\\ lock' = lock\n"),
        ("    /\\ phase[i] = \"checking\"\n    /\\ lock = i\n    /\\ own => owner = None\n",
         "    /\\ phase[i] = \"checking\"\n    /\\ own => owner = None\n"),
        ("    /\\ p \\notin queued\n    /\\ lock' = None\n",
         "    /\\ p \\notin queued\n    /\\ lock' = lock\n")]),
    # The rollback of a failed swap shuts the failed provider down although a live sibling is bound to it.
    'the library shuts a provider a sibling holds on rollback': (
        ('LiveSiblingKeepsProvider',), [
        ("                ELSE p \\in registered /\\ LibraryShuts(i, p)\n",
         "                ELSE p \\in registered\n")]),
    # The rollback of a failed swap leaves the provider to the SDK, which skips one another slot holds: a sibling that
    # failed on it and deferred to this instance is left with nobody to shut it down.
    'a rollback leaves a failed sibling\'s wrapper to the SDK': (
        ('FailedWrapperNotAbandoned',), [
        ("                ELSE p \\in registered /\\ LibraryShuts(i, p)\n",
         "                ELSE FALSE\n")]),
    # A failed build or an init deadline shuts down whatever the instance holds, a provider the user registered included.
    'a failure shuts down a provider the user registered': (
        ('UserProviderNeverShutByLibrary',), [
        ("    /\\ p \\notin userOwned\n    /\\ \\A j", "    /\\ \\A j")]),
    # The same for the library's own wrapper while a sibling on another domain is bound to it.
    'a failure shuts down a wrapper a live sibling is bound to': (
        ('LiveSiblingKeepsProvider',), [
        ("    /\\ \\A j \\in Instances \\ {i} : ~(Live(j) /\\ bound[domainOf[j]] = p /\\ failedOn[j] # p)\n", "")]),
    # A failure defers to a sibling that has failed on the provider too: with no owner, nothing ever shuts it down.
    'failures defer to each other': (
        ('FailedWrapperNotAbandoned',), [
        (" = p /\\ failedOn[j] # p)\n", " = p)\n")]),
    # The registry's finalizer shuts the API down without retiring its clients first (ApiInstances.retireAll dropped):
    # an instance on the API answers after the API is gone.
    'the registry closes without retiring its clients': (
        ('ClosedApiServesNone',), [
        ("    /\\ RetireAll\n    /\\ ShutApi({q \\in leftBehind",
         "    /\\ phase' = phase\n    /\\ ShutApi({q \\in leftBehind")]),
    # The registry's close shuts down every provider it ever bound, not the API's registered ones: one a swap or a
    # failure shut down already is shut down again.
    'the registry\'s close shuts a provider down twice': (
        ('SharedShutDownOnce',), [
        ("    /\\ RetireAll\n    /\\ ShutApi({q \\in leftBehind : q \\in registered /\\ q \\notin ApiShuts})\n",
         "    /\\ RetireAll\n"
         "    /\\ apiOpen' = FALSE\n"
         "    /\\ bound' = [d \\in Domains |-> None]\n"
         "    /\\ registered' = {}\n"
         "    /\\ userOwned' = {}\n"
         "    /\\ shuts' = [p \\in Providers |-> shuts[p] + (IF p \\in everBound THEN 1 ELSE 0)]\n"
         "    /\\ by' = [p \\in Providers |-> IF p \\in everBound THEN \"sdk\" ELSE by[p]]\n"
         "    /\\ queued' = {}\n")]),
    # The registry's close does not wait for a swap in flight (a retirement that skips the swap lock): the swap settles
    # on a dead API, and its rollback binds a provider nothing will shut down.
    'the registry closes during a swap': (
        ('SharedShutDownOnce',), [
        ("    /\\ owner = None\n    /\\ swapping = {}\n", "    /\\ owner = None\n")]),
    # A live client's promise is evicted (a client a caller got, or a build still running, removed from the map): the
    # next getClient builds a second client for the domain.
    'a live client\'s promise is evicted': (
        ('OnlyFailedBuildsEvicted',), [
        ("Evict(i) ==\n    /\\ phase[i] = \"failed\"\n",
         "Evict(i) ==\n    /\\ phase[i] \\in {\"failed\", \"open\"}\n")]),
    # A registry client's timed-out swap whose new provider then fails leaves the provider it replaced running: the
    # registry's close does not release it (FeatureFlagRegistry.releaseLeftBehind dropped, as before it existed), and
    # the API's shutdown cannot reach a provider no slot holds.
    'a registry client\'s timed-out swap leaves the provider it replaced running': (
        ('SharedShutDownOnce',), [
        ("    /\\ ShutApi({q \\in leftBehind : q \\in registered /\\ q \\notin ApiShuts})\n",
         "    /\\ ShutApi({})\n")]),
    # A non-owner's timed-out swap on an API an instance owns whose new provider then fails leaves the provider it
    # replaced running: the owner's close does not release it (ApiInstances.releaseLeftBehind dropped from its close).
    'a non-owner\'s timed-out swap leaves the provider it replaced running': (
        ('SharedShutDownOnce',), [
        ("    /\\ ShutApi({q \\in orphans : q \\in registered} \\cup {q \\in leftBehind : q \\in registered /\\ q \\notin ApiShuts})\n",
         "    /\\ ShutApi({q \\in orphans : q \\in registered})\n")]),
    # A registry closed while a retry with another provider is still initializing, whose initialize() then fails, leaves
    # the provider the retry replaced running: the close interrupts the retry before its release, and the API's
    # shutdown reaches no provider a slot does not hold.
    'a registry close during a retry with another provider leaves the replaced one running': (
        ('SharedShutDownOnce',), [
        ("    /\\ leftBehind' = IF bound[d] \\notin {None, p} THEN leftBehind \\cup {bound[d]} ELSE leftBehind\n",
         "    /\\ leftBehind' = leftBehind\n")]),
    # An owner's timed-out swap records no orphan, as a non-owner's: when the new provider fails, nothing shuts the
    # previous one down.
    'an owner\'s timed-out swap records no orphan': (
        ('SharedShutDownOnce',), [
        ("    /\\ orphans' = IF owner = i /\\ ~HeldVisibly(q) THEN orphans \\cup {q} ELSE orphans\n",
         "    /\\ orphans' = orphans\n")]),
    # The orphan list shuts down a provider of the user's a slot the library can see holds, when the new provider fails.
    'an orphan the user\'s slot holds is shut down': (
        ('UserProviderNeverShutByLibrary', 'RegisteredNotShutDown'), [
        ("               ELSE {q \\in waiting \\cap orphans : q \\in registered /\\ ~HeldVisibly(q)}\n",
         "               ELSE {q \\in waiting \\cap orphans : q \\in registered}\n"),
        ("    /\\ orphans' = IF owner = i /\\ ~HeldVisibly(q) THEN orphans \\cup {q} ELSE orphans\n",
         "    /\\ orphans' = IF owner = i THEN orphans \\cup {q} ELSE orphans\n")]),
    # A build binds a provider whose initialize() a timed-out build left running and no slot holds (the binding's refusal
    # dropped): the SDK registers it anew and calls initialize() again alongside the running call.
    'a build binds a provider still initializing that no slot holds': (
        ('OneInitializeAtATime',), [
        (f"    /\\ p \\notin pending /\\ ~Waiting(p)\n{BUILD_CLAIMS}",
         f"    /\\ (p \\in pending => SlotsOf(p) = {{}}) /\\ ~Waiting(p)\n{BUILD_CLAIMS}")],
        # A build that timed out, a retry replacing it, and a third build on its provider: three instances.
        {'Instances': '{i1, i2, i3}', 'MaxSwaps': '0', 'Branches': '{"retryTimeout"}'}),
    # A retry with another provider binds over one a swap in flight is moving off (the build's claim dropped,
    # ProviderRegistration.claimReplaced): the SDK queues that provider's shutdown behind the retry, which the swap's
    # rollback then binds again under a new state manager.  A retry, a swap and the default slot: three instances.
    'a retry with another provider takes no claim on the provider it replaces': (
        ('SwapOffNotQueued',), [
        ("          /\\ ~MovingOff(bound[d])\n", "")],
        {'Instances': '{i1, i2, i3}', 'MaxSwaps': '1', 'Branches': '{"retryTimeout"}'}),
    # A swap off a provider a retry with another provider replaced, still building (the swap's check of the build's
    # claim dropped): its rollback binds the provider again under a new state manager, which the retry's queued
    # shutdown closes.
    'a swap off a provider a retry replaced is let through': (
        ('SwapOffNotQueued',), [
        ("    /\\ bound[d] \\notin pending\n    /\\ ~MovingOff(bound[d])\n    /\\ swapping' = swapping \\cup {i}\n",
         "    /\\ bound[d] \\notin pending\n    /\\ ~\\E j \\in swapping : prior[j] = bound[d]\n    /\\ swapping' = swapping \\cup {i}\n")],
        {'Instances': '{i1, i2, i3}', 'MaxSwaps': '1', 'Branches': '{"retryTimeout"}'}),
    # The orphan list counts only a provider of the user's as held by a slot: an owner's timed-out swap off its wrapper
    # shuts it down under the sibling that still serves it, whether the new provider then fails or initializes.
    'an orphan a sibling\'s slot holds is shut down': (
        ('RegisteredNotShutDown',), [
        ("HeldVisibly(p) == bound[Default] = p \\/ Visible(p)\n",
         "HeldVisibly(p) == p \\in userOwned /\\ (bound[Default] = p \\/ Visible(p))\n")]),
    # A retry with another provider fails too, and the domain's previous failed client releases the provider it replaced
    # although another domain's slot still holds it for its own retry (the slot check dropped from ReleaseShuts).  Two
    # domains failing on one provider and a retry: three instances.
    'a retry\'s failed replacement releases a provider another slot holds': (
        ('ReplacedReleaseSparesSlotted',), [
        ("ReleaseShuts(i, p) == LibraryShuts(i, p) /\\ SlotsOf(p) = {}\n", "ReleaseShuts(i, p) == LibraryShuts(i, p)\n")],
        {'Instances': '{i1, i2, i3}', 'MaxSwaps': '0', 'Branches': '{"retryTimeout"}'}),
    # A swap returns before the SDK's task has shut the provider it replaced down, and a swap binds that provider again:
    # the late shutdown closes it while it serves (the owed mark ignored, ApiInstances.shutdownQueued).
    'a swap binds a provider the SDK has still to shut down': (
        ('SwapNeverBindsQueuedUnheld', 'QueuedNotServed'), [
        ("    /\\ p \\notin queued\n    /\\ bound[d] \\notin pending\n", "    /\\ bound[d] \\notin pending\n")]),
    # The same for a build (ProviderRegistration.refuseSwappedOff ignoring the mark).
    'a build binds a provider the SDK has still to shut down': (
        ('BuildNeverBindsQueuedUnheld', 'QueuedNotServed'), [
        ("    /\\ p \\notin queued\n    /\\ lock' = None\n", "    /\\ lock' = None\n")]),
    # The same for a rollback, whose old provider a sibling's failed swap has rolled back off.
    'a rollback binds a provider the SDK has still to shut down': (
        ('RollbackNeverBindsQueuedUnheld', 'QueuedNotServed'), [
        ("    /\\ old \\notin queued\n    /\\ swapping' = swapping \\ {i}\n", "    /\\ swapping' = swapping \\ {i}\n")]),
    # A layer is built between the owner's retirement of its siblings and its API shutdown (ApiInstances.whileTearingDown
    # dropped): nothing retires it, and it stays live on an API that is gone.
    'a build registers while the owner tears the API down': (
        ('ClosedApiServesNone',), [
        ("    /\\ ~tearingDown\n    \\* A provider whose initialize()", "    \\* A provider whose initialize()")]),
    # An instance whose API was torn down tears it down again when its scope closes (ApiInstances.markTornDown dropped):
    # it retires the layers built on the reused API, and shuts their providers down.
    'a stale instance\'s close tears the reused API down again': (
        ('StaleCloseSparesReusedApi',), [
        ("    /\\ stale' = stale \\ {i}\n"
         "    /\\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,\n"
         "                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>\n"
         "    /\\ UNCHANGED timeoutVars\n"
         "    /\\ UNCHANGED << queued, tearingDown >>\n",
         "    /\\ stale' = stale \\ {i}\n"
         "    /\\ swapping = {} /\\ deciding = {} /\\ lock = None\n"
         "    /\\ RetireAll\n"
         "    /\\ ShutApi({})\n"
         "    /\\ owner' = None\n"
         "    /\\ UNCHANGED << domainOf, lock, swapping, swaps, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced >>\n"
         "    /\\ UNCHANGED timeoutVars\n"
         "    /\\ UNCHANGED tearingDown\n")]),
}


def mutate(name, edits):
    mutated = spec
    for old, new in edits:
        if mutated.count(old) != 1:
            sys.exit(f'{name}: the mutation no longer applies to Registry.tla; update mutants.py')
        mutated = mutated.replace(old, new)
    return mutated


def only(prop, constants=None):
    """The configuration with `prop` as its one invariant or property, and `constants` overriding the configuration's."""
    section = 'PROPERTIES' if prop in cfg.split('PROPERTIES')[1] else 'INVARIANTS'
    head = cfg.split('INVARIANTS')[0]
    for name, value in (constants or {}).items():
        head, n = re.subn(rf'^(\s*{name} = ).*$', lambda m: m.group(1) + value, head, flags=re.M)
        if n != 1:
            sys.exit(f'{name} is not a constant of the configuration; update mutants.py')
    return f"{head}{section}\n    {prop}\n"


def tlc(mutated, config):
    with tempfile.TemporaryDirectory() as d:
        open(os.path.join(d, 'Registry.tla'), 'w').write(mutated)
        open(os.path.join(d, 'Registry.cfg'), 'w').write(config)
        args = ['java', '-XX:+UseParallelGC', '-cp', jar, 'tlc2.TLC', '-workers', 'auto', '-deadlock',
                '-config', 'Registry.cfg', 'Registry.tla']
        return subprocess.run(args, cwd=d, capture_output=True, text=True).stdout


if len(sys.argv) != 2:
    sys.exit(__doc__)
jar = os.path.abspath(sys.argv[1])
missed = []
for name, (props, edits, *constants) in mutants.items():
    mutated = mutate(name, edits)
    for prop in props:
        out = tlc(mutated, only(prop, *constants))
        if re.search(r'(?:Invariant|Action property|Temporal propert\w+)\b.* (?:is|was|were) violated', out):
            print(f'{name}: caught by {prop}')
        else:
            print(f'{name}: NOT CAUGHT by {prop}\n{out[-600:]}')
            missed.append(name)
sys.exit(1 if missed else 0)
