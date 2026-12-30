# CR-D-13

Status: REPRODUCED
Run: zof-extras-1

# CR-D-13: `reload()` succeeds and drops the flags when `application.conf` cannot be read, or is empty

- **Source**: Code Review
- **Novelty**: NEW. I searched all 564 issues and 690 PRs (open and closed, up to #1254) and the advisories, and found no report of this mechanism. `HoconProvider.scala` and the HOCON docs on `main` are identical to the pinned copy. The closest reports are #260/#301 (wrong path) and #108 (a load that throws).
- **Severity**: High, as filed. The trigger is narrow, but every flag set in the file reverts at once and the call reports success.
- **Location**: `extras/src/main/scala/zio/openfeature/extras/HoconProvider.scala:235` (also `:232`, `:221`)

## Description
`reload()` only counts an exception as a failure. For the default class path `application.conf`, `ConfigFactory.load()` catches every read error and carries on as if the file did not exist (Typesafe Config `SimpleIncluder.java:188-190`, `:215`). `extract` then turns the missing block into an empty config, which is installed with state `READY`.

A file named by `-Dconfig.file` is loaded strictly, so the same faults fail there as documented.

Two points refine the finding:
- **`FLAG_NOT_FOUND` is not always what callers see.** In a provider chain the next provider's value is served, and if `reference.conf` defines the flag, that value is served. Neither shows an error or a log line. A direct read that falls back to its default does log a WARN.
- **The empty-file case is weaker.** Typesafe Config reads an empty file without error, so that half is a gap in the contract, not a breach. The verdict rests on the unreadable and missing cases.

## Trigger scenario
1. `application.conf` sits in a class path directory and says `payments-enabled = false`.
2. The file loses its read permission or is removed, or the process runs out of file descriptors while the file is intact.
3. The application calls `reload()`, which succeeds, and `payments-enabled` now reads `true`.
4. The file becomes readable again, but the flag stays wrong until another `reload()`.

The empty-file variant needs `reload()` to run while a writer has truncated the file and not yet written it, as `command > application.conf` does.

## Developer intent
- **Scaladoc (`:213-214`):** "On failure, the existing config is preserved and provider state transitions to `ERROR`."
- **`docs/extras.md:75-76`:** says the same and adds "check `reload()`'s result".
- **`Extras.scala:22`:** "on failure keeps the old config".
- **PR #108:** assumes a failed load throws.
- **The "missing path is silent" warning (`docs/extras.md:71-73`):** covers building the provider, not reloading it.
- **Tests:** none covers a failing reload.

## Reproduction result
**Reproduced at Level 0** on unmodified `f5621196`, with Typesafe Config 1.4.10 on JDK 21.0.5. The script exits 0 when the bug is present and all controls hold, and it did.

`bash repro/test_bugCR-D-13_reload_loses_flags.sh`

```
[unreadable] chmod 000 application.conf, then reload()
  before           getState=READY  direct=false (Static)  chain=false (Static)
  reload()         succeeded, 1 attempt(s)
  file fine again  getState=READY  direct=true (Error, FlagNotFound)  chain=true (Static)
  next reload()    getState=READY  direct=false (Static)  chain=false (Static)
  => FLAGS_LOST
[unreadable-with-reference] as unreadable, and reference.conf has its own value for the flag
  reload()         succeeded, 1 attempt(s)
  file fine again  getState=READY  direct=true (Static)  chain=true (Static)
  => FLAGS_LOST
[race-in-place] a shell rewrites application.conf in place, nothing is held
  reload() succeeded, FLAGS LOST         33
  reload() succeeded, flags served      825
[config-file-unreadable] control: chmod 000 on a file named by -Dconfig.file
  reload()         FAILED: com.typesafe.config.ConfigException$IO, 3 attempt(s)
  file fine again  getState=ERROR  direct=false (Static)  chain=false (Static)
  => KEPT
What Typesafe Config traced for application.conf in [unreadable], and did not throw:
  exception loading application.conf @ file:application.conf: java.io.FileNotFoundException: application.conf (Permission denied)
BUG REPRODUCED: every scenario behaved as the finding predicts, controls included
```

The `file fine again` lines show the bug; the documented result is the one in the control.

| Case | Level | Result |
|---|---|---|
| File removed | 0 | flags lost |
| No file descriptors left (trace: `Too many open files`) | 0 | flags lost |
| Readable `config.file` that includes an unreadable file | 0 | flags lost |
| Writer held between truncating and writing, class path or `config.file` | 1 | flags lost |
| Controls: missing `config.file`, syntax error | 0 | reload fails, old flags kept |
| Control: file replaced by rename | 0 | 0 of 853 reloads lost flags |

## Recommendation
1. **Fail when the file can't be read.** If `application.conf` was there when the provider was built, reload with `ConfigParseOptions.defaults().setAllowMissing(false)`. Don't require it always: running without that file is supported (`HoconProviderSpec.scala:204`).
2. **Decide whether a block that disappears is also a failure.**
   - If yes, truncated files and unreadable includes are covered too, and clearing all flags on purpose means leaving an empty `feature-flags {}`.
   - If no, document that the file must be replaced by rename, not rewritten in place.

I tried both on copies outside the repo. Step 1 fixes the four read-failure cases on `application.conf` itself, and both steps together fix all eight. `HoconProviderSpec` passes 26 of 26 either way; I did not run the full suite. The combined version is saved as `candidate-fix.patch` and is not applied. It checks for the file only once, at construction.

## Checklist
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0.
2. **Injected state or source patch?** Not applicable; neither was used.
3. **Which real consumer sees a wrong outcome?** `FeatureFlags.resolveOrDefault` (`core/src/main/scala/zio/openfeature/FeatureFlags.scala:216`), which shares its resolution with `booleanOrDefault` (`:165`), returned `true` for a flag the file sets to `false`. So did a chain using `MultiProviderStrategy.firstMatch` (`core/src/main/scala/zio/openfeature/MultiProviderStrategy.scala:80`).
4. **Permanent or masked?** It lasts until another `reload()` reads the file, and nothing in the library calls one. An application that reloads on a timer recovers at its next tick. A caller that retries failed reloads is not protected, because it sees no failure: it made 1 attempt here and 3 in the controls.

`investigation.md`, `issue.json` (validated) and the per-scenario logs are in the finding's work directory.
