package com.gtnewhorizons.horizonqa.internal;

import java.io.File;
import java.util.function.BiConsumer;

import net.minecraft.server.MinecraftServer;

import com.github.bsideup.jabel.Desugar;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.report.ReportConfig;
import com.gtnewhorizons.horizonqa.structure.OverlayResourceLoader;

/** Binds a run's report destinations, cleanup and completion policy to its fixture resources. */
@Desugar
public record RunOptions(ReportConfig reportConfig, File junitFile, File statusFile, File artifactsRoot,
    boolean exitWhenComplete, boolean sweepAfterRun, boolean publishLastResult, OverlayResourceLoader resourceLoader,
    BiConsumer<GameTestInstance, TestCell> beforeCleanupObserver, boolean interactive) {

    public boolean keepOnFailure() {
        return beforeCleanupObserver != null;
    }

    public static RunOptions fromProperties() {
        MinecraftServer server = HorizonQAProperties.clientTestsEnabled() ? MinecraftServer.getServer() : null;
        return fromProperties(server != null && server.isDedicatedServer());
    }

    public static RunOptions fromProperties(boolean dedicatedServer) {
        ReportConfig config = ReportConfig.fromProperties();
        boolean exit = config.stopServer() || HorizonQAProperties.hasModeError()
            || (HorizonQAProperties.clientTestsEnabled() && dedicatedServer);
        return new RunOptions(
            config,
            HorizonQAProperties.junitReportFile(),
            HorizonQAProperties.statusReportFile(),
            null,
            exit,
            false,
            true,
            null,
            null,
            false);
    }

    public static RunOptions live(String tests, boolean selectsAllTests, File runDir, String launchId,
        OverlayResourceLoader resourceLoader) {
        return live(tests, selectsAllTests, runDir, launchId, resourceLoader, null, false);
    }

    public static RunOptions live(String tests, boolean selectsAllTests, File runDir, String launchId,
        OverlayResourceLoader resourceLoader, BiConsumer<GameTestInstance, TestCell> beforeCleanupObserver) {
        return live(tests, selectsAllTests, runDir, launchId, resourceLoader, beforeCleanupObserver, false);
    }

    public static RunOptions live(String tests, boolean selectsAllTests, File runDir, String launchId,
        OverlayResourceLoader resourceLoader, BiConsumer<GameTestInstance, TestCell> beforeCleanupObserver,
        boolean interactive) {
        File junitFile = new File(runDir, "TEST-horizonqa.xml");
        File statusFile = new File(runDir, "horizonqa-result.json");
        return new RunOptions(
            ReportConfig.forLiveRun(tests, selectsAllTests, runDir, junitFile, statusFile, launchId),
            junitFile,
            statusFile,
            new File(runDir, "artifacts"),
            false,
            true,
            false,
            resourceLoader,
            beforeCleanupObserver,
            interactive);
    }
}
