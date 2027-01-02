package com.gtnewhorizons.horizonqa.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.stream.Stream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.gtnewhorizons.horizonqa.CommonProxy;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanWarning;

public class LiveProtocolTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    static String request(long seq, String command, String args) {
        return "{\"protocol\":1,\"sessionId\":\"session\",\"seq\":" + seq
            + ",\"command\":\""
            + command
            + "\",\"args\":"
            + args
            + "}";
    }

    static JsonObject read(Path path) throws IOException {
        return new JsonParser().parse(new String(Files.readAllBytes(path), StandardCharsets.UTF_8))
            .getAsJsonObject();
    }

    @Test
    public void validatesTypesIdentityAndSequenceBeforeDispatch() throws Exception {
        LiveProtocol protocol = new LiveProtocol(
            folder.getRoot()
                .toPath(),
            "session");
        String input = request(42, "run", "{}");
        assertEquals(
            "run",
            protocol.parse(42, input)
                .command());
        for (String invalid : new String[] { input.replace("42", "41"), input.replace("42", "\"42\""),
            input.replace("42", "42.5"), input.replace(":1,", ":2,"), input.replace("\"session\"", "\"other\""),
            request(42, " ", "{}"), request(42, "run", "[]"), input + "{}" }) {
            assertThrows(Exception.class, () -> protocol.parse(42, invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> protocol.parse(0, request(0, "stop", "{}")));
    }

    @Test
    public void publishesExactlyOnceAndCleansTemporaryFiles() throws Exception {
        Path root = folder.getRoot()
            .toPath();
        LiveProtocol protocol = new LiveProtocol(root, "session");
        assertEquals(root.resolve("stage/000042"), protocol.stage(42));
        assertEquals(root.resolve("runs/000042"), protocol.run(42));
        Files.createDirectory(root.resolve("replies"));
        Path file = root.resolve("replies/000042.reply.json");
        LiveRequest request = protocol.parse(42, request(42, "run", "{}"));
        String json = protocol.reply(
            request,
            LiveCode.REDEFINE_FAILED,
            "rejected",
            Collections.singletonList(new PlanWarning("STALE_INSTANCE_STATE", "JVM", "warning")),
            new JsonObject());
        LiveProtocol.write(protocol.replyFile(42), json);
        assertThrows(FileAlreadyExistsException.class, () -> LiveProtocol.write(file, "{}"));
        JsonObject saved = read(file);
        assertEquals(
            "REDEFINE_FAILED",
            saved.get("code")
                .getAsString());
        assertTrue(
            saved.get("restartRequired")
                .getAsBoolean());
        assertEquals(
            "JVM",
            saved.getAsJsonArray("warnings")
                .get(0)
                .getAsJsonObject()
                .get("subject")
                .getAsString());
        try (Stream<Path> files = Files.list(file.getParent())) {
            assertEquals(1, files.count());
        }
        assertFalse(LiveCode.DISCOVERY_FAILED.restartRequired());
    }

    @Test
    public void serverCapabilitiesAndCloseReasonUseProtocolOne() throws Exception {
        Path root = folder.getRoot()
            .toPath();
        LiveProtocol protocol = new LiveProtocol(root, "session");
        CommonProxy previous = HorizonQAMod.proxy;
        try {
            HorizonQAMod.proxy = new CommonProxy();
            protocol.ready(7);
            HorizonQAMod.proxy = new CommonProxy() {

                @Override
                public boolean isClientLiveMode() {
                    return true;
                }
            };
            Path client = folder.newFolder("client")
                .toPath();
            new LiveProtocol(client, "integrated").ready(7);
            assertEquals(
                "CLIENT",
                read(client.resolve("ready.json")).get("side")
                    .getAsString());
        } finally {
            HorizonQAMod.proxy = previous;
        }
        JsonObject ready = read(root.resolve("ready.json"));
        assertEquals(
            1,
            ready.get("protocol")
                .getAsInt());
        assertEquals(
            "SERVER",
            ready.get("side")
                .getAsString());
        assertTrue(
            ready.get("pid")
                .getAsLong() > 0);
        assertEquals(
            7,
            ready.get("startupTests")
                .getAsInt());
        assertEquals(
            "[\"run\",\"act\",\"finish\",\"prepare\",\"apply\",\"abortPrepare\",\"status\",\"stop\",\"pause\",\"resume\",\"step\",\"inspect\",\"release\",\"command\",\"handoff\",\"reclaim\"]",
            ready.getAsJsonObject("capabilities")
                .get("commands")
                .toString());
        protocol.closed("stop", null);
        JsonObject closed = read(root.resolve("closed.json"));
        assertEquals(
            "session",
            closed.get("sessionId")
                .getAsString());
        assertTrue(
            closed.get("message")
                .isJsonNull());
    }
}
