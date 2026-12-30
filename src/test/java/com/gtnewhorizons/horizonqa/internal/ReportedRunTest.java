package com.gtnewhorizons.horizonqa.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Element;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.internal.InvalidBatchHook.HookPhase;
import com.gtnewhorizons.horizonqa.report.CaseResult;
import com.gtnewhorizons.horizonqa.report.IssueResult;
import com.gtnewhorizons.horizonqa.report.RunResult;

public class ReportedRunTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private String originalUserDir;

    @Before
    public void useTemporaryReportDirectory() {
        originalUserDir = System.getProperty("user.dir");
        System.setProperty(
            "user.dir",
            temporaryFolder.getRoot()
                .getAbsolutePath());
    }

    @After
    public void resetExecution() {
        ReportedRun.shutdown();
        GameTestRunner.shutdown();
        ReportedRun.clearLastResult();
        if (originalUserDir == null) {
            System.clearProperty("user.dir");
        } else {
            System.setProperty("user.dir", originalUserDir);
        }
        LifecycleHooks.calls.clear();
        LifecycleHooks.mutated = false;
    }

    @Test
    public void batchLaunchCannotReplaceInteractiveOwner() {
        int[] interactiveStarts = new int[1];
        int[] configurationChecks = new int[1];
        GameTestRunner interactive = new GameTestRunner();
        assertTrue(
            interactive.tryStart(
                GameTestRunner.Kind.INTERACTIVE,
                () -> interactive.scheduleOnFirstTick(() -> interactiveStarts[0]++)));
        ReportedRun run = new ReportedRun(
            catalog(Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap()),
            Collections.emptyList(),
            Collections.emptyList(),
            () -> {
                configurationChecks[0]++;
                return Collections.emptyList();
            });

        ReportedRun.StartStatus status = run.start();
        GameTestRunner.handleTickStart();

        assertEquals(ReportedRun.StartStatus.ALREADY_ACTIVE, status);
        assertEquals(1, interactiveStarts[0]);
        assertEquals(0, configurationChecks[0]);
    }

    @Test
    public void configurationIssuesAreEvaluatedAfterClaimAndBlockExecution() {
        int[] configurationChecks = new int[1];
        IssueResult issue = new IssueResult(
            "config:test",
            "CONFIG_ERROR",
            "horizonqa.configuration",
            "test configuration",
            "invalid configuration",
            "",
            true);
        ReportedRun run = new ReportedRun(
            catalog(Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap()),
            Collections.emptyList(),
            Collections.emptyList(),
            () -> {
                configurationChecks[0]++;
                return Collections.singletonList(issue);
            });

        assertEquals(ReportedRun.StartStatus.COMPLETED, run.start());

        assertEquals(1, configurationChecks[0]);
        assertEquals(
            "config:test",
            ReportedRun.lastResult()
                .issues()
                .get(0)
                .id());
        assertEquals(
            2,
            ReportedRun.lastResult()
                .exitCode());
        assertFalse(GameTestRunner.isBatchActive());
    }

    @Test
    public void commandSelectionIsDistinctFromTheAutomaticPolicyInBothReports() throws Exception {
        ReportedRun run = new ReportedRun(
            catalog(Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap()),
            Collections.emptyList(),
            Collections.emptyList());
        assertEquals(ReportedRun.StartStatus.COMPLETED, run.startCommand());
        assertEquals(
            "manual",
            ReportedRun.lastResult()
                .selectionMode());
        File directory = temporaryFolder.getRoot();
        String json = new String(
            Files.readAllBytes(new File(directory, "horizonqa-result.json").toPath()),
            StandardCharsets.UTF_8);
        String junit = new String(
            Files.readAllBytes(new File(directory, "TEST-horizonqa.xml").toPath()),
            StandardCharsets.UTF_8);
        assertTrue(json.contains("\"selectionMode\": \"manual\""));
        assertTrue(junit.contains("name=\"horizonqa.selectionMode\" value=\"manual\""));
    }

    @Test
    public void liveCompletionSeesIdleRunnerAndPreservesPreviousResult() throws Exception {
        new ReportedRun(GameTestCatalog.empty(), Collections.emptyList(), Collections.emptyList()).start();
        RunResult previous = ReportedRun.lastResult();
        assertNotNull(previous);
        String id = "mod:Suite.pending";
        List<GameTestDefinition> tests = Collections.singletonList(definition(id, true));
        File directory = temporaryFolder.newFolder("live");
        RunOptions options = RunOptions.live(id, false, directory, "session-1", null);
        List<RunResult> completed = new ArrayList<>();
        ReportedRun run = new ReportedRun(
            catalog(tests, Collections.emptyMap(), Collections.emptyMap()),
            tests,
            Collections.emptyList(),
            Collections::emptyList,
            options,
            result -> {
                assertFalse(GameTestRunner.isBatchActive());
                assertFalse(ReportedRun.requestAbort("already finished"));
                assertNull(RunScope.activeArtifactsRoot());
                assertTrue(new File(directory, "TEST-horizonqa.xml").isFile());
                assertTrue(new File(directory, "horizonqa-result.json").isFile());
                completed.add(result);
            },
            GridSweeper::clearCells,
            () -> {});

        assertEquals(ReportedRun.StartStatus.STARTED, run.start());
        assertEquals(new File(directory, "artifacts"), RunScope.activeArtifactsRoot());
        assertTrue(ReportedRun.requestAbort("cancelled"));
        GameTestRunner.handleTickStart();

        assertEquals(1, completed.size());
        assertEquals(
            2,
            completed.get(0)
                .exitCode());
        assertEquals(
            "ci",
            completed.get(0)
                .mode());
        assertSame(previous, ReportedRun.lastResult());
    }

    @Test
    public void liveSweepRunsAfterHooksAndBeforeReportsAndReleaseEvenOnFailure() throws Exception {
        RunOptions options = RunOptions.live("mod", false, temporaryFolder.getRoot(), "session-1", null);
        List<GameTestDefinition> tests = Collections.singletonList(definition("mod:Suite.blocked", true, "cleanup"));
        GameTestCatalog catalog = catalog(
            tests,
            Collections.singletonMap("cleanup", Collections.singletonList(LifecycleHooks.class.getMethod("bFail"))),
            Collections.singletonMap("cleanup", Collections.singletonList(LifecycleHooks.class.getMethod("restore"))));
        List<String> calls = LifecycleHooks.calls;
        List<RunResult> completed = new ArrayList<>();
        ReportedRun run = new ReportedRun(
            catalog,
            tests,
            Collections.emptyList(),
            Collections::emptyList,
            options,
            result -> {
                assertNull(RunScope.activeArtifactsRoot());
                assertFalse(GameTestRunner.isBatchActive());
                assertFalse(ReportedRun.requestAbort("finished"));
                assertTrue(
                    options.junitFile()
                        .isFile());
                assertTrue(
                    options.statusFile()
                        .isFile());
                calls.add("complete");
                completed.add(result);
            },
            (world, cells) -> {
                calls.add("sweep");
                assertFalse(
                    options.junitFile()
                        .isFile());
                assertFalse(
                    options.statusFile()
                        .isFile());
                throw new IllegalStateException("sweep broke");
            },
            () -> {
                calls.add("release");
                assertTrue(GameTestRunner.isBatchActive());
                assertSame(options.artifactsRoot(), RunScope.activeArtifactsRoot());
            });

        assertEquals(ReportedRun.StartStatus.STARTED, run.start());
        GameTestRunner.handleTickStart();

        assertEquals(Arrays.asList("fail", "restore", "sweep", "release", "complete"), calls);
        assertEquals(1, completed.size());
        List<IssueResult> issues = completed.get(0)
            .issues();
        assertEquals(2, issues.size());
        assertEquals(
            CaseResult.CLEANUP_ERROR,
            issues.get(1)
                .kind());
        assertTrue(
            issues.get(1)
                .message()
                .contains("sweep broke"));
        assertNull(ReportedRun.lastResult());
    }

    @Test
    public void failedFixturesAreObservedBeforeCleanupAndOnlyTheirSweepAndTicketsAreDeferred() throws Exception {
        List<String> calls = new ArrayList<>();
        RunOptions options = RunOptions
            .live("", true, temporaryFolder.getRoot(), "session-1", null, (instance, cell) -> {
                calls.add("observe " + cell.testId() + " " + instance.getStatus());
                throw new IllegalStateException("snapshot unavailable");
            });
        List<TestCell> swept = new ArrayList<>();
        ReportedRun run = new ReportedRun(
            GameTestCatalog.empty(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections::emptyList,
            options,
            result -> {},
            (world, cells) -> swept.addAll(cells),
            () -> calls.add("release"));
        TestCell pass = new TestCell("mod:Suite.pass", 0, 64, 0, 0, 64, 0, 4, 68, 4);
        TestCell fail = new TestCell("mod:Suite.fail", 8, 64, 0, 8, 64, 0, 12, 68, 4);
        GameTestInstance passing = new GameTestInstance(definition(pass.testId(), true), 0, 64, 0);
        GameTestInstance failing = new GameTestInstance(definition(fail.testId(), false), 8, 64, 0);
        passing.observeFailure(options, pass);
        failing.observeFailure(options, fail);
        passing.start(null);
        failing.start(null);
        failing.addCleanup(() -> calls.add("cleanup"));
        passing.succeed();
        failing.fail("expected failure");
        assertTrue(failing.isDone());
        assertEquals(GameTestStatus.FAILED, failing.getStatus());
        assertEquals(Arrays.asList("observe mod:Suite.fail FAILED", "cleanup"), calls);
        List<TestCell> held = run.sweepAndRelease(
            new ArrayList<>(Arrays.asList(pass, fail)),
            Arrays.asList(CaseResult.from(passing), CaseResult.from(failing)));
        assertEquals(Collections.singletonList(fail), held);
        assertEquals(Collections.singletonList(pass), swept);
        assertFalse(calls.contains("release"));

        swept.clear();
        assertTrue(
            run.sweepAndRelease(
                new ArrayList<>(Collections.singletonList(pass)),
                Collections.singletonList(CaseResult.from(passing)))
                .isEmpty());
        assertEquals(Collections.singletonList(pass), swept);
        assertEquals("release", calls.get(2));
    }

    @Test
    public void sweepFailureChangesSuccessfulReportsToInfrastructureErrors() throws Exception {
        RunOptions options = RunOptions.live("", true, temporaryFolder.getRoot(), "session-1", null);
        List<RunResult> completed = new ArrayList<>();
        ReportedRun run = new ReportedRun(
            GameTestCatalog.empty(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections::emptyList,
            options,
            completed::add,
            (world, cells) -> { throw new IllegalStateException("sweep broke"); },
            () -> {});
        assertEquals(ReportedRun.StartStatus.COMPLETED, run.start());
        RunResult result = completed.get(0);
        assertEquals(2, result.exitCode());
        IssueResult issue = result.issues()
            .get(0);
        assertEquals(CaseResult.CLEANUP_ERROR, issue.kind());
        try (Reader reader = Files.newBufferedReader(
            options.statusFile()
                .toPath())) {
            JsonObject status = new Gson().fromJson(reader, JsonObject.class);
            assertEquals(
                result.exitCode(),
                status.get("exitCode")
                    .getAsInt());
            assertEquals(
                1,
                status.getAsJsonArray("issues")
                    .size());
            JsonObject cleanup = status.getAsJsonArray("issues")
                .get(0)
                .getAsJsonObject();
            assertEquals(
                issue.kind(),
                cleanup.get("kind")
                    .getAsString());
            assertEquals(
                issue.message(),
                cleanup.get("message")
                    .getAsString());
        }
        Element suite = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(options.junitFile())
            .getDocumentElement();
        assertEquals("1", suite.getAttribute("errors"));
        assertEquals(
            Integer.toString(result.exitCode()),
            XPathFactory.newInstance()
                .newXPath()
                .evaluate("properties/property[@name='horizonqa.exitCode']/@value", suite));
        Element error = (Element) suite.getElementsByTagName("error")
            .item(0);
        assertEquals(issue.kind(), error.getAttribute("type"));
        assertEquals(issue.message(), error.getAttribute("message"));
    }

    @Test
    public void ordinaryRunReleasesBeforeReportsAndNeverSweeps() {
        RunOptions options = RunOptions.fromProperties(false);
        List<String> calls = new ArrayList<>();
        ReportedRun run = new ReportedRun(
            GameTestCatalog.empty(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections::emptyList,
            options,
            null,
            (world, cells) -> calls.add("sweep"),
            () -> {
                calls.add("release");
                assertFalse(
                    options.junitFile()
                        .exists());
                assertFalse(
                    options.statusFile()
                        .exists());
            });
        assertEquals(ReportedRun.StartStatus.COMPLETED, run.start());
        assertEquals(Collections.singletonList("release"), calls);
        assertEquals(
            0,
            ReportedRun.lastResult()
                .exitCode());
        assertTrue(
            options.junitFile()
                .isFile());
        assertTrue(
            options.statusFile()
                .isFile());
    }

    @Test
    public void liveStartupFatalErrorClearsArtifactsAndRunner() {
        RunOptions options = RunOptions.live("mod", false, temporaryFolder.getRoot(), "session-1", null);
        ReportedRun run = new ReportedRun(
            GameTestCatalog.empty(),
            Collections.emptyList(),
            Collections.emptyList(),
            () -> { throw new InternalError("startup"); },
            options,
            null,
            GridSweeper::clearCells,
            () -> {});

        assertThrows(InternalError.class, run::start);
        assertNull(RunScope.activeArtifactsRoot());
        assertFalse(GameTestRunner.isBatchActive());
        assertFalse(ReportedRun.shutdown());
    }

    @Test
    public void fatalClientCrashReachesBothReportsEvenWithoutAnotherServerTick() throws Exception {
        List<GameTestDefinition> tests = Collections.singletonList(definition("mod:Suite.pending", true));
        ReportedRun run = new ReportedRun(
            catalog(tests, Collections.emptyMap(), Collections.emptyMap()),
            tests,
            Collections.emptyList());
        assertEquals(ReportedRun.StartStatus.STARTED, run.start());
        Thread client = new Thread(() -> ReportedRun.clientCrashed(new NoClassDefFoundError("example/RenderWidget")));
        client.start();
        client.join();
        assertNull(ReportedRun.lastResult());
        assertTrue(ReportedRun.shutdown());
        assertEquals(
            2,
            ReportedRun.lastResult()
                .exitCode());
        for (String file : Arrays.asList("TEST-horizonqa.xml", "horizonqa-result.json")) {
            String report = new String(
                java.nio.file.Files.readAllBytes(new File(temporaryFolder.getRoot(), file).toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(file, report.contains("NoClassDefFoundError: example/RenderWidget"));
        }
    }

    @Test
    public void fatalErrorStillWritesBothReports() throws Exception {
        List<GameTestDefinition> tests = Collections.singletonList(definition("mod:Suite.pending", true));
        Method fatal = FatalHooks.class.getMethod("outOfMemory");
        ReportedRun run = new ReportedRun(
            catalog(tests, Collections.singletonMap("", Collections.singletonList(fatal)), Collections.emptyMap()),
            tests,
            Collections.emptyList());
        assertEquals(ReportedRun.StartStatus.STARTED, run.start());

        assertThrows(OutOfMemoryError.class, GameTestRunner::handleTickStart);

        RunResult result = ReportedRun.lastResult();
        assertEquals(2, result.exitCode());
        assertEquals(1, result.incomplete());
        assertTrue(new File(temporaryFolder.getRoot(), "TEST-horizonqa.xml").isFile());
        assertTrue(new File(temporaryFolder.getRoot(), "horizonqa-result.json").isFile());
        assertFalse(GameTestRunner.isBatchActive());
    }

    @Test
    public void shutdownPublishesAbortedAndUnstartedCasesExactlyOnce() throws Exception {
        List<GameTestDefinition> tests = Collections.singletonList(definition("mod:Suite.pending", true));
        ReportedRun run = new ReportedRun(
            catalog(tests, Collections.emptyMap(), Collections.emptyMap()),
            tests,
            Collections.emptyList());
        assertEquals(ReportedRun.StartStatus.STARTED, run.start());

        assertTrue(ReportedRun.shutdown());
        RunResult result = ReportedRun.lastResult();
        assertFalse(ReportedRun.shutdown());

        assertSame(result, ReportedRun.lastResult());
        assertNotNull(result);
        assertEquals(2, result.exitCode());
        assertEquals(
            1,
            result.cases()
                .size());
        assertEquals(
            CaseResult.Status.NOT_STARTED,
            result.cases()
                .get(0)
                .status());
        assertEquals(
            "EXECUTION_ABORTED",
            result.cases()
                .get(0)
                .failureType());
        assertEquals(
            "runner:executionAborted",
            result.cases()
                .get(0)
                .blockedByIssueId());
        assertEquals(
            "EXECUTION_ABORTED",
            result.issues()
                .get(0)
                .kind());
        assertFalse(GameTestRunner.isBatchActive());
    }

    @Test
    public void beforeFailureStillRunsOwedAfterHooksExactlyOnce() throws Exception {
        Method mutate = LifecycleHooks.class.getMethod("aMutate");
        Method fail = LifecycleHooks.class.getMethod("bFail");
        Method restore = LifecycleHooks.class.getMethod("restore");
        Map<String, List<Method>> before = Collections.singletonMap("cleanup", Arrays.asList(fail, mutate));
        Map<String, List<Method>> after = Collections.singletonMap("cleanup", Collections.singletonList(restore));
        List<GameTestDefinition> tests = Collections.singletonList(definition("mod:Suite.blocked", true, "cleanup"));
        ReportedRun run = new ReportedRun(catalog(tests, before, after), tests, Collections.emptyList());

        assertEquals(ReportedRun.StartStatus.STARTED, run.start());
        GameTestRunner.handleTickStart();

        assertEquals(Arrays.asList("mutate", "fail", "restore"), LifecycleHooks.calls);
        assertFalse(LifecycleHooks.mutated);
        assertEquals(
            2,
            ReportedRun.lastResult()
                .exitCode());
        assertFalse(GameTestRunner.isBatchActive());
    }

    @Test
    public void sortsHookMethodsByDeclaringClassThenMethodName() throws Exception {
        Method beta = BetaHooks.class.getMethod("beta");
        Method zeta = AlphaHooks.class.getMethod("zeta");
        Method alpha = AlphaHooks.class.getMethod("alpha");

        List<Method> sorted = ReportedRun.sortedHookMethods(Arrays.asList(beta, zeta, alpha));

        assertEquals(Arrays.asList(alpha, zeta, beta), sorted);
    }

    @Test
    public void beforeHookFailureCreatesOneRootIssueAndSkippedCases() throws Exception {
        Method shouldNotRun = BeforeHooks.class.getMethod("shouldNotRun");
        Method failFirst = BeforeHooks.class.getMethod("failFirst");
        Method secondFailure = BeforeHooks.class.getMethod("secondFailure");

        BeforeHooks.calls.clear();
        List<Method> hooks = ReportedRun.sortedHookMethods(Arrays.asList(shouldNotRun, secondFailure, failFirst));
        List<IssueResult> issues = ReportedRun.invokeHooks(hooks, HookPhase.BEFORE, "", true, 2);

        assertEquals(1, issues.size());
        IssueResult rootIssue = issues.get(0);
        assertTrue(
            rootIssue.id()
                .startsWith("batchHook:before:default:"));
        assertTrue(
            rootIssue.id()
                .contains("#failFirst"));
        assertEquals("BEFORE_BATCH_ERROR", rootIssue.kind());
        assertTrue(
            rootIssue.details()
                .contains("affectedTests=2"));
        assertEquals(Collections.emptyList(), BeforeHooks.calls);

        List<CaseResult> skipped = ReportedRun.skippedCasesForBeforeFailure(
            Arrays.asList(definition("mod:Suite.required", true), definition("mod:Suite.optional", false)),
            rootIssue);

        assertEquals(2, skipped.size());
        assertEquals(
            CaseResult.Status.NOT_STARTED,
            skipped.get(0)
                .status());
        assertEquals(
            rootIssue.id(),
            skipped.get(0)
                .blockedByIssueId());
        assertTrue(
            skipped.get(0)
                .required());
        assertEquals(
            rootIssue.id(),
            skipped.get(1)
                .blockedByIssueId());
        assertFalse(
            skipped.get(1)
                .required());
    }

    @Test
    public void afterHookFailuresCreateIssuesAndContinueInOrder() throws Exception {
        Method secondFailure = AfterHooks.class.getMethod("secondFailure");
        Method recordsCall = AfterHooks.class.getMethod("recordsCall");
        Method firstFailure = AfterHooks.class.getMethod("firstFailure");

        AfterHooks.calls.clear();
        List<Method> hooks = ReportedRun.sortedHookMethods(Arrays.asList(secondFailure, recordsCall, firstFailure));
        List<IssueResult> issues = ReportedRun.invokeHooks(hooks, HookPhase.AFTER, "cleanup", false, 0);

        assertEquals(2, issues.size());
        assertEquals(
            "AFTER_BATCH_ERROR",
            issues.get(0)
                .kind());
        assertTrue(
            issues.get(0)
                .id()
                .contains("#firstFailure"));
        assertTrue(
            issues.get(1)
                .id()
                .contains("#secondFailure"));
        assertEquals(Collections.singletonList("recordsCall"), AfterHooks.calls);
    }

    private static GameTestDefinition definition(String id, boolean required) throws Exception {
        return definition(id, required, "");
    }

    private static GameTestDefinition definition(String id, boolean required, String batch) throws Exception {
        return new GameTestDefinition(
            id,
            TestDefinitions.class.getMethod("test", GameTestHelper.class),
            "",
            100,
            batch,
            required,
            0);
    }

    private static GameTestCatalog catalog(List<GameTestDefinition> tests, Map<String, List<Method>> before,
        Map<String, List<Method>> after) {
        return new GameTestCatalog(
            tests,
            before,
            after,
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList());
    }

    public static final class AlphaHooks {

        public static void alpha() {}

        public static void zeta() {}
    }

    public static final class BetaHooks {

        public static void beta() {}
    }

    public static final class BeforeHooks {

        static final List<String> calls = new ArrayList<>();

        public static void failFirst() {
            throw new IllegalStateException("setup broke");
        }

        public static void secondFailure() {
            throw new IllegalStateException("second setup broke");
        }

        public static void shouldNotRun() {
            calls.add("shouldNotRun");
        }
    }

    public static final class AfterHooks {

        static final List<String> calls = new ArrayList<>();

        public static void firstFailure() {
            throw new IllegalStateException("first cleanup broke");
        }

        public static void recordsCall() {
            calls.add("recordsCall");
        }

        public static void secondFailure() {
            throw new IllegalStateException("second cleanup broke");
        }
    }

    public static final class LifecycleHooks {

        static final List<String> calls = new ArrayList<>();
        static boolean mutated;

        public static void aMutate() {
            mutated = true;
            calls.add("mutate");
        }

        public static void bFail() {
            calls.add("fail");
            throw new AssertionError("setup broke");
        }

        public static void restore() {
            calls.add("restore");
            mutated = false;
        }
    }

    public static final class FatalHooks {

        public static void outOfMemory() {
            throw new OutOfMemoryError("fatal");
        }
    }

    public static final class TestDefinitions {

        public static void test(GameTestHelper helper) {}
    }
}
