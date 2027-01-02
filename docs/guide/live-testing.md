---
title: Live test sessions
description: Rerun changed tests in one running server, client or multiplayer group, step through ticks and inspect the world.
---

# Live test sessions

Use a live session while writing or debugging a test. It keeps Minecraft running and reloads changed classes before each run. Use a [fresh supervised launch](client-tools.md) for CI and final verification, since loaded classes and static state survive between live runs.

## Start a session

The tools archive includes `tools/hqa-live.py` and the live agent (`agent/horizonqa-live-agent.jar`) for running the same Java tests repeatedly in one running dedicated server or integrated client. Each run uses the reported runner, including batch hooks, cleanup, JUnit XML and the unchanged schema 5 `horizonqa-result.json`. Session commands and `live.json` use a separate protocol (version 1). It requires Python 3.9+, your project's Gradle wrapper and an RFG development or FullPack launch task. Live sessions default to GTNHGradle's `:runServer17` and `:runClient17` tasks on JetBrains Runtime. For Java 8, use `--server-task :runServer` or `--client-task :runClient`.

Start with a fresh session directory outside the watched outputs and specify each compiled class or resource directory relative to the project root. Use `gradlew.bat` in `--compile-cmd` on Windows. Only dedicated servers require `--accept-eula`.

```sh
python /path/to/unpacked/tools/hqa-live.py start --session-dir build/live --accept-eula \
    --server-task :runServer17 --mod-classes build/classes/java/main \
    --mod-classes build/resources/main --compile-cmd "./gradlew classes"
python /path/to/unpacked/tools/hqa-live.py run --session-dir build/live
python /path/to/unpacked/tools/hqa-live.py status --session-dir build/live --gc
python /path/to/unpacked/tools/hqa-live.py stop --session-dir build/live
```

For an integrated client session, pass `--client`. Add `--world-save path/to/save` to copy a closed save containing `level.dat`. Horizon-QA releases input, closes open containers and clears the player's crafting grid before sweeping. It respawns a dead player if needed and restores the starting dimension, position, rotation, game mode, abilities, experience, inventory, health, food and effects. Before replying, it removes lingering entities from swept cells. A cell that still contains test state adds a `CELL_NOT_EMPTY` warning to the reply and preserves the test result and exit code.

```sh
python /path/to/unpacked/tools/hqa-live.py start --session-dir build/live-client --client \
    --client-task :runClient17 --mod-classes build/classes/java/main \
    --mod-classes build/resources/main --compile-cmd "./gradlew classes"
python /path/to/unpacked/tools/hqa-live.py run --session-dir build/live-client --tests mymod:ScreenTests
python /path/to/unpacked/tools/hqa-live.py stop --session-dir build/live-client
```

The launcher requests a 1280×720 framebuffer. On Windows, automated SDL clients open [behind other windows](client-tests.md#window-behavior) with a taskbar button. Elsewhere they default to `--window-mode hidden`. Rendering, resizing and automated input work in both cases. Pass `--window-mode hidden` to remove the taskbar button or `--window-mode normal` to open the window in front. This option requires `--client` or `--players`, persists in `cli-state.json` for restart and leaves LWJGL 2 windows unchanged. For direct launches, see [the client window property](../reference/jvm-flags.md#horizonqaclientwindow).

Inside a [client scenario](client-input.md#aiming-and-holding-controls), use `lookAt(helper.pos("target"))` to aim at a labeled block and `hold(settings -> settings.keyBindAttack, 25)` to hold the configured attack control. Assert the resulting block state separately.

`hqa-live.py start` automatically passes `-XX:+AllowEnhancedClassRedefinition` for tasks ending in `17`, `21` or `25` or when `--gradle-prop fullPackJbr=17`, `21` or `25` selects JBR. Override with `--enhanced-redefinition` or `--no-enhanced-redefinition`, and forward additional JVM arguments with repeatable `--mc-jvm-arg`. Passing either form of the JVM flag through `--mc-jvm-arg` suppresses automatic insertion.

Each run compares watched outputs against the launch baseline in the single launch class loader. The live agent replays the LaunchWrapper and RFB transformations before redefining existing mod and test classes. Reverting an edit restores the baseline class on the next run. Each run resolves `@MethodSource` providers again.

Java 8 HotSpot allows edits that add or remove private static methods, including compiler-generated lambda bodies. Java 8 and standard OpenJDK support method-body edits, structure templates, new mod and test classes (including `@GameTestHolder`) and deleting holders. JetBrains Runtime 17+ with `-XX:+AllowEnhancedClassRedefinition` also supports structural changes to already-loaded mod and test classes, such as adding methods or fields. A JVM that rejects the change returns `REDEFINE_FAILED` with `restartRequired: true`.

Until the JVM loads a new class, editing or deleting it updates or removes the staged file. Deleting a holder removes it from discovery. Loaded classes stay in the JVM until restart, and deleting a non-holder produces a `CLASS_NOT_UNLOADED` warning. Classes unavailable on the current side are skipped with `CLASS_UNLOADABLE_ON_SIDE` on each affected run.

Redefinition preserves mutable static fields and does not rerun static initializers. A changed initializer produces a `STATIC_INIT_CHANGED` warning. If the class is synthetic, such as a compiler-generated enum switch map, the session rejects the change with `STRUCTURE_CHANGE_UNSUPPORTED` because new cases could silently take the default branch.

Structure templates under `assets/<namespace>/horizonqastructures/` stage all remaining files of a changed stem together. Deleting the JSON makes the template unavailable. Changes to `mcmod.info` produce a `RESOURCE_NOT_RELOADED` warning. Replies with `restartRequired: true` identify unsupported structural or loader changes (`STRUCTURE_CHANGE_UNSUPPORTED`, `AGENT_NOT_ATTACHED`, `CLASS_NOT_LOADED`, `TRANSFORMED_CLASS_BLOCKED`, `REDEFINE_FAILED`) without running tests against stale bytecode.

If startup times out, the launcher requests shutdown and gives Gradle two seconds to exit before terminating the process tree.

After confirming shutdown and JVM exit, `stop` saves logs, crash reports and screenshots in `runtime/diagnostics/` and removes `runtime/game/` and `runtime/classpath/` unless `--keep-runtime-files` is passed. The session retains `runs/`, `artifacts/`, `replies/`, `ready.json` and `closed.json`. If cleanup fails, run `stop` again on the same session directory to resume it.

## Watch a JAR or launch FullPack

Each `--mod-classes` and `--test-classes` path can point to an output directory or a JAR relative to `--project-root`. Watch the actual development JAR on the task classpath or the production JAR that FullPack installs. FullPack requires a byte-identical copy of each watched production JAR in `game/mods` at launch. JAR comparisons use entry contents, so timestamps and compression do not matter. The baseline and subsequent runs skip directory entries, `META-INF/MANIFEST.MF` and top-level `META-INF` signature files ending in `.SF`, `.DSA` or `.RSA`.

After accepting the Minecraft EULA, substitute the actual production Horizon-QA JAR and local `reobfJar` output in this example. Keep the output filename stable across rebuilds.

```sh
python /path/to/unpacked/tools/hqa-live.py start --session-dir build/live-pack \
    --accept-eula --server-task :runFullPackServer --gradle-prop fullPackJbr=25 \
    --runtime-mod libs/horizonqa.jar --mod-classes build/libs/mymod.jar \
    --compile-cmd "./gradlew reobfJar" --timeout-seconds 600
python /path/to/unpacked/tools/hqa-live.py run --session-dir build/live-pack --tests mymod:MachineTests
python /path/to/unpacked/tools/hqa-live.py stop --session-dir build/live-pack
```

For the integrated client use `--client --client-task :runFullPack` in place of the server and EULA flags. Repeat `--runtime-mod` for each additional production mod, relative to the project root. It excludes the development-only `--horizon-qa-jar`. Repeat `--gradle-prop KEY=VALUE` to forward Gradle project properties. The launcher reserves keys starting with `horizonQa`. Restart reuses both lists from `cli-state.json`, so keep secrets out of these arguments.

## Share a test-only session

Use `shared-run` for trusted callers on the same machine testing one mod build. Choose a separate `--shared-dir` per runtime configuration. The first caller supplies the launch options and `--mod-classes`. Later calls can omit them to reuse the saved configuration. Explicit launch options must match the running session.

Keep permanent regression tests in the mod's test layout. For disposable tests, give each agent a Git-excluded `AI/live-tests/<task>/` directory and unique class names. Put Java sources and optional `assets/<namespace>/horizonqastructures/` resources under that directory. Check the directory with `git check-ignore` before using it. Both `shared-run` and private `run`/`act` support `--test-sources` and `--scratch-project`. Private FullPack sessions watch the mod JAR directly and also reobfuscate `--test-sources` when supplied.

Choose exactly one input per call. Use `--test-sources` to compile the directory against the selected Gradle project's main output and compile classpath. The project defaults to `:`. Pass `--scratch-project :examples` on each call that needs the examples subproject. Use `--test-classes` for separately compiled directories or JARs.

```sh
python tools/hqa-live.py shared-run --shared-dir build/shared --accept-eula \
    --server-task :examples:runServer25 --mod-classes examples/build/classes/java/main \
    --test-sources AI/live-tests/a --scratch-project :examples \
    --tests horizonqaexamples:CallerA.verify --output-dir build/result-a
python tools/hqa-live.py shared-run --shared-dir build/shared \
    --test-classes build/caller-b.jar --tests horizonqaexamples:CallerB.verify --output-dir build/result-b
```

Development sessions take MCP classes or a development JAR. FullPack always requires a reobfuscated SRG JAR. With `--test-sources`, the launcher selects `hqaScratchJar` or `reobfHqaScratchJar` automatically and writes to a deterministic `build/horizonqa-scratch/<hash>/scratch.jar` per source directory so Gradle reuses its configuration cache across consecutive edits in the same directory. Development builds honor `--horizon-qa-jar`. For FullPack, place the matching `horizonqa-dev.jar` beside the `horizonqa.jar` supplied with `--runtime-mod` to compile against that SDK. Versioned pairs work too. Scratch tests compile against current mod sources while the shared JVM runs its launch baseline JAR, so rebuild and restart (or use a private session) after editing mod code. The warm Gradle daemon speeds up repeated edits. On Windows an idle daemon can keep worktree files open. Run `./gradlew --stop` before removing the worktree only when no other Gradle build or game is running, because it also ends `--no-daemon` launches from other projects.

The optional per-call `--compile-cmd` runs before scratch compilation. Both finish before the caller queues on `shared.lock`. The lock covers launch or health checks, baseline verification, execution, report verification and copying the run directory to a fresh or empty `--output-dir`. The exported reports retain the original session paths. `--timeout-seconds` limits the lock wait. The OS releases the lock if the caller exits. The usual `--tests`, `--profile-warmup` and `--profile-samples` options apply.

Only new classes, edits to previously dynamic classes and test structure assets are allowed. A bundle that shadows a startup class or a change to any baseline class or resource returns exit 2 before running tests. Use a private session for mod edits. Each bundle replaces the previous dynamic holders in discovery. Loaded classes and mutable static fields survive, so use distinct class names and clean up global state.

The next caller signals abandoned launches to stop and replaces a closed, dead, unresponsive or non-idle session, including one holding test cells. Supply `--mod-classes` and the launch options again to start that replacement with a rebuilt mod. A compile error leaves a healthy session available. A failed command, interrupted request, verification error, `restartRequired` reply or `CELL_NOT_EMPTY` warning leaves `recycle.flag` for the next caller. An invalid request, unmatched selector or discovery failure returns 2 and keeps the session. An ordinary verified test failure still returns 1. When callers finish, pass the `sessionDir` from the reply or `current.json` to `stop --session-dir`.

## Live multiplayer

Use `--players` with at least two distinct usernames to keep a dedicated server and clients running. Each participant has its own game directory, agent and mailbox under `clients/<name>/`. The server opens its mailbox after all clients have joined and rendered the world.

```sh
python tools/hqa-live.py start --session-dir build/live-mp --accept-eula --players Alice,Bob \
    --server-task :examples:runServer25 --client-task :examples:runClient25 \
    --mod-classes examples/build/classes/java/main --mod-classes examples/build/resources/main \
    --compile-cmd "./gradlew :examples:classes"
python tools/hqa-live.py run --session-dir build/live-mp --tests horizonqaexamples:MultiplayerChestTests.takeLastApple
python tools/hqa-live.py pause --session-dir build/live-mp
python tools/hqa-live.py status --session-dir build/live-mp
python tools/hqa-live.py step --session-dir build/live-mp --ticks 1
python tools/hqa-live.py resume --session-dir build/live-mp
python tools/hqa-live.py stop --session-dir build/live-mp
```

The [same-tick example](../reference/client-api.md#same-tick-input) checks that both clicks arrive in one server tick, exactly one player gets the apple and both clients agree with the server. Each completed live run restores each player's launch inventory, health, position, dimension, experience and abilities by name. While paused, priority keep-alives run every five seconds. The server tick stays fixed and the client clocks continue. Check `data.clients` in the status reply for each client's state and tick.

The launcher compiles once and sends the same changes to all JVMs. Each validates its reload with `prepare`. If any JVM rejects the stage, `abortPrepare` discards the plans before any edits take effect. Once all are ready, each `apply` commits one JVM's plan. The server runs the test only after every apply succeeds. If an apply fails or its reply is lost, the launcher sets `restartRequired: true` and blocks further runs. Use `restart` to replace the entire group. Changes cannot be rolled back across JVMs.

## Restart a live session

```sh
python tools/hqa-live.py restart --session-dir build/live --rerun
```

`restart` reads the launch settings saved by `start` in `cli-state.json`, including the project, watched outputs, compile command, JVM flags and optional source save. Only use trusted session directories. Each restart starts a new JVM in the first free sibling directory (`build/live-restart-1`, `build/live-restart-2`, ...). Use `--new-session-dir PATH` to choose a fresh destination. The old reports and diagnostics stay in the old directory.

A running JVM gets up to 10 seconds to stop cleanly, capped by `--timeout-seconds`. If it hangs, the launcher checks the launch ID before forcing the process tree to exit. Restart also works after a crash, including when the JVM died before writing `closed.json`. Use `--keep-runtime-files` to retain the old game and classpath directories. The timeout defaults to the saved startup timeout and applies separately to startup and the rerun.

By default, stdout contains one readiness JSON object. With `--rerun`, stdout contains the run reply instead and the exit code is the run's verified 0, 1 or 2. Both objects include absolute `sessionDir` and `previousSessionDir` paths. Use `sessionDir` for subsequent commands.

`--rerun` finds the highest numbered `run` in `requests/`, including a pending request if the JVM died before claiming it. If there is no run, the current session stays open. The new session reuses the test selection, failure retention, pause and profile settings. It stages changes against its fresh baseline and skips the second compile. For a run that started paused, use another terminal to `resume` in the new directory printed on stderr.

## Run a server command

```sh
python tools/hqa-live.py command --session-dir build/live "list"
```

Protocol v1 accepts `command` with `args` set to `{"command": "list"}`. Pass one nonblank string, with or without a leading slash. The server executes it between ticks as `horizonqa-live`, a non-player sender with full permissions at the overworld origin. Commands can change world state even while paused or holding failed cells. Restrict write access to the session directory.

The CLI exits 0 for an `OK` reply and 2 for a protocol or launcher error. Check `data.result` for Minecraft's execution count, which can be zero even on `OK`. The reply includes the trimmed `data.command`, up to 500 unformatted chat messages in `data.lines` and a `data.truncated` flag. Messages sent asynchronously after the command returns may only appear in the game logs.

With SparkNH installed, start profiling before the first test tick. Replace `1` with the sequence printed by `run` and check `status` for `PAUSED` before starting the profiler.

```sh
python tools/hqa-live.py run --session-dir build/live --tests horizonqaexamples:LiveExampleTests.counterStackLimit --start-paused --no-wait
python tools/hqa-live.py status --session-dir build/live
python tools/hqa-live.py command --session-dir build/live "spark profiler start"
python tools/hqa-live.py resume --session-dir build/live
python tools/hqa-live.py wait --session-dir build/live --seq 1
python tools/hqa-live.py command --session-dir build/live "spark profiler stop --save-to-file"
```

Copy the saved profile out of the game directory before cleanup or use `--keep-runtime-files` when stopping or restarting.

## Debug a live run

Use `--start-paused --no-wait` to stop before the first START callback and print the submitted sequence.

```sh
python tools/hqa-live.py run --session-dir build/live --tests horizonqaexamples:BasicTests.timeoutTest --start-paused --keep-on-failure --no-wait
python tools/hqa-live.py step --session-dir build/live --ticks 1
python tools/hqa-live.py inspect --session-dir build/live --include blocks,tileEntities,logs
python tools/hqa-live.py step --session-dir build/live --ticks 2 --inspect-test-id horizonqaexamples:BasicTests.timeoutTest
python tools/hqa-live.py resume --session-dir build/live
python tools/hqa-live.py wait --session-dir build/live --seq 1
python tools/hqa-live.py inspect --session-dir build/live
python tools/hqa-live.py release --session-dir build/live
```

`pause` stops between whole server ticks while the integrated client keeps rendering. The automated client player is held too, so a long pause does not use up potion effects on resume. `step` advances 1 to 12,000 complete ticks at normal speed and pauses again (add `--inspect-test-id` or `--inspect-box` for a before/after diff). `inspect` writes `inspect/<sequence>.json` and supports `--box`, `--test-id`, `--label`, `--include` (`blocks,tileEntities,entities,players,logs`) and `--max-blocks` (1 to 16,384). Snapshots retain the last 200 log lines. The `logsTruncated` flag reports omitted logs separately from `truncated` for world data. In a step diff, `logsTruncated` refers only to new lines during the step.

With `--keep-on-failure`, failed, timed-out and errored cells stay loaded after normal cleanup, batch hooks and reporting, with pre-cleanup `failure-state.json` paths in `data.held.failureSnapshots`. A step ends at the tick that leaves failures held. `status` reports `data.heldCellCount` even after `resume`. `release` (or the next `run` or `stop`) sweeps held cells, releases chunk tickets and resumes.

## Inspect the integrated client

Start a session with `--client`. These operations require an integrated client and return `INVALID_REQUEST` on a dedicated server.

```sh
python tools/hqa-live.py inspect --session-dir build/live-client --gui
python tools/hqa-live.py pause --session-dir build/live-client
python tools/hqa-live.py step --session-dir build/live-client --ticks 1 --client-diff --inspect-box=0,64,0,4,68,4
python tools/hqa-live.py handoff --session-dir build/live-client
python tools/hqa-live.py status --session-dir build/live-client
python tools/hqa-live.py reclaim --session-dir build/live-client
```

`inspect --gui` (protocol argument `gui: true`) returns the current screen in `data.gui`. With no screen, `open` is false, `screenClass` is null and both `buttons` and `slots` are empty. An open screen reports its binary class name, dimensions, visible buttons and container slots, including item names and counts. Button coordinates are screen-relative and slot coordinates are container-relative. Add a world selection to also write a snapshot. GUI-only inspection needs no cell and writes no snapshot file.

`step --client-diff` (protocol argument `clientDiff: true`) selects the single active or held cell by default. Use `--inspect-test-id` or `--inspect-box` to choose a target and also get the usual server diff. After the server pauses again, the client gets two ticks to process updates. The last server tick can still have unsent changes. A value appears in `data.clientDiff.mismatches` only if it differs from **both** server snapshots. Each entry identifies the position or slot and gives `before`, `after` and `client` values.

The comparison covers block names, metadata and tile entity classes, main inventory, armor and networked container slots. It compares item registry names, stack sizes and metadata. Tile NBT, item tags and the client-only creative catalog are excluded. Check `unobservedBlocks` and `unobservedCount` alongside `mismatchCount`. Unloaded positions are unobserved. When the client has no world or is outside the Overworld, all scanned blocks are unobserved. The client comparison counts air toward `--max-blocks` (default 2,048, maximum 16,384) and reports `truncated` if the selection exceeds that budget. Client reads time out after five seconds. Overlapping operations return `BUSY` while a read is pending. `status` and `stop` remain available.

## Continue a live scenario interactively

Use `--interactive` on a private session to keep a single concrete test open after preparation finishes. The fixture, world, player, open GUI, container, `GameTestHelper`, sequence scheduler and client session remain alive across `act` calls without rerunning setup or interim cleanup. Interactive continuation is private-only (not available with `shared-run` or `--players`) and cannot be combined with profiling.

An interactive pass is exploratory evidence. Always verify the final permanent test in a [fresh supervised launch](client-tools.md).

### Prepare, inspect, act and finish

Use a selector that resolves to exactly one test. Replace `1` below with the run sequence from `data.scenario.seq`. The examples module provides `horizonqaexamples:LiveExampleTests.preparedCounterChest`, which places a chest containing a stack of four `LiveCounterItem` items and calls `helper.succeed()`.

```sh
python tools/hqa-live.py run --session-dir build/live \
    --tests horizonqaexamples:LiveExampleTests.preparedCounterChest --interactive
python tools/hqa-live.py inspect --session-dir build/live --test-id horizonqaexamples:LiveExampleTests.preparedCounterChest --label chest
python tools/hqa-live.py act --session-dir build/live --seq 1 \
    --action scratch.AddCounters.run --test-sources AI/live-tests/explore \
    --scratch-project :examples --timeout-ticks 200
python tools/hqa-live.py act --session-dir build/live --seq 1 \
    --action scratch.VerifyCounters.run --test-sources AI/live-tests/explore \
    --scratch-project :examples
python tools/hqa-live.py finish --session-dir build/live --seq 1
```

Each action is a `public static void method(GameTestHelper helper)` method in a **new class** under `--test-sources` (or already on the classpath). No `@GameTest` annotation is required, and `helper.succeed()` or `ClientTest.scenario(helper)...succeed()` ends the current action. Only `finish` closes the case after a successful action.

```java title="AI/live-tests/explore/scratch/AddCounters.java"
package scratch;

import net.minecraft.item.ItemStack;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.examples.live.LiveCounterItem;

public final class AddCounters {
    public static void run(GameTestHelper helper) {
        helper.insertItem("chest", new ItemStack(LiveCounterItem.INSTANCE, 4));
        helper.succeed();
    }
}
```

```java title="AI/live-tests/explore/scratch/VerifyCounters.java"
package scratch;

import net.minecraft.item.ItemStack;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.examples.live.LiveCounterItem;

public final class VerifyCounters {
    public static void run(GameTestHelper helper) {
        helper.startSequence()
            .thenExecute("check total", () ->
                helper.assertInventoryCount("chest", new ItemStack(LiveCounterItem.INSTANCE), 8))
            .thenSucceed();
    }
}
```

### Add-only loading, timing and failure retention

- **Add-only class loading:** `act` allows new classes and repeating unchanged actions. A newly added class can change until the JVM loads it. Editing a loaded class or any class from the launch baseline is rejected with `INVALID_STATE` before invocation, keeping its cleanup lambdas intact and leaving the scenario open in `READY`. Restore that source and put the change in a new class. Mod edits require `finish` and a new `run`. A new class also needs a name that is not already on the runtime classpath, otherwise the request returns `INVALID_STATE`. Structure changes keep the preparation overlay and emit `RESOURCE_NOT_RELOADED`.
- **Dev and FullPack scratch compilation:** Private `run` and `act` reuse the same `hqaScratchJar` (development) or `reobfHqaScratchJar` (FullPack) compilation path as `shared-run`, staging watched outputs together with the scratch JAR so the JVM planner still detects mod edits. Compilation runs before reserving a request. A compile error leaves a paused world at the same tick.
- **Pausing and budgets:** After preparation or an action finishes, Horizon-QA waits up to 100 ticks for any in-flight client gesture to settle before pausing in `READY` (if settling never becomes idle, the case ends with `CLIENT_SETTLE_TIMEOUT`). While paused, rendering, `inspect --gui`, `step`, `resume` and `command` continue working. Each action gets its own `--timeout-ticks` budget (defaulting to the test's timeout).
- **Failure retention and recovery:** Interactive runs always hold the first assertion, exception or timeout before cleanup so you can inspect the open world or GUI and run diagnostic actions (`helper.hasFailed()` returns `true`). Later passing, failing or skipped diagnostic actions cannot replace the original failure; `finish` reports the original result using the usual exit codes (`1` for required failures, `0` for optional failures, `2` for infrastructure errors) and runs cleanup once. A failed assumption with no prior failure skips and finishes immediately. `onEachTick` callbacks from preparation and earlier actions keep running and can fail a later action, but cannot make it succeed. Calling `finish` during an active action aborts execution and exits `2`.
- **Sequence safety and retries:** `--seq` must match the open interactive run. After a CLI timeout, use `wait --seq <request>` instead of resubmitting (`act --no-wait` prints the sequence immediately). Repeating `finish --seq <run>` after completion returns the stored verified result so a lost reply is recoverable. `status` includes a `data.scenario` object (`seq`, `testId`, `phase`, `verdict`, `actions`). Before the first failure, the verdict is `RUNNING` during execution and `PASSED` at `READY`. Only the final report confirms the result after cleanup. `restart --rerun` repeats preparation only and refuses runs that used `--test-sources`.

## Hand control to a player

Use `handoff` from `IDLE`, `PAUSED` or `HELD` once the run has finished. A paused test still counts as active. The server resumes ticking and `status` reports `HANDOFF`. Handoff brings the game window to the front. Click it to move and open machines. Held cells remain loaded and can change, so use the saved `failure-state.json` for the original failure. You can still use `inspect`, `command`, `status` and `stop`.

`reclaim` restores the configured window mode and automated input, closes the screen, sweeps held cells, releases their chunk tickets and restores the player's launch state before returning to `IDLE`. The reply reports `data.releasedCells`. Reclaim before using `run`, `pause`, `resume`, `step` or `release`. Reclaiming outside `HANDOFF` returns `INVALID_STATE`.

## Breakpoints

Call `helper.liveBreakpoint("check chest")` from a server test callback. It records `breakpoint=check chest` in test diagnostics. Ordinary CI continues normally. In a live session the current tick finishes in START, world tick, END order, then the gate pauses at the next boundary, logs `[BREAKPOINT] check chest` and publishes `data.breakpoint` in `status`. `shared-run` records the diagnostic without pausing. A breakpoint can end a `step` early and marks active profiling windows interrupted. `resume`, `step` and a new run clear the reason.

## Diagnose a stalled tick

`status` answers on a dedicated mailbox thread independently of server ticks and reports active sequence, tick, tick age, completed runs, redefined class count, dynamic class count, heap and metaspace usage (`--gc` requests GC first). After 10 seconds without a tick boundary, or immediately with `--threads`, `status` checks `deadlockedThreads` and includes thread stack summaries (up to 32 frames per thread). Log snapshots include up to 20 lines per throwable.

## Profile server ticks

```sh
python tools/hqa-live.py run --session-dir build/live --tests horizonqaexamples:ProfileBenchmarkTests.tickWorkloadBenchmark --profile-warmup 10 --profile-samples 40
python tools/hqa-live.py compare build/live/runs/000001/profile.json build/live/runs/000002/profile.json \
    --max-mean-regression-pct 5 --max-p95-regression-pct 10 --max-alloc-regression-pct 2.5
```

`--profile-samples M` (1 to 12,000, with optional `--profile-warmup N` from 0 to 120,000, default 0) records a run-wide `runs/<sequence>/profile.json` measuring whole server ticks (`minMs`, `meanMs`, nearest-rank `p50Ms`/`p95Ms`/`p99Ms`, `effectiveTps`, server-thread `allocatedBytesPerTick`, JVM GC count/time and heap delta). For a test-scoped window usable in both CI and live mode, call [`helper.profileTicks`](../reference/helper-api.md#profiling-server-ticks) and assert inclusive millisecond limits with `assertMeanUnder` or `assertP95Under`.

`compare` works offline on either profile type, reports deltas and percentage changes, warns on environment mismatches (`javaVersion`, `turboMultiplier`, warmup/sample counts, `classesRedefined`, `interrupted`, `truncated`), and exits `1` when any requested regression budget is exceeded (`0` when within budget, `2` on invalid input). For a zero or negative baseline, `pctChange` is `null` and the signed delta remains available. If either window is truncated, `--max-alloc-regression-pct` exits `2`.

## Experiment history

```sh
python tools/hqa-live.py history --session-dir build/live
```

`history` reads completed runs in sequence order offline and reports test IDs, exit code, status, counts, wall time, applied changes, held cells, profile mean/p95 and failures. Replies with a non-OK code or empty result data appear with exit code `2`, the reply code, message and `restartRequired` flag.
