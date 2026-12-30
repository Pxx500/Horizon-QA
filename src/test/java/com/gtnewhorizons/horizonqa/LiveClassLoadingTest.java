package com.gtnewhorizons.horizonqa;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.stream.Stream;

import org.junit.Test;

import com.gtnewhorizons.horizonqa.live.reload.AgentBridge;

/** Dedicated servers must be able to load every live class without client libraries. */
public class LiveClassLoadingTest {

    private static final String LIVE = "com/gtnewhorizons/horizonqa/live";

    @Test
    public void liveConstantPoolsExcludeClientReferences() throws Exception {
        Path classes = Paths.get(
            AgentBridge.class.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        checkClasses(classes.resolve(LIVE));
        Path agent = Paths.get(System.getProperty("horizonqa.test.agentJar"));
        try (FileSystem jar = FileSystems.newFileSystem(agent, (ClassLoader) null)) {
            checkClasses(jar.getPath("/" + LIVE));
        }
    }

    private static void checkClasses(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            Iterator<Path> classes = paths.filter(
                path -> path.toString()
                    .endsWith(".class"))
                .iterator();
            assertTrue("No live classes under " + root, classes.hasNext());
            while (classes.hasNext()) {
                Path file = classes.next();
                // ASCII package names appear verbatim in the class file's modified UTF-8 constants
                String bytes = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (String prefix : new String[] { "net/minecraft/client/", "org/lwjgl/",
                    "com/gtnewhorizons/horizonqa/client/" }) {
                    assertFalse(file + " references " + prefix, bytes.contains(prefix));
                }
            }
        }
    }
}
