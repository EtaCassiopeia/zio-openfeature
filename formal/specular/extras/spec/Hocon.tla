------------------------------- MODULE Hocon -------------------------------
(***************************************************************************)
(* Module B of the modeling brief: one HoconProvider built by apply(path), *)
(* reload() calls that load through Typesafe Config's cache, other loads   *)
(* through the same cache, and evaluations of one flag.                    *)
(*                                                                         *)
(* One action is one atomic step of one thread.  A file version stands for *)
(* the content of the one flag that the evaluations read; the system       *)
(* properties have a version of their own, for an override of another key. *)
(* The variables are declared and explained in module State.               *)
(*                                                                         *)
(* Code cited as FILE:line, commit f5621196, Typesafe Config 1.4.10 and    *)
(* Java SDK 1.23.0:                                                        *)
(*   HP   extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala *)
(*   CF   ConfigFactory.java                                               *)
(*   CI   impl/ConfigImpl.java                                             *)
(*   SC   impl/SimpleConfig.java                                           *)
(*   CL   OpenFeatureClient.java                                           *)
(***************************************************************************)
EXTENDS State, Naturals, FiniteSets

CONSTANTS
    Reloads,         \* calls of reload()
    Others,          \* loads of application code or of a second provider through the same cache: they install nothing here
    HEvals,          \* evaluations of the flag
    Contents         \* what a new file version may hold:
                     \*   "value"         the flag, with the type the getter asks for
                     \*   "retyped"       the flag, with another type
                     \*   "null"          the flag set to null
                     \*   "absent"        no such flag: gone, its whole block gone, or the file empty
                     \*   "scalarParent"  the flag's parent is a scalar or a list
                     \*   "badBlock"      the file parses, but the provider's block is not an object
                     \*   "broken"        the file does not parse

-----------------------------------------------------------------------------
(* Helpers *)

Loaders == Reloads \cup Others

\* A loaded config: the file version, the content of the flag in it, and the version of the overrides.
Config(f, pv) == [fv |-> f.v, fc |-> f.c, pv |-> pv]
NoConfig      == [fv |-> 0, fc |-> "none", pv |-> 0]
FirstFile     == [v |-> 0, c |-> "value"]
FirstConfig   == Config(FirstFile, 0)

\* extract (HP:232): a missing block is an empty config, but a block that is not an object makes getConfig throw, after
\* the load itself has succeeded and has been cached.
Extracts(c) == c.fc # "badBlock"

Answer(code, v) == [code |-> code, v |-> v]
NoAnswer        == Answer("none", 0)

\* present (HP:98-100): hasPath is false for a null (SC:103-106) and for a path through a scalar.
Present(c) == c.fc \in {"value", "retyped"}

\* A typed read of one config (HP:49-54, HP:65, HP:124).  WrongType becomes TYPE_MISMATCH (HP:52).  Missing and its
\* subclass Null are not translated: they leave the getter, and the SDK answers GENERAL (CL:224-232).
TypedRead(c) ==
    CASE c.fc = "value"                        -> Answer("VALUE", c.fv)
      [] c.fc \in {"retyped", "scalarParent"}  -> Answer("TYPE_MISMATCH", 0)  \* SC:166-168; for a parent, SC:181-183
      [] c.fc \in {"null", "absent"}           -> Answer("GENERAL", 0)        \* SC:144-150; SC:160-161

\* What a getter answers when both of its reads find the same config.
OwnAnswer(c) == IF Present(c) THEN TypedRead(c) ELSE Answer("FLAG_NOT_FOUND", 0)     \* HP:115-116, HP:123-126

NewHoconEval == [pc |-> "idle", allowed |-> {}, answer |-> NoAnswer]

\* The provider has just been built: the JVM's first load is in the cache, and in configRef (HP:231-234).
HoconInit ==
    /\ file = FirstFile /\ prop = 0
    /\ snap = [by |-> "none", pv |-> 0]
    /\ cacheTok = "none" /\ cacheLoad = FirstConfig /\ cacheLock = "none"
    /\ rPc = [r \in Loaders |-> "idle"]
    /\ copy = [r \in Loaders |-> 0]
    /\ parsed = [r \in Loaders |-> FirstFile]
    /\ over = [r \in Loaders |-> 0]
    /\ result = [r \in Loaders |-> NoConfig]
    /\ rOutcome = [r \in Loaders |-> "none"]
    /\ since = [r \in Loaders |-> [fv |-> 0, pv |-> 0]]
    /\ cfg = FirstConfig                                    \* HP:29, HP:234
    /\ pstate = "READY"                                     \* HP:36
    /\ installers = {} /\ newestInstalled = 0 /\ lastStore = "none" /\ lastReturn = "none"
    /\ hev = [e \in HEvals |-> NewHoconEval]

-----------------------------------------------------------------------------
(* Faults: the sources change.  A writer that truncates the file first makes two changes of it.                      *)

ChangeFile(c) ==
    /\ InHocon
    /\ c \in Contents
    /\ file' = [v |-> file.v + 1, c |-> c]
    /\ UNCHANGED <<prop, cacheVars, loadVars, cellVars, hev>>

ChangeProperty ==
    /\ InHocon
    /\ prop' = prop + 1
    /\ UNCHANGED <<file, cacheVars, loadVars, cellVars, hev>>

-----------------------------------------------------------------------------
(* ConfigFactory.invalidateCaches() (HP:235, CI:338-342): it takes no lock. *)

\* The call to reload() begins here: nothing before the copy reads or writes anything shared.
CopyProps(r) ==
    /\ InHocon
    /\ rPc[r] = "idle"
    /\ copy' = [copy EXCEPT ![r] = prop]                    \* under the lock of the properties object (CI:304-312)
    /\ since' = [since EXCEPT ![r] = [fv |-> file.v, pv |-> prop]]
    /\ rPc' = [rPc EXCEPT ![r] = "copied"]
    /\ UNCHANGED <<sourceVars, cacheVars, parsed, over, result, rOutcome, cellVars, hev>>

PublishProps(r) ==
    /\ InHocon
    /\ rPc[r] = "copied"
    /\ snap' = [by |-> r, pv |-> copy[r]]                   \* the write of the volatile field (CI:341)
    /\ rPc' = [rPc EXCEPT ![r] = "published"]
    /\ UNCHANGED <<sourceVars, cacheTok, cacheLoad, cacheLock, copy, parsed, over, result, rOutcome, since, cellVars,
                   hev>>

-----------------------------------------------------------------------------
(* ConfigFactory.load() (HP:235, CF:235-238, CF:259-267), inside getOrElseUpdate (CI:50-78).  Every load is taken to *)
(* use the same class loader (CI:51-55); D-14 is about another one.                                                  *)

\* Where a loader goes on when load() has returned c: other loads end, a reload goes on to extract (HP:232, HP:235).
AfterLoad(r, c) == IF r \in Others THEN "done" ELSE IF Extracts(c) THEN "loaded" ELSE "failed"
LoadOutcome(r, c) == IF r \in Others \/ Extracts(c) THEN "ok" ELSE "failed"

EnterCache(r) ==
    /\ InHocon
    /\ \/ rPc[r] = "published"
       \/ r \in Others /\ rPc[r] = "idle"                   \* ConfigFactory.load() without invalidating first
    /\ cacheLock = "none"                                   \* synchronized (CI:50)
    /\ LET entry == IF snap.by # cacheTok THEN NoConfig ELSE cacheLoad     \* a new copy clears the cache (CI:57-61)
       IN /\ cacheTok' = snap.by                            \* CI:60
          /\ cacheLoad' = entry
          /\ IF entry # NoConfig                            \* CI:63-64
             THEN /\ result' = [result EXCEPT ![r] = entry] \* a hit leaves at once (CI:77)
                  /\ rOutcome' = [rOutcome EXCEPT ![r] = LoadOutcome(r, entry)]
                  /\ rPc' = [rPc EXCEPT ![r] = AfterLoad(r, entry)]
                  /\ UNCHANGED cacheLock
             ELSE /\ cacheLock' = r                         \* updater.call() (CI:66)
                  /\ rPc' = [rPc EXCEPT ![r] = "locked"]
                  /\ UNCHANGED <<result, rOutcome>>
    /\ UNCHANGED <<sourceVars, snap, copy, parsed, over, since, cellVars, hev>>

\* defaultApplication is an argument of load(loader, config), so the file is parsed before anything else (CF:264).
ReadFile(r) ==
    /\ InHocon
    /\ rPc[r] = "locked"
    /\ parsed' = [parsed EXCEPT ![r] = file]
    /\ IF file.c = "broken"
       THEN /\ cacheLock' = "none"                          \* the exception leaves the lock, nothing is stored (CI:67-70)
            /\ rOutcome' = [rOutcome EXCEPT ![r] = "failed"]
            /\ rPc' = [rPc EXCEPT ![r] = IF r \in Others THEN "done" ELSE "failed"]
       ELSE /\ rPc' = [rPc EXCEPT ![r] = "parsed"]
            /\ UNCHANGED <<cacheLock, rOutcome>>
    /\ UNCHANGED <<sourceVars, snap, cacheTok, cacheLoad, copy, over, result, since, cellVars, hev>>

ReadOverrides(r) ==
    /\ InHocon
    /\ rPc[r] = "parsed"
    /\ over' = [over EXCEPT ![r] = snap.pv]                 \* defaultOverrides (CF:217, CF:440-445): the published copy
    /\ rPc' = [rPc EXCEPT ![r] = "overridden"]
    /\ UNCHANGED <<sourceVars, cacheVars, copy, parsed, result, rOutcome, since, cellVars, hev>>

\* reference.conf is loaded through the same cache (CF:218, CI:407-443), and each of those accesses may adopt a copy
\* published meanwhile.  Only the last one matters: the entry "load" is empty until PutAndLeave.
LastCheck(r) ==
    /\ InHocon
    /\ rPc[r] = "overridden"
    /\ IF snap.by # cacheTok                                \* CI:57-61, reached from CI:442
       THEN cacheTok' = snap.by /\ cacheLoad' = NoConfig
       ELSE UNCHANGED <<cacheTok, cacheLoad>>
    /\ rPc' = [rPc EXCEPT ![r] = "checked"]
    /\ UNCHANGED <<sourceVars, snap, cacheLock, copy, parsed, over, result, rOutcome, since, cellVars, hev>>

PutAndLeave(r) ==
    /\ InHocon
    /\ rPc[r] = "checked"
    /\ LET c == Config(parsed[r], over[r])
       IN /\ cacheLoad' = c                                 \* cache.put(key, config) (CI:74)
          /\ result' = [result EXCEPT ![r] = c]             \* CI:77
          /\ rOutcome' = [rOutcome EXCEPT ![r] = LoadOutcome(r, c)]
          /\ rPc' = [rPc EXCEPT ![r] = AfterLoad(r, c)]
    /\ cacheLock' = "none"
    /\ UNCHANGED <<sourceVars, snap, cacheTok, copy, parsed, over, since, cellVars, hev>>

-----------------------------------------------------------------------------
(* What reload() does with the result (HP:216-223).                        *)

Install(r) ==
    /\ InHocon
    /\ r \in Reloads
    /\ rPc[r] = "loaded"
    /\ cfg' = result[r]                                     \* configRef.set(newCfg) (HP:221)
    /\ installers' = installers \cup {r}
    /\ newestInstalled' = IF result[r].fv > newestInstalled THEN result[r].fv ELSE newestInstalled
    /\ hev' = [e \in HEvals |->
                 IF hev[e].pc = "second"                    \* history: installed while e is between its two reads
                 THEN [hev[e] EXCEPT !.allowed = @ \cup {OwnAnswer(result[r])}]
                 ELSE hev[e]]
    /\ rPc' = [rPc EXCEPT ![r] = "installed"]
    /\ UNCHANGED <<sourceVars, cacheVars, copy, parsed, over, result, rOutcome, since, pstate, lastStore, lastReturn>>

StoreStateReady(r) ==
    /\ InHocon
    /\ rPc[r] = "installed"
    /\ pstate' = "READY"                                    \* state.set(READY), a store of its own (HP:221)
    /\ lastStore' = r
    /\ rPc' = [rPc EXCEPT ![r] = "stored"]
    /\ UNCHANGED <<sourceVars, cacheVars, copy, parsed, over, result, rOutcome, since, cfg, installers, newestInstalled,
                   lastReturn, hev>>

StoreStateError(r) ==
    /\ InHocon
    /\ r \in Reloads
    /\ rPc[r] = "failed"
    /\ pstate' = "ERROR"                                    \* state.set(ERROR); configRef is left alone (HP:220)
    /\ lastStore' = r
    /\ rPc' = [rPc EXCEPT ![r] = "stored"]
    /\ UNCHANGED <<sourceVars, cacheVars, copy, parsed, over, result, rOutcome, since, cfg, installers, newestInstalled,
                   lastReturn, hev>>

ReturnFromReload(r) ==
    /\ InHocon
    /\ rPc[r] = "stored"
    /\ lastReturn' = r                                      \* the caller sees the result (HP:222-223)
    /\ rPc' = [rPc EXCEPT ![r] = "done"]
    /\ UNCHANGED <<sourceVars, cacheVars, copy, parsed, over, result, rOutcome, since, cfg, pstate, installers,
                   newestInstalled, lastStore, hev>>

\* Fault.  The fiber is interrupted between the load and the stores: ZIO looks at interruption between HP:218 and
\* HP:219-222, neither inside ZIO.attempt nor inside the one ZIO.succeed that does both stores.
AbandonReload(r) ==
    /\ InHocon
    /\ r \in Reloads
    /\ rPc[r] \in {"loaded", "failed"}
    /\ rOutcome' = [rOutcome EXCEPT ![r] = "abandoned"]
    /\ rPc' = [rPc EXCEPT ![r] = "done"]
    /\ UNCHANGED <<sourceVars, cacheVars, copy, parsed, over, result, since, cellVars, hev>>

-----------------------------------------------------------------------------
(* An evaluation: two reads of configRef, because `config` is a def (HP:38).                                         *)

EvalPresent(e) ==
    /\ InHocon
    /\ hev[e].pc = "idle"
    /\ hev' = [hev EXCEPT ![e] =
                 IF Present(cfg)                            \* the first read (HP:99, HP:123)
                 THEN [@ EXCEPT !.pc = "second", !.allowed = {OwnAnswer(cfg)}]
                 ELSE [@ EXCEPT !.pc = "done", !.allowed = {OwnAnswer(cfg)},
                                !.answer = Answer("FLAG_NOT_FOUND", 0)]]     \* HP:126, HP:115-116
    /\ UNCHANGED <<sourceVars, cacheVars, loadVars, cellVars>>

EvalRead(e) ==
    /\ InHocon
    /\ hev[e].pc = "second"
    /\ hev' = [hev EXCEPT ![e].pc = "done",
                          ![e].answer = TypedRead(cfg)]     \* the second read (HP:65, HP:124, HP:134, HP:174)
    /\ UNCHANGED <<sourceVars, cacheVars, loadVars, cellVars>>

-----------------------------------------------------------------------------
\* Everything but the faults that a configuration has to bound.
HoconSteps ==
    \/ \E r \in Loaders :                                   \* for r in Others this is OtherLoad of the brief
         \/ CopyProps(r) \/ PublishProps(r)
         \/ EnterCache(r) \/ ReadFile(r) \/ ReadOverrides(r) \/ LastCheck(r) \/ PutAndLeave(r)
    \/ \E r \in Reloads : Install(r) \/ StoreStateReady(r) \/ StoreStateError(r) \/ ReturnFromReload(r)
    \/ \E e \in HEvals : EvalPresent(e) \/ EvalRead(e)

HoconNext ==
    \/ HoconSteps
    \/ \E c \in Contents : ChangeFile(c)
    \/ ChangeProperty
    \/ \E r \in Reloads : AbandonReload(r)

\* Every call that has begun has ended: a state without another step that is not at rest is stuck.
HoconAtRest ==
    /\ \A r \in Loaders : rPc[r] \in {"idle", "done"}
    /\ \A e \in HEvals : hev[e].pc \in {"idle", "done"}

-----------------------------------------------------------------------------
(* Structure *)

AllContents == {"value", "retyped", "null", "absent", "scalarParent", "badBlock", "broken"}
Codes       == {"none", "VALUE", "TYPE_MISMATCH", "FLAG_NOT_FOUND", "GENERAL"}
Files       == [v : Nat, c : AllContents]
Configs     == [fv : Nat, fc : AllContents \cup {"none"}, pv : Nat]
Answers     == [code : Codes, v : Nat]
\* Inside getOrElseUpdate, with the lock.
LockedPcs   == {"locked", "parsed", "overridden", "checked"}

HoconTypeOK ==
    /\ file \in Files /\ prop \in Nat
    /\ snap \in [by : Loaders \cup {"none"}, pv : Nat]
    /\ cacheTok \in Loaders \cup {"none"} /\ cacheLock \in Loaders \cup {"none"}
    /\ cacheLoad \in Configs
    /\ rPc \in [Loaders -> {"idle", "copied", "published", "loaded", "failed", "installed", "stored", "done"}
                           \cup LockedPcs]
    /\ copy \in [Loaders -> Nat] /\ over \in [Loaders -> Nat]
    /\ parsed \in [Loaders -> Files]
    /\ result \in [Loaders -> Configs]
    /\ rOutcome \in [Loaders -> {"none", "ok", "failed", "abandoned"}]
    /\ since \in [Loaders -> [fv : Nat, pv : Nat]]
    /\ cfg \in Configs /\ pstate \in {"READY", "ERROR"}
    /\ installers \subseteq Reloads /\ newestInstalled \in Nat
    /\ lastStore \in Reloads \cup {"none"} /\ lastReturn \in Reloads \cup {"none"}
    /\ \A e \in HEvals :
         /\ hev[e].pc \in {"idle", "second", "done"} /\ hev[e].answer \in Answers
         /\ \A a \in hev[e].allowed : a \in Answers

\* The lock is held exactly while a loader is inside, by that loader (CI:50).
CacheLockHeld == \A r \in Loaders : (cacheLock = r) <=> (rPc[r] \in LockedPcs)

\* What is served was loaded completely: never nothing, a broken file, or a block that is not an object (HP:221, HP:232).
ServedConfigIsWhole == cfg.fc \notin {"none", "broken", "badBlock"}

-----------------------------------------------------------------------------
(* Contracts, by the names of the brief's section 5 *)

NoReloadRunning == \A r \in Reloads : rPc[r] \in {"idle", "done"}

\* The answer is what one of the configs installed during the evaluation gives on its own.
AnswerFromOneConfig == \A e \in HEvals : hev[e].pc = "done" => hev[e].answer \in hev[e].allowed

\* No evaluation ends with GENERAL.
NoMissingAsGeneral == \A e \in HEvals : hev[e].answer.code # "GENERAL"

\* The file version in configRef never goes down.
ConfigNeverOlder == cfg.fv >= newestInstalled

\* A successful reload() installs versions at least as new as those current when it started (HP:228-230).
Installed(r) == rPc[r] \in {"installed", "stored", "done"} /\ rOutcome[r] = "ok"
ReloadSeesFileChange     == \A r \in Reloads : Installed(r) => result[r].fv >= since[r].fv
ReloadSeesPropertyChange == \A r \in Reloads : Installed(r) => result[r].pv >= since[r].pv
ReloadSeesChange         == ReloadSeesFileChange /\ ReloadSeesPropertyChange

\* When no reload() is running and the one that returned last succeeded, getState is READY (HP:213-214).  No cfg switches
\* it on: a call can always return after another one has stored ERROR for a newer file, so no implementation can meet it.
\* LastStoredSuccessIsReady and NoOlderFailureOverSuccess are the parts that one can meet.
LastReturnedSuccessIsReady ==
    NoReloadRunning /\ lastReturn # "none" /\ rOutcome[lastReturn] = "ok" => pstate = "READY"

\* The same for the reload() whose store of the state came last; and after a failure it is ERROR.
LastStoredSuccessIsReady ==
    NoReloadRunning /\ lastStore # "none" => pstate = (IF rOutcome[lastStore] = "ok" THEN "READY" ELSE "ERROR")

\* ERROR lasts until a reload() succeeds (HP:213-214, docs/extras.md:75-76): when no reload() is running, a failure does not
\* stand over the config of a success that read a newer file.
SeenFile(r) == IF result[r] # NoConfig THEN result[r].fv ELSE parsed[r].v
NoOlderFailureOverSuccess ==
    NoReloadRunning /\ pstate = "ERROR" => SeenFile(lastStore) >= newestInstalled

\* A failed reload() never changes configRef (HP:213, HP:220).
FailedReloadKeepsConfig == \A r \in Reloads : rOutcome[r] = "failed" => r \notin installers

=============================================================================
