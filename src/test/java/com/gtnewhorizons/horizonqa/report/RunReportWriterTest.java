package com.gtnewhorizons.horizonqa.report;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import org.apache.logging.log4j.LogManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;

public class RunReportWriterTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void propertyConfigPreservesBothReportFormats() throws Exception {
        File junit = temporaryFolder.newFile("TEST.xml");
        File status = temporaryFolder.newFile("status.json");
        RunResult result = result();
        StatusJsonReporter.write(result, status);
        JUnitXmlReporter.write(result, junit);
        String expectedJson = read(status);
        String expectedXml = withoutTimestamp(junit);

        ReportConfig config = ReportConfig.fromProperties();
        assertEquals(HorizonQAProperties.LAUNCH_ID, config.launchId());
        assertEquals(HorizonQAProperties.modeName(), config.mode());
        assertEquals(HorizonQAProperties.rawTests(), config.tests());
        StatusJsonReporter.write(result, status, config);
        JUnitXmlReporter.write(result, junit, config);

        assertEquals(expectedJson, read(status));
        assertEquals(expectedXml, withoutTimestamp(junit));
    }

    @Test
    public void liveReportsShareLaunchIdAndUseRunSpecificConfiguration() throws Exception {
        File directory = temporaryFolder.newFolder("000001");
        File junit = new File(directory, "TEST-horizonqa.xml");
        File status = new File(directory, "horizonqa-result.json");
        String tests = "mod:Suite.check";
        ReportConfig config = ReportConfig.forLiveRun(tests, false, directory, junit, status, "session-1");
        CaseResult passed = new CaseResult(
            tests,
            "mod:Suite",
            "check",
            CaseResult.Status.PASSED,
            true,
            1,
            0.05,
            "",
            "",
            "",
            Collections.emptyList());
        RunResult result = RunResult
            .completedCases("ci", Collections.singletonList(passed), Collections.emptyList(), junit.getPath());

        RunResult written = RunReportWriter.write(result, junit, status, config, LogManager.getLogger());

        assertEquals(0, written.exitCode());
        JsonObject json = new Gson().fromJson(read(status), JsonObject.class);
        assertEquals(
            5,
            json.get("schemaVersion")
                .getAsInt());
        assertEquals(
            "session-1",
            json.get("launchId")
                .getAsString());
        JsonObject configuration = json.getAsJsonObject("configuration");
        assertEquals(
            "ci",
            configuration.get("mode")
                .getAsString());
        assertEquals(
            "ci",
            configuration.get("rawMode")
                .getAsString());
        assertEquals(
            tests,
            configuration.get("tests")
                .getAsString());
        assertFalse(
            configuration.get("selectsAllTests")
                .getAsBoolean());
        assertFalse(
            configuration.get("allowNoTests")
                .getAsBoolean());
        assertFalse(
            configuration.get("autoRun")
                .getAsBoolean());
        assertFalse(
            configuration.get("stopServer")
                .getAsBoolean());
        assertEquals(
            HorizonQAProperties.worldPolicyName(),
            configuration.get("world")
                .getAsString());
        assertEquals(
            directory.getPath(),
            configuration.get("reportDir")
                .getAsString());
        assertEquals(
            junit.getPath(),
            configuration.get("reportFile")
                .getAsString());
        assertEquals(
            status.getPath(),
            configuration.get("statusFile")
                .getAsString());
        JsonObject reports = json.getAsJsonObject("reports");
        assertEquals(
            junit.getPath(),
            reports.get("junit")
                .getAsString());
        assertEquals(
            status.getPath(),
            reports.get("status")
                .getAsString());
        String xml = read(junit);
        assertTrue(xml.contains("name=\"horizonqa.launchId\" value=\"session-1\""));
        assertTrue(xml.contains("name=\"horizonqa.exitCode\" value=\"0\""));
    }

    private static String withoutTimestamp(File file) throws IOException {
        return read(file).replaceFirst("timestamp=\"[^\"]*\"", "");
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void runtimeFailureInOneSinkDoesNotSkipLaterSinks() throws Exception {
        File statusFile = new File(temporaryFolder.getRoot(), "status.json");

        RunResult written = RunReportWriter.write(result(), null, statusFile, LogManager.getLogger());

        assertEquals(2, written.exitCode());
        assertEquals(
            "reporting:junit",
            written.issues()
                .get(0)
                .id());
        assertTrue(statusFile.isFile());
    }

    @Test
    public void liveStatusFailureRetainsLaunchIdInRewrittenJUnit() throws Exception {
        File directory = temporaryFolder.getRoot();
        File junit = new File(directory, "TEST-horizonqa.xml");
        File statusDirectory = temporaryFolder.newFolder("status-target");
        ReportConfig config = ReportConfig.forLiveRun("mod", false, directory, junit, statusDirectory, "session-2");

        RunResult written = RunReportWriter.write(result(), junit, statusDirectory, config, LogManager.getLogger());

        assertEquals(2, written.exitCode());
        String xml = read(junit);
        assertTrue(xml.contains("name=\"horizonqa.launchId\" value=\"session-2\""));
        assertTrue(xml.contains("name=\"horizonqa.exitCode\" value=\"2\""));
        assertTrue(xml.contains("REPORT_WRITE_ERROR"));
    }

    @Test
    public void statusFailureIsIncludedInJUnitReport() throws Exception {
        File junitFile = new File(temporaryFolder.getRoot(), "TEST.xml");
        File statusDirectory = temporaryFolder.newFolder("status-target");

        RunResult written = RunReportWriter.write(result(), junitFile, statusDirectory, LogManager.getLogger());

        assertEquals(
            "reporting:status",
            written.issues()
                .get(0)
                .id());
        assertTrue(junitFile.isFile());
        String junit = read(junitFile);
        assertTrue(junit.contains("REPORT_WRITE_ERROR"));
    }

    private static RunResult result() {
        return RunResult.completedCases("ci", Collections.emptyList(), Collections.emptyList(), "TEST.xml");
    }
}
