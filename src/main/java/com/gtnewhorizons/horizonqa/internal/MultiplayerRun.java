package com.gtnewhorizons.horizonqa.internal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.world.WorldServer;

import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.MultiplayerScenario.Action;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles.Reply;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles.Request;
import com.gtnewhorizons.horizonqa.structure.TemplateException;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.LoaderState;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent.PlayerLoggedInEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

/** Coordinates participating clients on the server thread and keeps the server authoritative for the scenario. */
public final class MultiplayerRun {

    private static MultiplayerRun active;

    private final Runnable start;
    private final List<String> players = Collections.unmodifiableList(new ArrayList<>(MultiplayerFiles.players()));
    private final Map<String, Participant> participants = new LinkedHashMap<>();
    private ChunkCoordinates waitingPosition;
    private boolean listening;
    private boolean started;
    private long nextBarrier;
    private MultiplayerBarrier barrier;

    public MultiplayerRun(Runnable start) {
        if (active != null) throw new IllegalStateException("Multiplayer run already active");
        if (players.isEmpty() || new LinkedHashSet<>(players).size() != players.size()) {
            throw new IllegalArgumentException("Multiplayer player names must be unique");
        }
        for (String name : players) participants.put(name, new Participant(name, MultiplayerFiles.participant(name)));
        this.start = start;
        active = this;
    }

    public static void shutdown() {
        if (active == null) return;
        if (active.barrier != null) active.barrier.result.cancel(false);
        FMLCommonHandler.instance()
            .bus()
            .unregister(active);
        active = null;
    }

    public static MultiplayerRun current() {
        if (active == null) throw new IllegalStateException("This scenario requires runMultiplayerTests");
        return active;
    }

    public List<String> players() {
        return players;
    }

    public EntityPlayerMP player(String name) {
        if (!players.contains(name))
            throw new IllegalArgumentException("Unknown multiplayer client " + name + " in " + players);
        EntityPlayerMP player = connected(name);
        if (player == null) throw new IllegalStateException("Multiplayer client disconnected: " + name);
        return player;
    }

    private static EntityPlayerMP connected(String name) {
        return MinecraftServer.getServer()
            .getConfigurationManager()
            .func_152612_a(name);
    }

    public CompletableFuture<Void> action(SequenceRunner sequence, String player, String action, String argument) {
        MultiplayerFiles.validateActionId(action);
        Objects.requireNonNull(argument, "argument");
        return action(sequence, player, action, argument, 0);
    }

    private CompletableFuture<Void> action(SequenceRunner sequence, String player, String action, String argument,
        long barrierId) {
        player(player);
        return participants.get(player)
            .action(sequence, action, argument, barrierId);
    }

    public CompletableFuture<Void> disconnect(SequenceRunner sequence, String player) {
        if (MultiplayerFiles.lanHost() && players.get(0)
            .equals(player)) throw new IllegalArgumentException("The LAN host cannot leave its own server");
        player(player);
        return participants.get(player)
            .action(sequence, Request.DISCONNECT, "", 0);
    }

    public CompletableFuture<Void> reconnect(SequenceRunner sequence, String player) {
        Participant participant = participants.get(player);
        if (participant == null || !participant.offline)
            throw new IllegalStateException("Client is not offline: " + player);
        return participant.action(sequence, Request.RECONNECT, "", 0);
    }

    public CompletableFuture<Void> sameTick(SequenceRunner sequence, Map<String, Action> actions) {
        if (barrier != null) throw new IllegalStateException("A multiplayer barrier is already active");
        MultiplayerBarrier step = new MultiplayerBarrier(++nextBarrier);
        for (String name : actions.keySet()) step.arm(
            player(name).playerNetServerHandler.netManager,
            name,
            actions.get(name)
                .expectedPacket());
        barrier = step;
        step.result.whenComplete((unused, failure) -> barrier = null);
        try {
            actions.forEach(
                (name, action) -> action(sequence, name, action.id(), action.argument(), step.id)
                    .whenComplete(step::reply));
        } catch (RuntimeException | Error failure) {
            step.result.completeExceptionally(failure);
            throw failure;
        }
        return step.result;
    }

    public static boolean pauseAtBarrier(NetworkManager manager, Queue<Packet> packets) {
        return active != null && active.barrier != null && active.barrier.queueEmpty(manager, packets);
    }

    public CompletableFuture<Void> finishCase(GameTestHelper helper) {
        if (barrier != null) barrier.result.cancel(false);
        List<CompletableFuture<Void>> cleanup = new ArrayList<>();
        for (Participant participant : participants.values()) {
            if (!participant.used) continue;
            try {
                CompletableFuture<Void> connectionChange = participant.finishCase(helper);
                cleanup.add(
                    connectionChange == null ? restoreConnection(participant, helper)
                        : connectionChange.thenCompose(ignored -> restoreConnection(participant, helper)));
            } catch (RuntimeException failure) {
                // One missing participant must not short-circuit cleanup of the other windows
                CompletableFuture<Void> failed = new CompletableFuture<>();
                failed.completeExceptionally(failure);
                cleanup.add(failed);
            }
        }
        return CompletableFuture.allOf(cleanup.toArray(new CompletableFuture<?>[0]));
    }

    private CompletableFuture<Void> restoreConnection(Participant participant, GameTestHelper helper) {
        if (participant.offline) return participant.send(Request.RECONNECT, "", false, ignored -> {}, 0);
        String player = participant.name;
        player(player);
        return participant.send("", "", helper.hasFailed(), line -> helper.recordDiagnostic(player + " " + line), 0);
    }

    @SubscribeEvent
    public void playerJoined(PlayerLoggedInEvent event) {
        if (started || waitingPosition == null
            || !(event.player instanceof EntityPlayerMP player)
            || !players.contains(player.getCommandSenderName())) return;
        player.playerNetServerHandler.setPlayerLocation(
            waitingPosition.posX + 0.5,
            waitingPosition.posY,
            waitingPosition.posZ + 0.5,
            player.rotationYaw,
            player.rotationPitch);
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            if (barrier != null) {
                try {
                    barrier.startTick();
                } catch (IllegalStateException failure) {
                    barrier.result.completeExceptionally(failure);
                }
            }
            return;
        }
        if (barrier != null) barrier.endTick(
            MinecraftServer.getServer()
                .getTickCounter());
        if (Files.isRegularFile(
            MultiplayerFiles.directory()
                .resolve("stop"))) {
            if (barrier != null) barrier.result.cancel(false);
            if (!MultiplayerFiles.lanHost()) MinecraftServer.getServer()
                .initiateShutdown();
            return;
        }
        if (!listening) {
            if (MultiplayerFiles.lanHost() && !Files.isRegularFile(
                MultiplayerFiles.participant()
                    .resolve("ready")))
                return;
            if (!Loader.instance()
                .hasReachedState(LoaderState.SERVER_STARTED)) return;
            if (HorizonQAProperties.usesVoidWorld()) waitingPosition = prepareArrivalPad(
                MinecraftServer.getServer()
                    .worldServerForDimension(0));
            MultiplayerFiles.publish(
                MultiplayerFiles.directory()
                    .resolve("server-ready"),
                true);
            listening = true;
        }
        if (!started) {
            for (String player : players) {
                if (connected(player) == null || !Files.isRegularFile(
                    MultiplayerFiles.participant(player)
                        .resolve("ready")))
                    return;
            }
            started = true;
            start.run();
        }
        for (Participant participant : participants.values()) {
            participant.poll(name -> connected(name) != null);
        }
    }

    static final class Participant {

        private final String name;
        private final Path directory;
        private long sent;
        private Pending pending;
        private boolean used;
        private boolean offline;

        Participant(String name, Path directory) {
            this.name = name;
            this.directory = directory;
        }

        CompletableFuture<Void> action(SequenceRunner sequence, String action, String argument, long barrierId) {
            // Cancelling another player's action can trigger a fallback after this player's withdrawal.
            if (used) sequence.requireExecuting();
            else sequence.onExecutionEnd(this::withdraw);
            CompletableFuture<Void> result = send(action, argument, false, ignored -> {}, barrierId);
            used = true;
            return result;
        }

        private void withdraw() {
            if (pending == null || pending.changesConnection()) return;
            MultiplayerFiles.expire(directory, sent);
            pending.result.cancel(false);
        }

        private CompletableFuture<Void> send(String action, String argument, boolean captureFailure,
            Consumer<String> diagnostic, long barrierId) {
            if (pending != null) throw new IllegalStateException("Client already has an active action: " + name);
            long sequence = sent + 1;
            String id = Long.toString(sequence);
            MultiplayerFiles.publish(
                MultiplayerFiles.requestFile(directory, sequence),
                new Request(id, action, argument, captureFailure, barrierId));
            sent = sequence;
            pending = new Pending(id, action, new CompletableFuture<>(), diagnostic);
            // A timed-out step cancels its own future. Cleanup must still observe the actual login or logout
            return pending.changesConnection() ? pending.result.thenApply(ignored -> null) : pending.result;
        }

        /** Returns the login or logout that cleanup must wait for, or null when the client is idle. */
        CompletableFuture<Void> finishCase(GameTestHelper helper) {
            used = false;
            if (pending == null) return null;
            if (pending.changesConnection()) return pending.result;
            helper.recordDiagnostic(name + " pendingAction=" + pending.action);
            pending = null;
            return null;
        }

        void poll(Predicate<String> isConnected) {
            // Keep the canceled action for finishCase diagnostics even if a late reply arrives
            Pending action = pending;
            if (action == null || action.result.isCancelled()) return;
            Reply reply = MultiplayerFiles.read(directory.resolve(action.id + ".reply.json"), Reply.class);
            boolean connected = isConnected.test(name);
            if (!connected && !action.changesConnection()) {
                pending = null;
                action.result
                    .completeExceptionally(new IllegalStateException("Multiplayer client disconnected: " + name));
            } else if (reply != null && action.id.equals(reply.id)) {
                if (action.changesConnection() && reply.succeeded()) {
                    boolean leaving = Request.DISCONNECT.equals(action.action);
                    if (connected == leaving) return;
                    offline = leaving;
                }
                pending = null;
                reply.diagnostics.forEach(action.diagnostic);
                reply.complete(action.result, name, action.action);
            }
        }
    }

    private static ChunkCoordinates prepareArrivalPad(WorldServer world) {
        int x = HorizonQAProperties.gridOriginX();
        // Cells grow toward positive Z; keep the whole arrival pad outside their cleanup margin
        int z = HorizonQAProperties.gridOriginZ() - GameTestGridLayout.INTER_CELL_GAP - 2;
        int y = 64;
        try {
            HorizonQAMod.CHUNK_LOADER.forceChunksStrict(world, x - 1, y - 1, z - 1, x + 1, y, z + 1);
        } catch (TemplateException e) {
            throw new IllegalStateException("Could not load the multiplayer arrival pad", e);
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.setBlock(x + dx, y - 1, z + dz, Blocks.bedrock);
                if (world.getBlock(x + dx, y - 1, z + dz) != Blocks.bedrock)
                    throw new IllegalStateException("Missing floor at " + (x + dx) + "," + (y - 1) + "," + (z + dz));
            }
        }
        world.setSpawnLocation(x, y, z);
        return new ChunkCoordinates(x, y, z);
    }

    private static final class Pending {

        final String id;
        final String action;
        final CompletableFuture<Void> result;
        final Consumer<String> diagnostic;

        Pending(String id, String action, CompletableFuture<Void> result, Consumer<String> diagnostic) {
            this.diagnostic = diagnostic;
            this.id = id;
            this.action = action;
            this.result = result;
        }

        boolean changesConnection() {
            return Request.DISCONNECT.equals(action) || Request.RECONNECT.equals(action);
        }
    }
}
