package com.gtnewhorizons.horizonqa.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.IChatComponent;

import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.client.ClientTest;
import com.gtnewhorizons.horizonqa.api.client.MultiplayerClient;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles.Request;
import com.gtnewhorizons.horizonqa.live.LiveParticipant;
import com.gtnewhorizons.horizonqa.mixin.GuiDisconnectedAccessor;
import com.gtnewhorizons.horizonqa.network.HorizonQANetwork;

import cpw.mods.fml.client.FMLClientHandler;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.LoaderState;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

/** Connects a test client to its owned loopback server and dispatches only registered local actions. */
public final class MultiplayerClientRuntime {

    private static final int MAX_LOGIN_ATTEMPTS = 3;

    private final Path directory = MultiplayerFiles.participant();
    private final Path previousReady = MultiplayerFiles.previousParticipantReady();
    private int loginAttempts;
    private NetworkManager playConnection;
    private boolean offline;
    private Request reconnecting;
    private Request leaving;
    private CompletableFuture<Void> closing;
    private final MultiplayerFiles.Inbox inbox = new MultiplayerFiles.Inbox(directory);
    private ClientTest session;
    private String lastAction;
    private CompletableFuture<Void> shutdown;
    private long shutdownStarted;
    private LiveParticipant live;

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            if (shutdown == null) LwjglInput.isolateInput();
            ClientSession.tick(ClientTaskQueue.Phase.START);
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        boolean connected = playConnection != null && playConnection.isChannelOpen();
        if (shutdown != null || (live != null && !live.tick(connected, session != null))
            || Files.isRegularFile(
                MultiplayerFiles.directory()
                    .resolve("stop"))) {
            if (shutdown == null) {
                if (live != null) live.close();
                shutdown = ClientSession.closeActive();
                shutdownStarted = System.nanoTime();
            }
            if (!shutdown.isDone() && System.nanoTime() - shutdownStarted < TimeUnit.SECONDS.toNanos(5)) return;
            Throwable failure = ClientTestRuntime.shutdownFailures(
                () -> ClientTestRuntime.finishSession(shutdown),
                LwjglInput::restoreInput,
                () -> mc.loadWorld(null));
            if (failure != null) HorizonQAMod.LOG.error("Multiplayer client shutdown failed", failure);
            FMLCommonHandler.instance()
                .exitJava(failure == null ? 0 : 2, false);
            return;
        }
        if (offline) {
            dispatch();
            return;
        }
        if (loginAttempts > 0 && mc.currentScreen instanceof GuiDisconnected) {
            String reason = ((GuiDisconnectedAccessor) mc.currentScreen).horizonqa$getDisconnectReason()
                .getUnformattedText();
            if (playConnection == null && loginAttempts < MAX_LOGIN_ATTEMPTS) {
                HorizonQAMod.LOG.warn("Multiplayer login attempt {} failed: {}", loginAttempts, reason);
                connect();
            } else {
                disconnected(reason);
            }
            return;
        }
        if (playConnection != null && mc.theWorld == null
            && (mc.currentScreen instanceof GuiMainMenu || !playConnection.isChannelOpen())) {
            IChatComponent reason = playConnection.getExitMessage();
            disconnected(reason == null ? "Client left the multiplayer world" : reason.getUnformattedText());
            return;
        }
        if (loginAttempts == 0 && Loader.instance()
            .hasReachedState(LoaderState.AVAILABLE)
            && (previousReady == null || Files.isRegularFile(previousReady))
            && Files.isRegularFile(
                MultiplayerFiles.directory()
                    .resolve("server-ready"))) {
            ClientTestRuntime.enableTestGuiScale(mc.gameSettings);
            FMLClientHandler.instance()
                .setupServerList();
            connect();
        }
        if (playConnection == null && mc.thePlayer != null && mc.theWorld != null) mc.displayGuiScreen(null);
        if (playConnection != null && mc.theWorld != null) {
            if (leaving == null) dispatch();
            else if (closing.isDone()) leaveWorld(mc);
        }
        ClientSession.tick(ClientTaskQueue.Phase.END);
    }

    private void leaveWorld(Minecraft mc) {
        Request request = leaving;
        leaving = null;
        try {
            closing.join();
            mc.theWorld.sendQuittingDisconnectingPacket();
            mc.loadWorld(null);
            mc.displayGuiScreen(new GuiMainMenu());
            offline = true;
            playConnection = null;
            loginAttempts = 0;
        } catch (RuntimeException | AssertionError failure) {
            inbox.reply(request, failure, java.util.Collections.emptyList());
            return;
        }
        inbox.reply(request, null, java.util.Collections.emptyList());
    }

    private void connect() {
        loginAttempts++;
        HorizonQAMod.LOG.info("Multiplayer login attempt {}/{}", loginAttempts, MAX_LOGIN_ATTEMPTS);
        FMLClientHandler.instance()
            .connectToServer(new GuiMainMenu(), new ServerData("Horizon-QA", "127.0.0.1:" + MultiplayerFiles.port()));
    }

    @SubscribeEvent
    public void frame(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            LwjglInput.applyPointer();
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (playConnection == null && loginAttempts > 0 && mc.theWorld != null && mc.thePlayer != null) {
            playConnection = mc.getNetHandler()
                .getNetworkManager();
            if (reconnecting == null) {
                if (HorizonQAProperties.isLiveMode()) live = LiveParticipant.open();
                MultiplayerFiles.publish(directory.resolve("ready"), true);
            } else {
                inbox.reply(reconnecting, null, java.util.Collections.emptyList());
                reconnecting = null;
            }
        }
    }

    private void disconnected(String reason) {
        Path marker = directory.resolve("disconnected");
        if (!Files.isRegularFile(marker)) MultiplayerFiles.publish(marker, reason);
    }

    private static CompletionStage<?> action(ClientTest participant, Request request) {
        if (request.barrier == 0) return MultiplayerClient.dispatch(participant, request.action, request.argument);
        NetworkManager connection = Minecraft.getMinecraft()
            .getNetHandler()
            .getNetworkManager();
        HorizonQANetwork.Barrier.mark(connection, request.barrier);
        return MultiplayerClient.dispatch(participant, request.action, request.argument)
            .thenCompose(
                unused -> participant.run(client -> HorizonQANetwork.Barrier.mark(connection, -request.barrier)));
    }

    void dispatch() {
        Request request = inbox.poll();
        if (request == null) return;
        List<String> diagnostics = new ArrayList<>();
        try {
            if (Request.RECONNECT.equals(request.action)) {
                if (!offline) throw new IllegalStateException("Client already connected");
                offline = false;
                reconnecting = request;
                connect();
                return;
            }
            if (offline) throw new IllegalStateException("Client is offline");
            if (Request.DISCONNECT.equals(request.action)) {
                closing = ClientSession.closeActive();
                session = null;
                leaving = request;
                return;
            }
            if (session == null && (!request.action.isEmpty() || request.captureFailure)) {
                session = MultiplayerClient.openSession(
                    directory.resolve("artifacts")
                        .resolve(request.id)
                        .toFile());
            }
            CompletionStage<?> work;
            if (request.action.isEmpty()) {
                if (lastAction != null) diagnostics.add("lastAction=" + lastAction);
                work = ClientSession.closeParticipant(request.captureFailure, diagnostics);
                session = null;
                lastAction = null;
            } else {
                lastAction = request.action;
                work = action(session, request);
            }
            inbox.respond(request, work, diagnostics);
        } catch (RuntimeException | AssertionError failure) {
            inbox.reply(request, failure, diagnostics);
        }
    }
}
