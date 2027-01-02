package com.gtnewhorizons.horizonqa.live;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.live.LiveMailbox.StatusSnapshot;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;

/** A guest owns only its reload state. Its game thread polls requests between client actions. */
public final class LiveParticipant {

    private final LiveProtocol protocol;
    private final LiveMailbox mailbox;
    private final LiveReload reload;
    private long tick;

    private LiveParticipant(Path root) throws IOException {
        LiveSession.validate(root);
        protocol = new LiveProtocol(
            root,
            UUID.randomUUID()
                .toString());
        Files.createDirectories(root.resolve("requests"));
        Files.createDirectories(root.resolve("replies"));
        reload = new LiveReload(protocol);
        mailbox = new LiveMailbox(protocol);
        protocol.ready(0, true);
        mailbox.start();
    }

    public static LiveParticipant open() {
        try {
            return new LiveParticipant(Paths.get(HorizonQAProperties.liveDir()));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public boolean tick(boolean connected, boolean busy) {
        try {
            mailbox.update(
                new StatusSnapshot(
                    !connected ? "DISCONNECTED" : busy ? "RUNNING" : "IDLE",
                    null,
                    ++tick,
                    System.nanoTime(),
                    Thread.currentThread(),
                    0,
                    reload.state.redefinedClasses()
                        .size(),
                    reload.state.dynamicClassCount(),
                    0,
                    null,
                    null));
            LiveRequest request;
            while ((request = mailbox.poll()) != null) {
                if ("stop".equals(request.command())) {
                    if (request.seq() != 0) protocol.respond(request, LiveCode.OK, null, new JsonObject());
                    return false;
                }
                try {
                    if ((busy || !connected) && !"abortPrepare".equals(request.command()))
                        throw new LiveProtocol.RequestException(LiveCode.BUSY, "Participant is not idle and connected");
                    reload.dispatch(request, false);
                } catch (LiveProtocol.RequestException failure) {
                    protocol.respond(request, failure.code, failure.getMessage(), new JsonObject());
                } catch (IllegalArgumentException invalid) {
                    protocol.respond(request, LiveCode.INVALID_REQUEST, invalid.getMessage(), new JsonObject());
                } catch (RuntimeException | LinkageError | IOException failure) {
                    protocol.respond(request, LiveCode.INTERNAL_ERROR, failure.toString(), new JsonObject());
                }
            }
            return true;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public void close() {
        mailbox.close();
        try {
            protocol.closed("stop", null);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
