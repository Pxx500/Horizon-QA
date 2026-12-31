package com.gtnewhorizons.horizonqa.client;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.network.NetworkManager;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.lwjgl.opengl.Display;

import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.client.live.LiveClientLifecycle;
import com.gtnewhorizons.horizonqa.internal.FatalErrors;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;
import com.gtnewhorizons.horizonqa.internal.ReportedRun;
import com.gtnewhorizons.horizonqa.internal.ScratchWorldMobs;
import com.gtnewhorizons.horizonqa.live.LiveGate;
import com.gtnewhorizons.horizonqa.report.IssueResult;
import com.gtnewhorizons.horizonqa.report.RunReportWriter;
import com.gtnewhorizons.horizonqa.report.RunResult;
import com.gtnewhorizons.horizonqa.report.SelectionPreviewReporter;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.LoaderState;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import io.netty.channel.Channel;

/** Bootstraps a unique scratch save and coordinates the two game threads without blocking either on test work */
public final class ClientTestRuntime {

    private static volatile boolean running = HorizonQAProperties.clientTestsEnabled() || MultiplayerFiles.client();
    // The Minecraft mixin and the runtime tick handler share ownership of the main window
    private static volatile boolean humanHandoff;
    private static volatile boolean soundEnabled = HorizonQAProperties.clientSoundEnabled();
    private static boolean testGuiScaleEnabled;
    // Client-thread diagnostic state, released after client cleanup has drained
    private static NetworkManager startupConnection;
    private final Runnable startTests;
    private final SelectionPreviewReporter preview;
    private final LiveClientLifecycle live = HorizonQAProperties.isLiveMode() ? new LiveClientLifecycle() : null;
    private int liveExitCode;
    private final MultiplayerClientRuntime lanHost = MultiplayerFiles.lanHost() ? new MultiplayerClientRuntime() : null;
    private final File stopRequest = new File(
        HorizonQAProperties.junitReportFile()
            .getAbsoluteFile()
            .getParentFile(),
        "stop-client");
    private long started;
    private volatile boolean ready;
    private boolean launched;
    private volatile boolean startedTests;
    // Publishes a completed immutable report from the server thread to client shutdown
    @SuppressWarnings("java:S3077")
    private volatile RunResult finished;
    private CompletableFuture<Void> shutdown;
    private long shutdownStarted;
    private int originalGuiScale;
    private String originalTitle;
    private String displayedProgress;

    public ClientTestRuntime(Runnable startTests) {
        this(startTests, null);
    }

    public ClientTestRuntime(Runnable startTests, SelectionPreviewReporter preview) {
        this.preview = preview;
        this.startTests = startTests;
        soundEnabled = HorizonQAProperties.clientSoundEnabled();
        running = true;
    }

    /** Input isolation and native focus suppression must change together. */
    public static boolean automationOwnsInput() {
        return !humanHandoff && HorizonQAProperties.clientAutomationEnabled();
    }

    /** Switches input ownership on the client thread. */
    public static void setHumanHandoff(boolean human) {
        Minecraft mc = Minecraft.getMinecraft();
        mc.setIngameNotInFocus();
        LwjglWindow.setHumanHandoff(human);
        if (human) {
            LwjglInput.end();
            LwjglInput.restoreInput();
        } else {
            LwjglInput.isolateInput();
        }
        humanHandoff = human;
        if (!human && mc.currentScreen == null) mc.setIngameFocus();
    }

    /** Stops pause and focus overrides as soon as the lab leaves its scratch world. */
    public static boolean isRunning() {
        return running;
    }

    static void enableTestGuiScale(GameSettings settings) {
        testGuiScaleEnabled = true;
        applyTestGuiScale(settings);
    }

    /** Uses the settings being loaded because Minecraft also loads options during GameSettings construction. */
    public static void applyTestGuiScale(GameSettings settings) {
        if (testGuiScaleEnabled) settings.guiScale = 1;
    }

    /** Effective automated-test or manual-lab audio level. Saving options retains the configured value. */
    public static float soundLevel(SoundCategory category, float configuredLevel) {
        // Automated clients still apply sound levels during teardown after finish() clears running
        if (HorizonQAProperties.clientAutomationEnabled()) return soundEnabled ? configuredLevel : 0.0F;
        if (!running) return configuredLevel;
        return switch (category) {
            case MUSIC, WEATHER, MOBS, ANIMALS -> 0.0F;
            case MASTER, BLOCKS -> 0.5F;
            default -> configuredLevel;
        };
    }

    /** Internal client-thread override. Saved volume settings remain unchanged */
    public static void setSoundEnabled(boolean enabled) {
        soundEnabled = enabled;
        Minecraft mc = Minecraft.getMinecraft();
        if (!enabled) mc.getSoundHandler()
            .stopSounds();
        mc.getSoundHandler()
            .setSoundLevel(SoundCategory.MASTER, mc.gameSettings.getSoundLevel(SoundCategory.MASTER));
    }

    /** Records the actual local connection returned by Minecraft's integrated-server bootstrap */
    public static void recordStartupConnection(NetworkManager connection) {
        if (!running) return;
        startupConnection = connection;
        Minecraft mc = Minecraft.getMinecraft();
        HorizonQAMod.LOG.info(
            "CLIENT_TEST integratedConnection screen={} {}",
            mc.currentScreen == null ? "<none>"
                : mc.currentScreen.getClass()
                    .getName(),
            connectionDetails(connection));
    }

    /** Identifies the caller when a startup connection is left behind the main menu */
    public static void recordStartupScreenChange(GuiScreen requested) {
        if (!running || !(requested instanceof GuiMainMenu)) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld == null && mc.getIntegratedServer() != null) {
            HorizonQAMod.LOG.warn(
                "CLIENT_TEST main menu requested during integrated startup\n{}",
                ExceptionUtils.getStackTrace(new Throwable("Main menu requested before client world readiness")));
        }
    }

    private static String connectionDetails(NetworkManager connection) {
        if (connection == null) return "connection=<none>";
        Channel channel = connection.channel();
        if (channel == null) return "connection=" + connection + ", channel=<none>";
        return "channelOpen=" + channel.isOpen()
            + ", channelActive="
            + channel.isActive()
            + ", autoRead="
            + channel.config()
                .isAutoRead()
            + ", connectionState="
            + channel.attr(NetworkManager.attrKeyConnectionState)
                .get()
            + ", handler="
            + (connection.getNetHandler() == null ? "<none>"
                : connection.getNetHandler()
                    .getClass()
                    .getName())
            + ", pipeline="
            + channel.pipeline()
                .names()
            + ", disconnect="
            + (connection.getExitMessage() == null ? "<none>"
                : connection.getExitMessage()
                    .getUnformattedText());
    }

    @SubscribeEvent
    public void clientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            if (finished == null && automationOwnsInput()) LwjglInput.isolateInput();
            if (LiveGate.isPaused()) {
                if (automationOwnsInput()) KeyBinding.unPressAllKeys();
            } else ClientSession.tick(ClientTaskQueue.Phase.START);
            return;
        }
        if (started == 0) started = System.nanoTime();
        Minecraft mc = Minecraft.getMinecraft();
        if (HorizonQAProperties.clientAutomationEnabled() && finished == null && stopRequest.isFile()) {
            failClient("CLIENT_DEADLINE", "External wall-clock deadline exceeded");
        }
        if (lanHost != null && finished == null
            && MultiplayerFiles.directory()
                .resolve("stop")
                .toFile()
                .isFile()) {
            failClient("LAN_STOPPED", "Launcher stopped the multiplayer session");
        }
        if (finished == null && ready && mc.theWorld == null) {
            if (!HorizonQAProperties.manualSessionId()
                .isEmpty()) {
                running = false;
                startupConnection = null;
                mc.getSoundHandler()
                    .setSoundLevel(SoundCategory.MASTER, mc.gameSettings.getSoundLevel(SoundCategory.MASTER));
                FMLCommonHandler.instance()
                    .bus()
                    .unregister(this);
                ScratchWorldMobs.INSTANCE.unregister();
                return;
            }
            failClient("CLIENT_WORLD_LOST", "Client world was unloaded before the test run completed");
        }
        if (finished != null) {
            shutdownClient(mc);
            return;
        }
        updateProgressTitle();
        if (!launched && mc.theWorld == null
            && mc.getIntegratedServer() == null
            && Loader.instance()
                .hasReachedState(LoaderState.AVAILABLE)) {
            launched = true;
            try {
                launchScratchWorld(mc);
            } catch (RuntimeException | LinkageError failure) {
                if (live == null) throw failure;
                failStartup(ExceptionUtils.getStackTrace(failure));
            }
            if (finished != null) return;
        }
        if (!ready && mc.thePlayer != null && mc.theWorld != null && mc.getIntegratedServer() != null) {
            mc.displayGuiScreen(null);
        }
        if (!ready && System.nanoTime() - started > TimeUnit.SECONDS.toNanos(120)) {
            failStartup("Integrated client/player did not become ready within 120 seconds");
        }
        if (lanHost != null && ready) lanHost.dispatch();
        if (!LiveGate.isPaused()) ClientSession.tick(ClientTaskQueue.Phase.END);
        if (live != null && finished == null) {
            try {
                live.tick(System.nanoTime());
            } catch (RuntimeException | Error failure) {
                FatalErrors.rethrow(failure);
                failClient("CLIENT_CLEANUP", ExceptionUtils.getStackTrace(failure));
            }
        }
    }

    /** Publish readiness only after the first world frame, so bootstrap does not consume test or cleanup budgets */
    @SubscribeEvent
    public void renderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            if (automationOwnsInput()) LwjglInput.applyPointer();
            return;
        }
        if (ready || !launched) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer != null && mc.theWorld != null && mc.getIntegratedServer() != null) ready = true;
    }

    private void launchScratchWorld(Minecraft mc) {
        boolean manual = !HorizonQAProperties.manualSessionId()
            .isEmpty();
        if (live != null && manual) {
            failStartup("Live client tests cannot use manual sessions");
            return;
        }
        boolean automatic = live == null;
        if (!manual && (!HorizonQAProperties.isCi() || HorizonQAProperties.autoRunTests() != automatic
            || HorizonQAProperties.stopServerAfterRun() != automatic
            || HorizonQAProperties.usesVoidWorld()
            || HorizonQAProperties.turboMultiplier() != 1)) {
            failStartup(
                "Client tests require CI mode, world=normal, autoRun=" + automatic
                    + ", stopServer="
                    + automatic
                    + " and turbo=1");
            return;
        }
        String save = "horizonqa-" + UUID.randomUUID();
        File directory = new File(mc.mcDataDir, "saves/" + save);
        boolean imported = !manual && Boolean.getBoolean("horizonqa.client.worldCopy");
        if (imported) {
            if (HorizonQAProperties.hasExplicitClientWorldSettings()) {
                failStartup("Fresh world settings cannot be combined with --world-save");
                return;
            }
            try {
                installWorldCopy(mc, directory.toPath());
                if (mc.getSaveLoader()
                    .getWorldInfo(save) == null) {
                    failStartup("Cannot read the copied world: " + directory);
                    return;
                }
            } catch (IOException | RuntimeException failure) {
                failStartup("Cannot open the copied world: " + failure);
                return;
            }
        } else if (directory.exists()) {
            failStartup("Scratch save unexpectedly exists: " + directory);
            return;
        }
        WorldSettings settings = null;
        if (!imported) {
            for (HorizonQAProperties.PropertyIssue issue : HorizonQAProperties.propertyIssues()) {
                if (isClientWorldProperty(issue.property())) {
                    failStartup(issue.message());
                    return;
                }
            }
            try {
                settings = resolveWorldSettings(
                    HorizonQAProperties.clientWorldSeed(),
                    HorizonQAProperties.clientWorldType(),
                    HorizonQAProperties.clientGameMode(),
                    HorizonQAProperties.clientStructuresEnabled());
            } catch (IllegalArgumentException invalid) {
                failStartup(invalid.getMessage());
                return;
            }
        }
        if (!manual) {
            originalGuiScale = mc.gameSettings.guiScale;
            enableTestGuiScale(mc.gameSettings);
        }
        ScratchWorldMobs.INSTANCE.register(directory);
        if (imported) {
            HorizonQAMod.LOG.info("CLIENT_TEST scratchWorld={}", directory.getAbsolutePath());
            mc.launchIntegratedServer(save, save, null);
            return;
        }
        HorizonQAMod.LOG.info(
            "CLIENT_TEST scratchWorld={} seed={} type={} gameMode={} structures={}",
            directory.getAbsolutePath(),
            HorizonQAProperties.clientWorldSeed(),
            settings.getTerrainType()
                .getWorldTypeName(),
            HorizonQAProperties.clientGameMode(),
            HorizonQAProperties.clientStructuresEnabled());
        mc.launchIntegratedServer(save, save, settings);
    }

    private static boolean isClientWorldProperty(String property) {
        return HorizonQAProperties.CLIENT_WORLD_SEED_PROPERTY.equals(property)
            || HorizonQAProperties.CLIENT_WORLD_TYPE_PROPERTY.equals(property)
            || HorizonQAProperties.CLIENT_GAME_MODE_PROPERTY.equals(property)
            || HorizonQAProperties.CLIENT_STRUCTURES_PROPERTY.equals(property);
    }

    static WorldSettings resolveWorldSettings(long seed, String worldTypeName, String gameModeName,
        boolean structures) {
        WorldType worldType = WorldType.parseWorldType(worldTypeName);
        if (worldType == null) {
            List<String> available = new ArrayList<>();
            for (WorldType registered : WorldType.worldTypes) {
                if (registered != null) available.add(registered.getWorldTypeName());
            }
            throw new IllegalArgumentException(
                "Unknown client world type '" + worldTypeName + "' (available: " + String.join(", ", available) + ")");
        }
        WorldSettings.GameType gameType = switch (gameModeName) {
            case "creative" -> WorldSettings.GameType.CREATIVE;
            case "survival" -> WorldSettings.GameType.SURVIVAL;
            case "adventure" -> WorldSettings.GameType.ADVENTURE;
            default -> throw new IllegalArgumentException(
                "Invalid client game mode '" + gameModeName + "' (expected creative, survival or adventure)");
        };
        WorldSettings settings = new WorldSettings(seed, gameType, structures, false, worldType);
        settings.enableCommands();
        return settings;
    }

    private static void installWorldCopy(Minecraft mc, Path destination) throws IOException {
        UUID launch = UUID.fromString(HorizonQAProperties.LAUNCH_ID);
        Path game = mc.mcDataDir.toPath()
            .toRealPath();
        Path snapshot = game.resolveSibling("scratch/world-" + launch);
        if (!Files.isDirectory(snapshot, LinkOption.NOFOLLOW_LINKS)
            || !Files.isRegularFile(snapshot.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing world copy for launch " + launch);
        }
        Files.createDirectories(destination.getParent());
        if (!destination.getParent()
            .toRealPath()
            .equals(game.resolve("saves"))) {
            throw new IOException("Expected an isolated saves directory under " + game);
        }
        Files.move(snapshot, destination);
    }

    private void updateProgressTitle() {
        String progress = ReportedRun.progressText();
        if (progress != null) {
            if (originalTitle == null) originalTitle = Display.getTitle();
            if (!progress.equals(displayedProgress)) {
                Display.setTitle(progress);
                displayedProgress = progress;
            }
        } else if (originalTitle != null) {
            restoreProgressTitle();
        }
    }

    private void restoreProgressTitle() {
        if (originalTitle == null) return;
        Display.setTitle(originalTitle);
        originalTitle = null;
        displayedProgress = null;
    }

    private void shutdownClient(Minecraft mc) {
        if (shutdown == null) {
            shutdown = ClientSession.closeActive();
            shutdownStarted = System.nanoTime();
        }
        if (!shutdown.isDone() && System.nanoTime() - shutdownStarted < TimeUnit.SECONDS.toNanos(5)) return;
        RunResult restored = restoreClient(
            finished,
            () -> finishSession(shutdown),
            this::restoreProgressTitle,
            () -> { if (HorizonQAProperties.clientAutomationEnabled()) LwjglInput.restoreInput(); },
            () -> mc.loadWorld(null),
            ScratchWorldMobs.INSTANCE::unregister,
            () -> {
                if (testGuiScaleEnabled) {
                    testGuiScaleEnabled = false;
                    mc.gameSettings.guiScale = originalGuiScale;
                    mc.gameSettings.saveOptions();
                }
            });
        startupConnection = null;
        if (live != null) {
            if (restored != finished) {
                HorizonQAMod.LOG.error("Live client shutdown failed: {}", restored.issues());
                liveExitCode = 2;
            }
            FMLCommonHandler.instance()
                .exitJava(liveExitCode, false);
            return;
        }
        if (restored != finished) {
            finished = restored;
            try {
                finished = publishFailure(preview, restored);
            } catch (RuntimeException | Error error) {
                FatalErrors.rethrow(error);
                HorizonQAMod.LOG.error("Could not publish client shutdown failure", error);
            }
        }
        FMLCommonHandler.instance()
            .exitJava(finished.exitCode(), false);
    }

    static void finishSession(CompletableFuture<Void> shutdown) {
        if (!shutdown.isDone()) {
            String message = "Client teardown did not finish within the five-second shutdown budget";
            try {
                HorizonQAMod.LOG.warn(clientDetails(message));
            } finally {
                ClientSession.interruptCleanup();
            }
            if (!shutdown.isDone()) throw new IllegalStateException(message);
        }
        shutdown.join();
    }

    /** Attempts every shutdown action and carries restoration failures into the final process result. */
    static RunResult restoreClient(RunResult result, Runnable... actions) {
        Throwable failure = shutdownFailures(actions);
        return failure == null ? result
            : result.withAdditionalIssue(
                new IssueResult(
                    "client:shutdown",
                    "CLIENT_SHUTDOWN",
                    "horizonqa.client",
                    "shutdown",
                    "Client shutdown failed: " + failure,
                    "",
                    true,
                    ExceptionUtils.getStackTrace(failure)));
    }

    static Throwable shutdownFailures(Runnable... actions) {
        Throwable failure = null;
        for (Runnable action : actions) {
            try {
                action.run();
            } catch (RuntimeException | Error error) {
                Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause()
                    : error;
                if (failure == null) failure = cause;
                else if (FatalErrors.isFatal(cause) && !FatalErrors.isFatal(failure)) {
                    cause.addSuppressed(failure);
                    failure = cause;
                } else if (failure != cause) failure.addSuppressed(cause);
            }
        }
        FatalErrors.rethrow(failure);
        return failure;
    }

    @SubscribeEvent
    public synchronized void serverTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END && ready && !startedTests && finished == null) {
            startedTests = true;
            try {
                if (lanHost != null) shareWorld();
                else startTests.run();
            } catch (RuntimeException | Error failure) {
                if (lanHost != null) {
                    FatalErrors.rethrow(failure);
                    failClient("LAN_STARTUP", ExceptionUtils.getStackTrace(failure));
                    return;
                }
                if (live != null) {
                    FatalErrors.rethrow(failure);
                    failStartup(ExceptionUtils.getStackTrace(failure));
                    return;
                }
                if (HorizonQAProperties.manualSessionId()
                    .isEmpty()) throw failure;
                failClient("MANUAL_SETUP", ExceptionUtils.getStackTrace(failure));
            }
        }
    }

    private static void shareWorld() {
        IntegratedServer server = Minecraft.getMinecraft()
            .getIntegratedServer();
        if (!MultiplayerFiles.players()
            .get(0)
            .equals(server.getServerOwner()))
            throw new IllegalStateException("Unexpected LAN owner: " + server.getServerOwner());
        server.setOnlineMode(false);
        String port = server.shareToLAN(WorldSettings.GameType.CREATIVE, false);
        if (!Integer.toString(MultiplayerFiles.port())
            .equals(port) || !server.getPublic())
            throw new IllegalStateException("Could not share the test world on port " + MultiplayerFiles.port());
        HorizonQAMod.LOG.info("LAN host {} listening on 127.0.0.1:{}", server.getServerOwner(), port);
        MultiplayerFiles.publish(
            MultiplayerFiles.participant()
                .resolve("ready"),
            true);
    }

    public LiveClientLifecycle liveLifecycle() {
        return live;
    }

    /** Enqueues a per-run reset while keeping the world and automated input isolation active. */
    public void completeLiveRun(Runnable onIdle) {
        live.completeLiveRun(onIdle);
    }

    /** Requests the usual client shutdown without publishing a synthetic run report. */
    public synchronized void stopLiveSession(int exitCode) {
        if (finished != null) return;
        liveExitCode = exitCode;
        finish(RunResult.preRun(HorizonQAProperties.modeName(), Collections.emptyList(), ""));
    }

    public synchronized void finish(RunResult result) {
        if (lanHost != null) MultiplayerFiles.requestStop();
        if (finished == null) finished = result;
        running = false;
    }

    private void failStartup(String message) {
        failClient("CLIENT_STARTUP", message);
    }

    private static String clientDetails(String message) {
        Minecraft mc = Minecraft.getMinecraft();
        StringBuilder details = new StringBuilder(message).append("\nscreen=")
            .append(
                mc.currentScreen == null ? "<none>"
                    : mc.currentScreen.getClass()
                        .getName())
            .append("\nworldPresent=")
            .append(mc.theWorld != null)
            .append("\nplayerPresent=")
            .append(mc.thePlayer != null)
            .append("\nserverPresent=")
            .append(mc.getIntegratedServer() != null)
            .append('\n')
            .append(connectionDetails(startupConnection));
        Thread.getAllStackTraces()
            .forEach((thread, stack) -> {
                Throwable trace = new Throwable("Thread " + thread.getName() + " state=" + thread.getState());
                trace.setStackTrace(stack);
                details.append('\n')
                    .append(ExceptionUtils.getStackTrace(trace));
            });
        return details.toString();
    }

    private synchronized void failClient(String kind, String message) {
        if (finished != null) return;
        if (live != null) {
            HorizonQAMod.LOG.error("{}: {}", kind, message);
            LiveGate.shutdown(startedTests && !"CLIENT_STARTUP".equals(kind) ? "crash" : "startup-failed", message);
            stopLiveSession(2);
            return;
        }
        if (startedTests) {
            if (ReportedRun.requestAbort(message)) return;
            RunResult result = ReportedRun.lastResult();
            if (result != null) {
                finish(result);
                return;
            }
        }
        IssueResult issue = new IssueResult(
            "client:" + (ready ? "runtime" : "startup"),
            kind,
            "horizonqa.client",
            ready ? "runtime" : "startup",
            message,
            ready ? message : clientDetails(message),
            true);
        RunResult failure = RunResult.preRun(
            HorizonQAProperties.modeName(),
            Collections.singletonList(issue),
            HorizonQAProperties.junitReportFile()
                .getPath());
        finish(publishFailure(preview, failure));
    }

    static RunResult publishFailure(SelectionPreviewReporter preview, RunResult result) {
        if (preview != null) return preview.write(result);
        return RunReportWriter.write(
            result,
            HorizonQAProperties.junitReportFile(),
            HorizonQAProperties.statusReportFile(),
            HorizonQAMod.LOG);
    }
}
