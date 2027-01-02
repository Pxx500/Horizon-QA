package com.gtnewhorizons.horizonqa.live;

import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.read;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.request;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.live.LiveMailbox.StatusSnapshot;

public class LiveMailboxTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private LiveProtocol protocol;
    private Path requests;

    @Before
    public void prepare() throws Exception {
        protocol = new LiveProtocol(
            folder.getRoot()
                .toPath(),
            "session");
        requests = folder.newFolder("requests")
            .toPath();
        folder.newFolder("replies");
    }

    static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean()) {
            assertTrue("Timed out waiting for mailbox", System.nanoTime() < deadline);
            Thread.sleep(5);
        }
    }

    @Test
    public void claimsInOrderAndAnswersStatusWithoutServerTicks() throws Exception {
        LiveProtocol.write(requests.resolve("000004.request.json"), request(4, "status", "{}"));
        LiveProtocol.write(requests.resolve("000003.request.json"), request(3, "pause", "{}"));
        LiveProtocol.write(requests.resolve("000002.request.json"), "{bad");
        LiveProtocol.write(requests.resolve("000001.request.json"), request(1, "run", "{}"));
        try (LiveMailbox mailbox = new LiveMailbox(protocol)) {
            mailbox.update(
                new StatusSnapshot(
                    "RUNNING",
                    1L,
                    123,
                    System.nanoTime() - TimeUnit.SECONDS.toNanos(11),
                    Thread.currentThread(),
                    7,
                    3,
                    2,
                    0,
                    null,
                    null));
            mailbox.start();
            await(() -> Files.exists(protocol.replyFile(4)));
            assertEquals(
                "INVALID_REQUEST",
                read(protocol.replyFile(2)).get("code")
                    .getAsString());
            assertEquals(
                1L,
                mailbox.poll()
                    .seq());
            assertEquals(
                "pause",
                mailbox.poll()
                    .command());
            assertNull(mailbox.poll());
            JsonObject data = read(protocol.replyFile(4)).getAsJsonObject("data");
            assertEquals(
                7,
                data.get("completedRuns")
                    .getAsInt());
            assertEquals(
                3,
                data.get("redefinedClassCount")
                    .getAsInt());
            assertEquals(
                2,
                data.get("dynamicClassCount")
                    .getAsInt());
            assertFalse(data.has("liveOverlays"));
            assertTrue(
                data.get("heapUsedBytes")
                    .getAsLong() > 0);
            long metaspace = data.get("metaspaceUsedBytes")
                .getAsLong();
            assertTrue(metaspace == -1 || metaspace > 0);
            assertEquals(
                "RUNNING",
                data.get("state")
                    .getAsString());
            assertEquals(
                123,
                data.get("tick")
                    .getAsInt());
            assertEquals(
                1,
                data.get("activeSeq")
                    .getAsInt());
            assertTrue(
                data.get("lastTickAgeMs")
                    .getAsLong() > 10000);
            assertTrue(
                data.get("deadlockedThreads")
                    .isJsonArray());
            assertFalse(data.has("threads"));
            assertTrue(
                data.get("serverStack")
                    .getAsString()
                    .contains("LiveMailboxTest"));
            assertTrue(Files.exists(requests.resolve("000001.claimed.json")));
            assertFalse(Files.exists(requests.resolve("000001.request.json")));
        }
    }

    @Test
    public void threadDiagnosticsAreBoundedAndDoNotNeedServerTicks() throws Exception {
        LiveProtocol.write(requests.resolve("000001.request.json"), request(1, "status", "{\"threads\":\"true\"}"));
        LiveProtocol.write(requests.resolve("000002.request.json"), request(2, "status", "{\"threads\":true}"));
        try (LiveMailbox mailbox = new LiveMailbox(protocol)) {
            mailbox.start();
            await(() -> Files.exists(protocol.replyFile(2)));
            assertEquals(
                "INVALID_REQUEST",
                read(protocol.replyFile(1)).get("code")
                    .getAsString());
            JsonObject data = read(protocol.replyFile(2)).getAsJsonObject("data");
            assertTrue(
                data.get("deadlockedThreads")
                    .isJsonArray());
            boolean foundWorker = false;
            for (JsonElement element : data.getAsJsonArray("threads")) {
                JsonObject thread = element.getAsJsonObject();
                assertTrue(
                    thread.get("id")
                        .getAsLong() > 0);
                assertFalse(
                    thread.get("state")
                        .getAsString()
                        .isEmpty());
                assertTrue(
                    thread.getAsJsonArray("stack")
                        .size() <= 32);
                if ("hqa-live-ipc".equals(
                    thread.get("name")
                        .getAsString())) {
                    foundWorker = true;
                    assertTrue(
                        thread.getAsJsonArray("stack")
                            .size() > 0);
                }
            }
            assertTrue(foundWorker);
        }
    }

    @Test
    public void closingAnswersRequestsThatNeverReachedTheServerThread() throws Exception {
        LiveProtocol.write(requests.resolve("000001.request.json"), request(1, "run", "{}"));
        LiveProtocol.write(requests.resolve("000002.request.json"), request(2, "stop", "{}"));
        LiveProtocol.write(requests.resolve("000003.request.json"), request(3, "status", "{}"));
        LiveMailbox mailbox = new LiveMailbox(protocol);
        mailbox.start();
        await(() -> Files.exists(protocol.replyFile(3)));
        mailbox.close();
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(1)).get("code")
                .getAsString());
        assertEquals(
            "OK",
            read(protocol.replyFile(2)).get("code")
                .getAsString());
    }

    @Test
    public void markerQueuesOneStopAndHealthyStatusOmitsStack() throws Exception {
        Files.createFile(protocol.root.resolve("stop"));
        LiveProtocol.write(requests.resolve("000001.request.json"), request(1, "status", "{}"));
        LiveMailbox mailbox = new LiveMailbox(protocol);
        try {
            mailbox.start();
            await(() -> Files.exists(protocol.replyFile(1)));
            assertEquals(
                "stop",
                mailbox.poll()
                    .command());
            JsonObject data = read(protocol.replyFile(1)).getAsJsonObject("data");
            assertFalse(data.has("serverStack"));
            assertFalse(data.has("threads"));
            assertFalse(data.has("deadlockedThreads"));
            assertTrue(
                data.get("activeSeq")
                    .isJsonNull());
        } finally {
            mailbox.close();
        }
        mailbox.close();
        assertNull(mailbox.poll());
    }
}
