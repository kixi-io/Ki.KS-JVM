# Ki.KS-JVM — CLAUDE.md

**Ki.KS (Ki Script)** — a JVM scripting language. Published as `io.kixi:Ki.KS-JVM` (version `2.4.0` in the build since 2026-10-28, `2.3.3` before). Consumed by LabNexus as a live composite dependency. JDK 21.

## Composite build
This build includes `../Ki.Core-JVM` and `../Ki.KD-JVM` via `settings.gradle.kts`, so edits to them are live when building from here. It depends on them as `api`, Ki.Core `2.5.0` and Ki.KD `2.4.0` (2026-10-28): publish those before or with this version, since they are the fallback for consumers without local checkouts.

## Build & run
- App entry point is `AppKt`: `./gradlew run`
- Interactive REPL (needs a real terminal, **not** IntelliJ's Run panel): `./gradlew -q --console=plain repl`
- Runtime fat jar: `./gradlew runtimeJar`
- Distribution / local install: `./gradlew kiDist` / `./gradlew installLocal` (require the `ksVersion` project property and a populated `packaging/` dir)
- Tests (Kotest on JUnit Platform): `./gradlew test`
- Never start a test name with `!`: Kotest treats a leading `!` as "disabled" and silently skips the test. Quote the operator instead: `test("'!in' check")`.
- Publish to GitHub Packages: `./gradlew publish` (needs `GITHUB_ACTOR` / `GITHUB_TOKEN`) — **don't run without asking.**

## Notes
- `io.kixi.ks.interp.Interpreter` is the engine that LabNexus's `KS` facade drives.
- `lang Name { ... }` is an embedded language (`io.kixi.lang.EmbeddedLanguage` in Ki.Core, e.g. RevDB's KQ): the lexer asks the language to `scan` its block (`Lexer.scanLangBody`), so never add KS-side rules for reading a block's text; `LangTextParser` only parses the interpolation expressions the scan reports. KD is one too: Ki.KD's `KDLanguage` scans and reads `lang KD` blocks with KDParser (KS calls it directly, since KS depends on Ki.KD); there is no KS-side KD parser. KS must not depend on any other language's library.
- **Concurrency** (2026-12-17; manual section 35; design in the RevNexus project doc `claude/ks-concurrency-design.md`): `interp/Tasks.kt` (`TaskDomain`, the scheduler) and `interp/TaskBuiltins.kt` (`async`, `await`, `wait`, `scope`, `timeout`, `yield`). A script and its tasks take turns: each task has a thread of its own but runs only while it holds the domain's baton, so the interpreter still needs no locks. Rules for new code: a wait must go through `TaskDomain` (never `Thread.sleep` or a blocking call on a task's thread with the baton held: a host call that blocks goes in `Interpreter.blocking { }`); per-run interpreter state added beside `environment`, `recursionDepth` and `currentEnumContext` must be saved and restored in `TaskDomain.saveState` / `resume`; a cancellation unwinds as an `Error` (`CancelSignal`, `ScopeAbortSignal`), so never catch `Throwable` or `Error` around script code without rethrowing. A host turns concurrency off with `KSRuntime.concurrency = false` where code must give its value at once (RevGrid's formulas), and stops a script with `interp.concurrency.cancelAll()` (`orNext = true` when the stop may arrive while the run is starting; LabNexus's `KS.run`). Tests run in virtual time (`interp.concurrency.virtualTime = true`); a test that hangs is a lost wake-up, so run the spec several times after touching the scheduler.
- `replJar` and `runtimeJar` overlap — both bundle the full runtime classpath; a merge candidate if you touch them.

## Working agreements
- Commit changes here separately from LabNexus.
- Don't publish or change the version without confirmation.