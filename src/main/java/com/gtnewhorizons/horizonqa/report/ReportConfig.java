package com.gtnewhorizons.horizonqa.report;

import java.io.File;

import com.github.bsideup.jabel.Desugar;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;

/** Per-run configuration that can differ from process-wide startup properties. */
@Desugar
public record ReportConfig(String mode, String rawMode, boolean autoRun, boolean stopServer, String tests,
    boolean selectsAllTests, boolean allowNoTests, String reportFile, String reportDir, String statusFile,
    String launchId) {

    public static ReportConfig fromProperties() {
        return new ReportConfig(
            HorizonQAProperties.modeName(),
            HorizonQAProperties.rawMode(),
            HorizonQAProperties.autoRunTests(),
            HorizonQAProperties.stopServerAfterRun(),
            HorizonQAProperties.rawTests(),
            HorizonQAProperties.selectsAllTests(),
            HorizonQAProperties.allowNoTests(),
            HorizonQAProperties.reportFile(),
            HorizonQAProperties.reportDir(),
            HorizonQAProperties.statusFile(),
            HorizonQAProperties.LAUNCH_ID);
    }

    public static ReportConfig forLiveRun(String tests, boolean selectsAllTests, File reportDir, File junitFile,
        File statusFile, String launchId) {
        return new ReportConfig(
            "ci",
            "ci",
            false,
            false,
            tests,
            selectsAllTests,
            false,
            junitFile.getPath(),
            reportDir.getPath(),
            statusFile.getPath(),
            launchId);
    }
}
