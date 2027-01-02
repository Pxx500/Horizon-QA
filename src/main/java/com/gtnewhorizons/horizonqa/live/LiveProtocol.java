package com.gtnewhorizons.horizonqa.live;

import java.io.IOException;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.TickProfile;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.InteractiveScenario;
import com.gtnewhorizons.horizonqa.internal.RunOptions;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.reload.AgentBridge;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanWarning;
import com.gtnewhorizons.horizonqa.report.AtomicReportWriter;
import com.gtnewhorizons.horizonqa.report.CaseResult;
import com.gtnewhorizons.horizonqa.report.RunResult;
import com.gtnewhorizons.horizonqa.report.StatusJsonReporter;
import com.gtnewhorizons.horizonqa.report.StepResult;

/** Protocol v1 filenames, envelopes and publication rules for a single JVM. */
final class LiveProtocol {

    private static final int VERSION = 1;
    static final Gson JSON = new GsonBuilder().serializeNulls()
        .create();

    final Path root;
    final String sessionId;

    LiveProtocol(Path root, String sessionId) {
        this.root = root.toAbsolutePath();
        this.sessionId = sessionId;
    }

    @Desugar
    record LiveRequest(long seq, String command, JsonObject args) {

        boolean flag(String key) throws RequestException {
            JsonElement value = args.get(key);
            if (value == null) return false;
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive()
                .isBoolean()) throw invalid("Expected boolean " + key);
            return value.getAsBoolean();
        }

        long scenarioSequence() throws RequestException {
            JsonElement value = args.get("seq");
            if (value == null || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive()
                    .isNumber()) {
                throw invalid("Expected a positive scenario sequence");
            }
            try {
                long parsed = Long.parseLong(value.getAsString());
                if (parsed < 1) throw invalid("Expected a positive scenario sequence");
                return parsed;
            } catch (NumberFormatException cause) {
                throw new RequestException(LiveCode.INVALID_REQUEST, "Expected a positive scenario sequence", cause);
            }
        }

        private static RequestException invalid(String message) {
            return new RequestException(LiveCode.INVALID_REQUEST, message);
        }

        private static List<String> strings(JsonObject args, String key) throws RequestException {
            if (!args.has(key)) return Collections.emptyList();
            if (!args.get(key)
                .isJsonArray()) throw invalid("Expected string array for " + key);
            List<String> values = new ArrayList<>();
            for (JsonElement element : args.getAsJsonArray(key)) {
                if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive()
                    .isString()
                    || element.getAsString()
                        .trim()
                        .isEmpty())
                    throw invalid("Expected non-empty strings for " + key);
                values.add(element.getAsString());
            }
            return values;
        }

        String tests() throws RequestException {
            return String.join(",", strings(args, "tests"));
        }

        Set<String> deletions(String root) throws RequestException {
            if (!args.has("deleted")) return Collections.emptySet();
            if (!args.get("deleted")
                .isJsonObject()) throw invalid("Expected deleted object");
            JsonObject deleted = args.getAsJsonObject("deleted");
            Set<String> paths = new LinkedHashSet<>(strings(deleted, root));
            for (String path : paths) {
                if (path.startsWith("/") || path.contains("\\")
                    || path.contains(":")
                    || ("/" + path + "/").contains("/../")) {
                    throw invalid("Expected a relative deleted path: " + path);
                }
            }
            return paths;
        }
    }

    static final class RequestException extends Exception {

        final LiveCode code;

        RequestException(LiveCode code, String message) {
            this(code, message, null);
        }

        RequestException(LiveCode code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }
    }

    static String sequence(long seq) {
        return String.format(Locale.ROOT, "%06d", seq);
    }

    Path stage(long seq) {
        return root.resolve("stage")
            .resolve(sequence(seq));
    }

    Path run(long seq) {
        return root.resolve("runs")
            .resolve(sequence(seq));
    }

    Path replyFile(long seq) {
        return root.resolve("replies")
            .resolve(sequence(seq) + ".reply.json");
    }

    private JsonObject envelope() {
        JsonObject json = new JsonObject();
        json.addProperty("protocol", VERSION);
        json.addProperty("sessionId", sessionId);
        return json;
    }

    void ready(int startupTests) throws IOException {
        ready(startupTests, false);
    }

    void ready(int startupTests, boolean participant) throws IOException {
        JsonObject json = envelope();
        json.addProperty("launchId", HorizonQAProperties.LAUNCH_ID);
        String runtime = ManagementFactory.getRuntimeMXBean()
            .getName();
        json.addProperty("pid", Long.parseLong(runtime.split("@", 2)[0]));
        json.addProperty("side", participant || HorizonQAMod.proxy.isClientLiveMode() ? "CLIENT" : "SERVER");
        json.addProperty("javaVersion", System.getProperty("java.version"));
        json.addProperty("startupTests", startupTests);
        JsonObject capabilities = new JsonObject();
        capabilities.addProperty("agent", AgentBridge.isAttached());
        capabilities.addProperty("enhancedRedefinition", AgentBridge.isEnhancedRedefinitionEnabled());
        capabilities.add(
            "commands",
            JSON.toJsonTree(
                participant ? Arrays.asList("status", "stop", "prepare", "apply", "abortPrepare")
                    : Arrays.asList(
                        "run",
                        "act",
                        "finish",
                        "prepare",
                        "apply",
                        "abortPrepare",
                        "status",
                        "stop",
                        "pause",
                        "resume",
                        "step",
                        "inspect",
                        "release",
                        "command",
                        "handoff",
                        "reclaim")));
        json.add("capabilities", capabilities);
        write(root.resolve("ready.json"), JSON.toJson(json));
    }

    void closed(String reason, String message) throws IOException {
        JsonObject json = envelope();
        json.addProperty("reason", reason);
        json.addProperty("message", message);
        write(root.resolve("closed.json"), JSON.toJson(json));
    }

    LiveRequest parse(long seq, String text) throws IOException {
        JsonReader reader = new JsonReader(new StringReader(text));
        JsonElement element = JSON.getAdapter(JsonElement.class)
            .read(reader);
        if (!element.isJsonObject() || reader.peek() != JsonToken.END_DOCUMENT) {
            throw new IllegalArgumentException("Expected one request object");
        }
        JsonObject json = element.getAsJsonObject();
        if (!numberEquals(json.get("protocol"), VERSION)) throw new IllegalArgumentException("Expected protocol 1");
        if (seq <= 0 || !numberEquals(json.get("seq"), seq)) {
            throw new IllegalArgumentException("Expected positive seq matching request filename");
        }
        if (!sessionId.equals(CellInspector.string(json.get("sessionId"))))
            throw new IllegalArgumentException("Wrong sessionId");
        String command = CellInspector.string(json.get("command"));
        if (command.trim()
            .isEmpty()) throw new IllegalArgumentException("Missing command");
        if (!json.has("args") || !json.get("args")
            .isJsonObject()) throw new IllegalArgumentException("Expected args object");
        return new LiveRequest(seq, command, json.getAsJsonObject("args"));
    }

    private static boolean numberEquals(JsonElement value, long expected) {
        return value != null && value.isJsonPrimitive()
            && value.getAsJsonPrimitive()
                .isNumber()
            && Long.toString(expected)
                .equals(value.getAsString());
    }

    String reply(LiveRequest request, LiveCode code, String message, List<PlanWarning> warnings, JsonObject data) {
        JsonObject json = envelope();
        json.addProperty("seq", request.seq());
        json.addProperty("command", request.command());
        json.addProperty("code", code.name());
        json.addProperty("message", message);
        json.addProperty("restartRequired", code.restartRequired());
        json.add("warnings", JSON.toJsonTree(warnings, List.class));
        json.add("data", data);
        return JSON.toJson(json);
    }

    /** Reissue the settled run result without keeping completed scenarios in memory. */
    String completedScenario(long seq, LiveRequest target) throws IOException {
        Path file = run(seq).resolve("live.json");
        if (!Files.isRegularFile(file)) return null;
        JsonObject saved;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            saved = JSON.fromJson(reader, JsonObject.class);
        }
        if (!numberEquals(saved.get("protocol"), VERSION) || !numberEquals(saved.get("seq"), seq)
            || !sessionId.equals(CellInspector.string(saved.get("sessionId")))
            || !"run".equals(CellInspector.string(saved.get("command")))
            || !saved.getAsJsonObject("data")
                .has("interactive"))
            return null;
        return addressedTo(saved, target);
    }

    /** Replaces the outcome when settlement fails, keeping the run's test data for history and retries. */
    static String withOutcome(String json, LiveCode code, String message) {
        JsonObject result = JSON.fromJson(json, JsonObject.class);
        result.addProperty("code", code.name());
        result.addProperty("message", message);
        return JSON.toJson(result);
    }

    static String addressedTo(JsonObject result, LiveRequest target) {
        result.addProperty("seq", target.seq());
        result.addProperty("command", target.command());
        return JSON.toJson(result);
    }

    void respond(LiveRequest request, LiveCode code, String message, JsonObject data) throws IOException {
        write(replyFile(request.seq()), reply(request, code, message, Collections.emptyList(), data));
    }

    static JsonObject profileSummary(TickProfile profile) {
        JsonObject summary = new JsonObject();
        summary.addProperty(
            "file",
            profile.artifactFile()
                .getAbsolutePath());
        JsonObject full = profile.result()
            .toJson();
        for (String key : new String[] { "minMs", "meanMs", "p50Ms", "p95Ms", "p99Ms", "effectiveTps",
            "allocatedBytesPerTick", "actualSampleTicks", "requestedSampleTicks", "interrupted", "truncated" }) {
            summary.add(key, full.get(key));
        }
        return summary;
    }

    static JsonObject scenarioSummary(InteractiveScenario.Snapshot snapshot) {
        JsonObject data = new JsonObject();
        data.addProperty("seq", snapshot.seq());
        data.addProperty("testId", snapshot.testId());
        data.addProperty(
            "phase",
            snapshot.phase()
                .name());
        data.addProperty("verdict", snapshot.verdict());
        JsonArray actions = new JsonArray();
        for (InteractiveScenario.ActionSummary action : snapshot.actions()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("action", action.action());
            entry.addProperty("outcome", action.outcome());
            entry.addProperty("ticks", action.ticks());
            entry.addProperty("message", action.message());
            actions.add(entry);
        }
        data.add("actions", actions);
        return data;
    }

    static JsonObject bodyResultData(InteractiveScenario.BodyResult body, InteractiveScenario.Snapshot snapshot,
        JsonObject applied) {
        JsonObject data = new JsonObject();
        if (body.action() != null) data.addProperty("action", body.action());
        data.addProperty("outcome", body.outcome());
        data.addProperty("message", body.message());
        data.addProperty("ticks", body.ticks());
        JsonArray steps = new JsonArray();
        for (StepResult step : body.steps()) steps.add(StatusJsonReporter.step(step));
        data.add("steps", steps);
        data.add("applied", applied);
        data.add("scenario", scenarioSummary(snapshot));
        return data;
    }

    static JsonObject runData(RunResult result, RunOptions options, JsonObject applied, HeldCells held) {
        JsonObject data = new JsonObject();
        data.addProperty("exitCode", result.exitCode());
        JsonObject counts = new JsonObject();
        counts.addProperty("passed", result.passed());
        counts.addProperty("failed", result.failed());
        counts.addProperty("timedOut", result.timedOut());
        counts.addProperty("skipped", result.skipped());
        counts.addProperty(
            "error",
            result.cases()
                .stream()
                .filter(CaseResult::error)
                .count());
        data.add("counts", counts);
        JsonArray tests = new JsonArray();
        for (CaseResult test : result.cases()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", test.id());
            entry.addProperty(
                "status",
                test.status()
                    .name());
            entry.addProperty("message", test.failureMessage());
            tests.add(entry);
        }
        data.add("tests", tests);
        JsonObject reports = new JsonObject();
        reports.addProperty(
            "status",
            options.statusFile()
                .getAbsolutePath());
        reports.addProperty(
            "junit",
            options.junitFile()
                .getAbsolutePath());
        data.add("reports", reports);
        data.addProperty(
            "artifacts",
            options.artifactsRoot()
                .getAbsolutePath());
        data.add("applied", applied);
        data.add("held", JSON.toJsonTree(held));
        return data;
    }

    static void write(Path file, String json) throws IOException {
        AtomicReportWriter.writeNew(file, json);
    }

    static void move(Path source, Path target) throws IOException {
        AtomicReportWriter.moveExclusive(source, target);
    }
}
