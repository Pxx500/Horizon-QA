package com.gtnewhorizons.horizonqa.live;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.minecraft.launchwrapper.Launch;
import net.minecraft.launchwrapper.LaunchClassLoader;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.gtnewhorizons.horizonqa.internal.GameTestRegistry;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.RequestException;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.reload.AgentBridge;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanBlocker;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanWarning;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlanner;
import com.gtnewhorizons.horizonqa.live.reload.ClassReplay;
import com.gtnewhorizons.horizonqa.live.reload.ClassReplay.FidelityVerdict;
import com.gtnewhorizons.horizonqa.live.reload.ReloadState;

/** Holds one transaction on the owning game thread. No staged bytes are published during preparation. */
final class LiveReload {

    private final LiveProtocol protocol;
    final ReloadState state;
    private final ClassReplay replay = new ClassReplay();
    private String transaction;
    private Batch prepared;
    private Batch applied;

    LiveReload(LiveProtocol protocol) throws IOException {
        this.protocol = protocol;
        state = new ReloadState(protocol.root.resolve("baseline"));
    }

    private static String transaction(LiveRequest request) {
        String id = CellInspector.string(
            request.args()
                .get("transaction"));
        if (id.isEmpty()) throw new IllegalArgumentException("Expected transaction ID");
        return id;
    }

    private void clear() {
        transaction = null;
        prepared = null;
        applied = null;
    }

    void dispatch(LiveRequest request, boolean server) throws IOException, RequestException {
        String id = transaction(request);
        JsonObject data = new JsonObject();
        data.addProperty("transaction", id);
        Batch batch;
        switch (request.command()) {
            case "prepare" -> {
                clear();
                batch = new Batch();
                batch.prepare(protocol, request, state, replay);
                prepared = batch;
                transaction = id;
            }
            case "abortPrepare" -> {
                if (id.equals(transaction) && prepared != null) clear();
                protocol.respond(request, LiveCode.OK, null, data);
                return;
            }
            case "apply" -> {
                if (!id.equals(transaction) || prepared == null)
                    throw new RequestException(LiveCode.INVALID_STATE, "No matching prepared reload");
                batch = prepared;
                clear();
                batch.apply(protocol, state);
                data.add("applied", batch.applied());
                if (server) {
                    transaction = id;
                    applied = batch;
                }
            }
            default -> throw new RequestException(LiveCode.UNSUPPORTED_COMMAND, request.command());
        }
        LiveProtocol
            .write(protocol.replyFile(request.seq()), protocol.reply(request, LiveCode.OK, null, batch.warnings, data));
    }

    Batch forRun(LiveRequest request, Batch batch) throws IOException, RequestException {
        if (request.args()
            .has("transaction")) {
            if (!transaction(request).equals(transaction) || applied == null)
                throw new RequestException(LiveCode.INVALID_STATE, "No matching applied reload");
            Batch result = applied;
            clear();
            return result;
        }
        if (MultiplayerFiles.server())
            throw new RequestException(LiveCode.INVALID_STATE, "Prepare and apply on every participant before running");
        clear();
        batch.prepare(protocol, request, state, replay);
        batch.apply(protocol, state);
        return batch;
    }

    /** Plans and applies strictly add-only classes for an open interactive scenario action. */
    Batch forAction(LiveRequest request, ClassPlan preparationPlan) throws IOException, RequestException {
        clear();
        Batch batch = new Batch();
        batch.prepareAddOnly(protocol, request, state, preparationPlan);
        batch.apply(protocol, state);
        return batch;
    }

    static final class Batch {

        ClassPlan plan;
        private final Map<Class<?>, byte[]> replacements = new LinkedHashMap<>();
        private final Map<String, String> appliedShas = new LinkedHashMap<>();
        final List<PlanWarning> warnings = new ArrayList<>();
        private final JsonArray redefined = new JsonArray();
        private final JsonArray restored = new JsonArray();
        private final JsonArray dynamic = new JsonArray();
        private final JsonArray unloadable = new JsonArray();

        private static ClassPlan planChanges(LiveProtocol protocol, LiveRequest request, ReloadState state)
            throws IOException, RequestException {
            state.reconcileDynamic(name -> AgentBridge.definedBytes(name) != null);
            return ClassPlanner.plan(
                protocol.root.resolve("baseline"),
                protocol.stage(request.seq()),
                request.deletions("mod"),
                request.deletions("test"),
                state);
        }

        private static void rejectBlocked(ClassPlan plan) throws RequestException {
            if (!plan.blockers()
                .isEmpty()) {
                PlanBlocker blocker = plan.blockers()
                    .get(0);
                throw new RequestException(
                    LiveCode.valueOf(blocker.code()),
                    blocker.subject() + ": " + blocker.message());
            }
        }

        private void validateDynamicClasses() throws RequestException {
            if (!plan.dynamicClasses()
                .isEmpty()
                || !plan.removedDynamicClasses()
                    .isEmpty()) {
                requireAgent();
                for (Map.Entry<String, byte[]> entry : plan.dynamicClasses()
                    .entrySet()) {
                    AgentBridge.checkName(entry.getKey(), entry.getValue());
                }
            }
        }

        void prepare(LiveProtocol protocol, LiveRequest request, ReloadState state, ClassReplay replay)
            throws IOException, RequestException {
            plan = planChanges(protocol, request, state);
            warnings.addAll(plan.warnings());
            rejectBlocked(plan);
            validateDynamicClasses();
            prepareRedefinitions(state, replay);
        }

        void prepareAddOnly(LiveProtocol protocol, LiveRequest request, ReloadState state, ClassPlan preparationPlan)
            throws IOException, RequestException {
            ClassPlan raw = planChanges(protocol, request, state);
            rejectBlocked(raw);
            for (PlanWarning warning : raw.warnings()) {
                if ("CLASS_NOT_UNLOADED".equals(warning.code()) && state.isDefinedDynamic(warning.subject())) continue;
                warnings.add(warning);
            }
            Map<String, byte[]> prepResources = preparationPlan == null ? Collections.emptyMap()
                : preparationPlan.overlayResources();
            for (Map.Entry<String, byte[]> entry : raw.overlayResources()
                .entrySet()) {
                if (!Arrays.equals(entry.getValue(), prepResources.get(entry.getKey()))) {
                    warnings.add(
                        new PlanWarning(
                            "RESOURCE_NOT_RELOADED",
                            entry.getKey(),
                            "Structure resources keep the preparation overlay during an interactive scenario"));
                }
            }
            Set<String> prepDeleted = preparationPlan == null ? Collections.emptySet()
                : preparationPlan.deletedStructureResources();
            for (String path : raw.deletedStructureResources()) {
                if (!prepDeleted.contains(path)) {
                    warnings.add(
                        new PlanWarning(
                            "RESOURCE_NOT_RELOADED",
                            path,
                            "Structure resources keep the preparation overlay during an interactive scenario"));
                }
            }
            if (!raw.redefineClasses()
                .isEmpty()) {
                String first = raw.redefineClasses()
                    .keySet()
                    .iterator()
                    .next();
                String action = raw.restoredClasses()
                    .contains(first) ? "restoring" : "redefining";
                throw new RequestException(
                    LiveCode.INVALID_STATE,
                    "Interactive actions are add-only; " + action
                        + " class "
                        + first
                        + " requires finish and a new run");
            }
            for (String name : raw.dynamicClasses()
                .keySet()) {
                if (state.isStagedDynamic(name)) {
                    throw new RequestException(
                        LiveCode.INVALID_STATE,
                        "Interactive actions are add-only; modifying staged class " + name
                            + " requires finish and a new run");
                }
            }
            plan = new ClassPlan(
                Collections.emptyMap(),
                Collections.emptySet(),
                Collections.emptyMap(),
                raw.dynamicClasses(),
                Collections.emptySet(),
                Collections.emptyMap(),
                Collections.emptySet(),
                Collections.emptyMap(),
                Collections.emptySet(),
                Collections.emptyList(),
                Collections.emptyList());
            validateDynamicClasses();
        }

        void apply(LiveProtocol protocol, ReloadState state) throws IOException, RequestException {
            try {
                Optional<String> conflict = state.apply(protocol.root.resolve("dynamic"), plan, replacements);
                if (conflict.isPresent()) {
                    throw new RequestException(
                        LiveCode.INVALID_STATE,
                        conflict.get() + " loaded during planning, retry the run");
                }
            } catch (RuntimeException | LinkageError failure) {
                String hint = failure instanceof UnsupportedOperationException
                    && !AgentBridge.isEnhancedRedefinitionEnabled()
                        ? " (structural changes require JetBrains Runtime 17+ with -XX:+AllowEnhancedClassRedefinition)"
                        : "";
                throw new RequestException(
                    LiveCode.REDEFINE_FAILED,
                    "JVM rejected redefinition of " + appliedShas.keySet() + hint + ": " + failure,
                    failure);
            }
            state.commitApplied(appliedShas);
            for (String name : plan.dynamicClasses()
                .keySet()) dynamic.add(new JsonPrimitive(name));
            for (String name : appliedShas.keySet()) {
                (plan.restoredClasses()
                    .contains(name) ? restored : redefined).add(new JsonPrimitive(name));
            }
        }

        private static void requireAgent() throws RequestException {
            if (!AgentBridge.isAttached() || !AgentBridge.isRedefineClassesSupported()) {
                throw new RequestException(
                    LiveCode.AGENT_NOT_ATTACHED,
                    "Class changes require the live agent with redefinition support");
            }
        }

        private void prepareRedefinitions(ReloadState state, ClassReplay replay) throws IOException, RequestException {
            if (plan.redefineTargetShas()
                .isEmpty()) return;
            requireAgent();
            if (AgentBridge.isEnhancedRedefinitionEnabled()) {
                warnings.add(
                    new PlanWarning("STALE_INSTANCE_STATE", "JVM", "Existing instances retain their field values"));
            }
            for (Map.Entry<String, byte[]> entry : plan.redefineClasses()
                .entrySet()) {
                String name = entry.getKey();
                if (plan.activeHolderClasses()
                    .containsKey(name) && AgentBridge.definedBytes(name) == null
                    && GameTestRegistry.isGatedHolder(entry.getValue())) continue;
                Class<?> type = load(name, state);
                if (type == null) continue;
                try {
                    byte[] baseline = state.baselineBytes(name);
                    byte[] defined = AgentBridge.definedBytes(name);
                    FidelityVerdict verdict;
                    byte[] bytes;
                    final LaunchClassLoader loader = Launch.classLoader;
                    synchronized (loader) {
                        verdict = replay.checkFidelity(name, baseline, defined, loader);
                        if (!verdict.redefinable())
                            throw new RequestException(LiveCode.TRANSFORMED_CLASS_BLOCKED, verdict.reason());
                        bytes = ClassReplay.replay(name, entry.getValue(), loader);
                    }
                    AgentBridge.checkName(name, bytes);
                    if (!AgentBridge.isEnhancedRedefinitionEnabled()
                        && ClassReplay.schemaChanged(verdict.replayedBaseline(), bytes)) {
                        throw new RequestException(
                            LiveCode.STRUCTURE_CHANGE_UNSUPPORTED,
                            name + ": structural edits require enhanced redefinition");
                    }
                    checkInitializer(name, verdict.replayedBaseline(), bytes);
                    replacements.put(type, bytes);
                    appliedShas.put(
                        name,
                        plan.redefineTargetShas()
                            .get(name));
                } catch (RuntimeException | LinkageError failure) {
                    throw new RequestException(LiveCode.TRANSFORMED_CLASS_BLOCKED, name + ": " + failure, failure);
                }
            }
        }

        void checkInitializer(String name, byte[] baseline, byte[] bytes) throws RequestException {
            if (!ClassReplay.hasStaticInitializerChanged(baseline, bytes)) return;
            if (ClassReplay.isSynthetic(bytes)) {
                throw new RequestException(
                    LiveCode.STRUCTURE_CHANGE_UNSUPPORTED,
                    name + ": Synthetic static initializer changed (for example an enum switch map); restart required");
            }
            warnings
                .add(new PlanWarning("STATIC_INIT_CHANGED", name, "Redefinition does not rerun static initializers"));
        }

        Class<?> load(String name, ReloadState state) throws RequestException {
            if (!state.isUnloadable(name)) {
                try {
                    return Class.forName(name, false, Launch.classLoader);
                } catch (ClassNotFoundException | RuntimeException | LinkageError failure) {
                    if (!wrongSide(failure))
                        throw new RequestException(LiveCode.CLASS_NOT_LOADED, name + ": " + failure, failure);
                    state.markUnloadable(name);
                }
            }
            unloadable.add(new JsonPrimitive(name));
            warnings.add(new PlanWarning("CLASS_UNLOADABLE_ON_SIDE", name, "Class is unavailable on this side"));
            return null;
        }

        static boolean wrongSide(Throwable failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                String message = cause.getMessage();
                if (message != null && message.contains("invalid side ")) return true;
            }
            return false;
        }

        boolean hasChanges() {
            return redefined.size() > 0 || restored.size() > 0 || dynamic.size() > 0 || unloadable.size() > 0;
        }

        JsonObject applied() {
            JsonObject applied = new JsonObject();
            applied.add("redefined", redefined);
            applied.add("restored", restored);
            applied.add("dynamic", dynamic);
            applied.add("unloadable", unloadable);
            return applied;
        }
    }
}
