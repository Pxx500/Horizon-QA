"""File protocol checks for the live launcher, without starting Minecraft."""
import argparse
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile
from unittest.mock import Mock, patch


script = Path(__file__).with_name("hqa-live.py")
spec = importlib.util.spec_from_file_location("live", script)
live = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live)


class LiveLauncherTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="live session ")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.watch = {}
        for kind in live.KINDS:
            output = self.root / kind
            output.mkdir()
            self.watch[kind] = [str(output)]
            (self.root / "baseline" / kind).mkdir(parents=True)
        for directory in ("requests", "replies"):
            (self.root / directory).mkdir()
        live.write_json(self.root / "cli-state.json",
                        dict(sessionId="session", pid=os.getpid(), side="SERVER", project=str(self.root),
                             watch=self.watch, compile=None))

    def stage(self):
        seq, directory = live.reserve(self.root)
        deleted = live.stage_changes(self.root, self.watch, directory)
        return directory, deleted

    def invoke(self, command, *args, root=None):
        session = [] if command == "compare" else ["--session-dir", str(root or self.root)]
        if command == "shared-run":
            session = ["--shared-dir", str(self.root / "shared")]
        argv = [str(script), command, *session, *args]
        with patch.object(sys, "argv", argv), patch.object(sys, "stdout", io.StringIO()) as out, \
                patch.object(sys, "stderr", io.StringIO()) as err:
            code = live.main()
            return subprocess.CompletedProcess(argv, code, out.getvalue(), err.getvalue())

    def reply(self, command, **data):
        live.write_json(self.root / "replies/000001.reply.json",
                        dict(protocol=1, seq=1, command=command, code="OK", sessionId="session", data=data))

    def request(self):
        return live.read_json(self.root / "requests/000001.request.json")

    def test_profile_window_sent_only_with_samples(self):
        for seq, flags, warmup in ((1, ["--profile-warmup", "10"], 10), (2, [], 0)):
            result = self.invoke("run", "--no-wait", "--profile-samples", "40", *flags)
            self.assertEqual(result.returncode, 0, result.stderr)
            request = live.read_json(self.root / f"requests/{seq:06d}.request.json")
            self.assertEqual(request["args"]["profile"], dict(warmupTicks=warmup, sampleTicks=40))
        result = self.invoke("run", "--no-wait", "--profile-warmup", "5")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("profile", live.read_json(self.root / "requests/000003.request.json")["args"])

    def test_invalid_profiles_are_not_submitted(self):
        for flags in (["--profile-warmup", "-1", "--profile-samples", "1"], ["--profile-samples", "0"],
                      ["--profile-samples", "12001"], ["--profile-samples", "2147483647"],
                      ["--profile-warmup", "120001", "--profile-samples", "1"]):
            self.assertEqual(self.invoke("run", "--no-wait", *flags).returncode, 2)
        self.assertFalse(any((self.root / "requests").iterdir()))

    @staticmethod
    def profile():
        return dict(name="workload", requestedWarmupTicks=10, actualWarmupTicks=10, requestedSampleTicks=40,
                    actualSampleTicks=40, minMs=0.1, meanMs=2.5, p50Ms=2, p95Ms=4, p99Ms=5, effectiveTps=400,
                    allocatedBytesPerTick=64, gcCountDelta=0, gcTimeMsDelta=0, heapDeltaBytes=-50,
                    turboMultiplier=1, javaVersion="1.8", classesRedefined=0, interrupted=False, truncated=False)

    def compare_profiles(self, baseline, candidate, *flags):
        first, second = self.root / "a.json", self.root / "b.json"
        live.write_json(first, baseline)
        live.write_json(second, candidate)
        return self.invoke("compare", str(first), str(second), *flags)

    def test_compare_deltas_precision_and_zero_baseline(self):
        baseline = self.profile()
        result = self.compare_profiles(baseline, dict(baseline, minMs=0.3, meanMs=2, gcCountDelta=1,
                                                     allocatedBytesPerTick=96, heapDeltaBytes=-10))
        self.assertEqual(result.returncode, 0, result.stderr)
        data = json.loads(result.stdout)
        self.assertEqual((data["warnings"], result.stderr), ([], ""))
        self.assertEqual(data["budgetViolations"], [])
        self.assertFalse(data["regression"])
        metrics = data["metrics"]
        self.assertEqual(len(metrics), 10)
        self.assertEqual(metrics["meanMs"], dict(baseline=2.5, candidate=2, delta=-0.5, pctChange=-20))
        self.assertEqual(metrics["minMs"]["delta"], 0.2)
        self.assertEqual(metrics["allocatedBytesPerTick"]["pctChange"], 50)
        self.assertEqual(metrics["heapDeltaBytes"]["delta"], 40)
        self.assertIsNone(metrics["heapDeltaBytes"]["pctChange"])
        self.assertIsNone(metrics["gcCountDelta"]["pctChange"])

    def test_compare_budgets_are_inclusive_and_collect_all_violations(self):
        baseline = self.profile()
        candidate = dict(baseline, meanMs=2.75, p95Ms=4.5, allocatedBytesPerTick=80)
        flags = ["--max-mean-regression-pct", "10", "--max-p95-regression-pct", "12.5",
                 "--max-alloc-regression-pct", "25"]
        result = self.compare_profiles(baseline, candidate, *flags)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(json.loads(result.stdout)["regression"])
        flags[1::2] = ["9", "12", "24"]
        result = self.compare_profiles(baseline, candidate, *flags)
        self.assertEqual(result.returncode, 1, result.stderr)
        data = json.loads(result.stdout)
        self.assertTrue(data["regression"])
        self.assertEqual(data["budgetViolations"], [
            dict(metric="meanMs", pctChange=10, maxRegressionPct=9),
            dict(metric="p95Ms", pctChange=12.5, maxRegressionPct=12),
            dict(metric="allocatedBytesPerTick", pctChange=25, maxRegressionPct=24)])

    def test_compare_zero_baseline_and_unmeasurable_budgets(self):
        baseline = dict(self.profile(), allocatedBytesPerTick=0)
        flag = "--max-alloc-regression-pct"
        self.assertEqual(self.compare_profiles(baseline, baseline, flag, "0").returncode, 0)
        result = self.compare_profiles(baseline, self.profile(), flag, "50")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIsNone(json.loads(result.stdout)["budgetViolations"][0]["pctChange"])
        for limit in ("nan", "inf", "-1"):
            self.assertEqual(self.compare_profiles(baseline, baseline, flag, limit).returncode, 2)
        for candidate in (dict(baseline, allocatedBytesPerTick=None), dict(baseline, actualSampleTicks=0)):
            self.assertEqual(self.compare_profiles(baseline, candidate, flag, "10").returncode, 2)

    def test_allocation_budget_rejects_either_truncated_profile(self):
        full = self.profile()
        short = dict(full, actualSampleTicks=1, truncated=True)
        for baseline, candidate in ((full, short), (short, full)):
            result = self.compare_profiles(baseline, candidate, "--max-alloc-regression-pct", "0")
            self.assertEqual(result.returncode, 2)
            self.assertIn("truncated", result.stderr)

    def test_compare_warns_on_environment_and_incomplete_windows(self):
        baseline = dict(self.profile(), interrupted=True, allocatedBytesPerTick=None)
        candidate = dict(self.profile(), truncated=True, javaVersion="17", turboMultiplier=2,
                         requestedWarmupTicks=20, requestedSampleTicks=90, classesRedefined=1)
        result = self.compare_profiles(baseline, candidate)
        self.assertEqual(result.returncode, 0, result.stderr)
        data = json.loads(result.stdout)
        self.assertNotIn("allocatedBytesPerTick", data["metrics"])
        self.assertEqual(len(data["warnings"]), 7)
        for key in ("javaVersion", "turboMultiplier", "requestedWarmupTicks", "requestedSampleTicks",
                    "classesRedefined", "baseline is interrupted", "candidate is truncated"):
            self.assertTrue(any(key in warning for warning in data["warnings"]))
            self.assertIn(key, result.stderr)

    def test_compare_rejects_missing_or_invalid_files(self):
        self.assertEqual(self.invoke("compare", str(self.root / "missing"), "other").returncode, 2)
        for bad in ([], {}, dict(self.profile(), minMs=True), dict(self.profile(), interrupted=0),
                    dict(self.profile(), p95Ms=float("nan")), dict(self.profile(), actualSampleTicks=41)):
            result = self.compare_profiles(self.profile(), bad)
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, "")
            self.assertIn("b.json", result.stderr)

    def test_command_preserves_slash_and_returns_reply_even_for_zero_executions(self):
        self.reply("command", result=0, lines=["unknown command"], truncated=False)
        result = self.invoke("command", "/spark profiler start")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], {"command": "/spark profiler start"})
        self.assertEqual(json.loads(result.stdout)["data"]["lines"], ["unknown command"])

    def test_command_rejection_returns_two(self):
        reply = dict(protocol=1, seq=1, command="command", code="INVALID_REQUEST", sessionId="session")
        live.write_json(self.root / "replies/000001.reply.json", reply)
        result = self.invoke("command", "  ")
        self.assertEqual(result.returncode, 2)
        self.assertEqual(json.loads(result.stdout), reply)

    def test_debug_controls(self):
        for seq, command in enumerate(("pause", "resume", "release"), start=1):
            live.write_json(self.root / f"replies/{seq:06d}.reply.json",
                            dict(protocol=1, seq=seq, sessionId="session", command=command, code="OK", data={}))
            result = self.invoke(command)
            self.assertEqual(result.returncode, 0, result.stderr)
            request = live.read_json(self.root / f"requests/{seq:06d}.request.json")
            self.assertEqual((request["command"], request["args"]), (command, {}))

    def test_step_with_test_and_cap(self):
        self.reply("step", ticksExecuted=3)
        result = self.invoke("step", "--ticks", "3", "--inspect-test-id", "id", "--max-blocks", "9")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(ticks=3, inspect=dict(testId="id", maxBlocks=9)))

    def test_step_with_box(self):
        self.reply("step")
        result = self.invoke("step", "--ticks", "1", "--inspect-box=-2,0,0,1,1,1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(ticks=1, inspect=dict(box=[-2, 0, 0, 1, 1, 1])))

    def test_inspect_label_and_sections(self):
        self.reply("inspect")
        result = self.invoke("inspect", "--test-id", "id", "--label", "chest",
                             "--include", "blocks,tileEntities", "--max-blocks", "5")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(testId="id", label="chest",
                                                     include=["blocks", "tileEntities"], maxBlocks=5))

    def test_client_diff_uses_implicit_cell(self):
        self.reply("step", clientDiff=dict(mismatchCount=0))
        result = self.invoke("step", "--ticks", "1", "--client-diff")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(ticks=1, clientDiff=True))
        self.assertEqual(json.loads(result.stdout)["data"]["clientDiff"]["mismatchCount"], 0)

    def test_client_diff_with_explicit_box(self):
        self.reply("step")
        result = self.invoke("step", "--client-diff", "--ticks", "2", "--inspect-box=-1,2,3,4,5,6", "--max-blocks", "7")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(ticks=2, clientDiff=True,
                                                      inspect=dict(box=[-1, 2, 3, 4, 5, 6], maxBlocks=7)))

    def test_gui_without_cell(self):
        self.reply("inspect", gui=dict(open=False, screenClass=None, slots=[], buttons=[]))
        result = self.invoke("inspect", "--gui")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(gui=True))
        self.assertIsNone(json.loads(result.stdout)["data"]["gui"]["screenClass"])

    def test_gui_with_world_inspection(self):
        self.reply("inspect")
        result = self.invoke("inspect", "--gui", "--test-id", "id", "--include", "players")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(gui=True, testId="id", include=["players"]))

    def test_handoff(self):
        self.reply("handoff")
        result = self.invoke("handoff")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.request()["command"], self.request()["args"]), ("handoff", {}))

    def test_reclaim(self):
        self.reply("reclaim", releasedCells=1)
        result = self.invoke("reclaim")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.request()["command"], self.request()["args"]), ("reclaim", {}))
        self.assertEqual(json.loads(result.stdout)["data"]["releasedCells"], 1)

    def test_invalid_step_and_box_never_published(self):
        for ticks in ("0", "12001"):
            self.assertEqual(self.invoke("step", "--ticks", ticks).returncode, 2)
        self.assertEqual(self.invoke("inspect", "--box", "1,2").returncode, 2)
        self.assertFalse(any((self.root / "requests").iterdir()))

    def test_submit_then_wait_verifies_original_selection_even_after_shutdown(self):
        result = self.invoke("run", "--tests", "a,b", "--keep-on-failure", "--start-paused", "--no-wait")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), dict(seq=1, command="run", status="submitted"))
        self.assertEqual(self.request()["args"], dict(tests=["a", "b"], startPaused=True, keepOnFailure=True,
                                                     deleted=dict(mod=[], test=[])))
        (self.root / "requests/000001.request.json").rename(self.root / "requests/000001.claimed.json")
        self.reply("run", exitCode=1)
        live.write_json(self.root / "closed.json", dict(reason="stop"))
        with patch.object(subprocess, "run", return_value=Mock(returncode=1)) as verify:
            result = self.invoke("wait", "--seq", "1")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertEqual(verify.call_args.args[0][-4:], ["--tests", "a,b", "--launch-id", "session-1"])
        self.assertEqual(len(list((self.root / "stage").iterdir())), 1)
        with patch.object(subprocess, "run", return_value=Mock(returncode=0)):
            self.assertEqual(self.invoke("wait", "--seq", "1").returncode, 2)

    def test_history_combines_completed_runs_after_shutdown_in_numeric_order(self):
        live.write_json(self.root / "closed.json", dict(reason="stop"))
        runs = self.root / "runs"
        (runs / "000003").mkdir(parents=True)
        failure = dict(id="slow", status="TIMED_OUT", message="Timed out after 10 ticks")
        skipped = dict(id="skip", status="SKIPPED", message="missing mod")
        for seq in (1000000, 2):
            directory = runs / f"{seq:06d}"
            directory.mkdir()
            tests = [dict(id="fast", status="PASSED", message="")] if seq == 2 else [failure, skipped]
            data = dict(tests=tests, counts=dict(passed=int(seq == 2)), exitCode=0, applied=dict(dynamic=["Suite"]),
                        held=None if seq == 2 else dict(failureSnapshots={"slow": "failure-state.json"}))
            live.write_json(directory / "live.json", dict(sessionId="session", seq=seq, code="OK", data=data))
            live.write_json(directory / "horizonqa-result.json",
                            dict(launchId=f"session-{seq}", status="passed", wallTimeSeconds=1.5))
        live.write_json(runs / "000002/profile.json", self.profile())
        result = self.invoke("history")
        self.assertEqual(result.returncode, 0, result.stderr)
        history = json.loads(result.stdout)
        self.assertEqual(history["sessionId"], "session")
        first, second = history["runs"]
        self.assertEqual(first, dict(seq=2, tests=["fast"], exitCode=0, status="passed", counts=dict(passed=1),
                                     wallTimeSeconds=1.5, applied=dict(dynamic=["Suite"]), held=None,
                                     profileMeanMs=2.5, profileP95Ms=4, failures=[]))
        self.assertEqual(second["seq"], 1000000)
        self.assertEqual(second["tests"], ["slow", "skip"])
        self.assertEqual(second["failures"], [failure])
        self.assertEqual(second["held"]["failureSnapshots"]["slow"], "failure-state.json")
        self.assertIsNone(second["profileMeanMs"])
        self.assertIsNone(second["profileP95Ms"])

    def test_history_includes_failed_and_empty_runs_without_reports(self):
        failure = dict(id="broken", status="ERROR", message="aborted")
        for seq, code, data in ((1, "INTERNAL_ERROR", {}), (2, "OK", {}), (3, "RUN_INTERRUPTED", {"tests": [failure]})):
            directory = self.root / f"runs/{seq:06d}"
            directory.mkdir(parents=True)
            live.write_json(directory / "live.json", dict(sessionId="session", seq=seq, code=code, data=data,
                                                         message="no result", restartRequired=True))
        result = self.invoke("history")
        self.assertEqual(result.returncode, 0, result.stderr)
        rows = json.loads(result.stdout)["runs"]
        self.assertEqual([row["code"] for row in rows], ["INTERNAL_ERROR", "OK", "RUN_INTERRUPTED"])
        for seq, row in enumerate(rows, 1):
            self.assertEqual(row["seq"], seq)
            self.assertEqual(row["message"], "no result")
            self.assertTrue(row["restartRequired"])
            self.assertEqual(row["exitCode"], 2)
            self.assertEqual(row["tests"], ["broken"] if seq == 3 else [])
            self.assertEqual(row["failures"], [failure] if seq == 3 else [])
            self.assertIsNone(row["wallTimeSeconds"])

    def test_history_rejects_missing_invalid_or_mismatched_sessions(self):
        self.assertEqual(self.invoke("history", root=self.root / "absent").returncode, 2)
        self.assertEqual(self.invoke("history").returncode, 2)
        directory = self.root / "runs/000001"
        directory.mkdir(parents=True)
        live.write_json(directory / "live.json", dict(sessionId="other", seq=1))
        live.write_json(directory / "horizonqa-result.json", {})
        result = self.invoke("history")
        self.assertEqual(result.returncode, 2)
        self.assertIn("mismatched run", result.stderr)

    def test_status_threads_combines_with_gc(self):
        self.reply("status", threads=[], deadlockedThreads=[])
        result = self.invoke("status", "--threads", "--gc")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"], dict(threads=True, gc=True))

    def test_status_gc_envelope(self):
        self.reply("status", dynamicClassCount=0)
        result = self.invoke("status", "--gc")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request(), dict(protocol=1, seq=1, command="status",
                                             sessionId="session", args={"gc": True}))

    def test_omitted_tests_select_all_and_verify_with_empty_selector(self):
        self.reply("run", exitCode=0)
        with patch.object(subprocess, "run", return_value=Mock(returncode=0)) as verify:
            result = self.invoke("run")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.request()["args"]["tests"], [])
        verify.assert_called_once()
        self.assertEqual(verify.call_args.args[0], [sys.executable, str(live.TOOLS / "verify-client-reports.py"),
                                                  str(self.root / "runs/000001"), "--tests", "",
                                                  "--launch-id", "session-1"])

    def test_empty_selector_token_does_not_run_the_whole_suite(self):
        for value in ("", " ", "suite,"):
            result = self.invoke("run", "--tests", value)
            self.assertEqual(result.returncode, 2)
            self.assertIn("Empty test selector", result.stderr)
        self.assertFalse(any((self.root / "requests").iterdir()))

    def write_log(self):
        (self.root / "runtime").mkdir()
        (self.root / "runtime/gradle.log").write_text(
            "".join(f"log line {i}\n" for i in range(35)), encoding="utf-8")

    def assert_log_tail(self, result):
        self.assertEqual(result.returncode, 2)
        self.assertEqual(result.stderr.splitlines()[-30:], [f"log line {i}" for i in range(5, 35)])
        self.assertNotIn("log line 4\n", result.stderr)

    def test_dead_server_reports_log_tail_before_sending(self):
        self.write_log()
        dead = subprocess.Popen([sys.executable, "-c", "pass"])
        dead.wait(timeout=10)
        live.write_json(self.root / "cli-state.json", dict(sessionId="session", pid=dead.pid, side="SERVER"))
        result = self.invoke("status")
        self.assertIn(f"Server process {dead.pid} exited", result.stderr)
        self.assert_log_tail(result)
        self.assertFalse(any((self.root / "requests").iterdir()))

    def test_request_timeout_reports_log_tail(self):
        self.write_log()
        result = self.invoke("status", "--timeout-seconds", "0")
        self.assertIn("Timed out waiting for", result.stderr)
        self.assert_log_tail(result)

    def launch(self, *args, side="CLIENT"):
        root = self.root / "fresh session"

        def ready(command, **kwargs):
            launch_id = next(arg.split(".launchId=")[1] for arg in command if ".launchId=" in arg)
            live.write_json(root / "ready.json", dict(protocol=1, launchId=launch_id, sessionId="session",
                                                      pid=os.getpid(), side=side))
            return Mock(pid=42, **{"poll.return_value": None})

        with patch.object(subprocess, "Popen", side_effect=ready) as popen:
            result = self.invoke("start", "--agent-jar", str(script), "--project-root", str(self.root),
                                 "--mod-classes", "mod", *args, root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(live.read_json(root / "cli-state.json")["side"], side)
        return root, popen.call_args.args[0]

    def test_multiplayer_launch_isolates_three_runtimes_and_shares_only_coordination(self):
        root = self.root / "mp"
        commands = []

        def ready(command, **kwargs):
            commands.append(command)
            directory = Path(next(arg.split(".live.dir=")[1] for arg in command if ".live.dir=" in arg))
            launch_id = next(arg.split(".launchId=")[1] for arg in command if ".launchId=" in arg)
            (directory / "runtime/client-classpath-ready").touch()
            (directory / "baseline").mkdir()
            live.write_json(directory / "ready.json", dict(protocol=1, launchId=launch_id, sessionId=launch_id,
                            pid=os.getpid(), side="SERVER" if directory == root else "CLIENT"))
            return Mock(pid=42, **{"poll.return_value": None})

        with patch.object(subprocess, "Popen", side_effect=ready), patch.object(live, "compile_outputs") as compile:
            result = self.invoke("start", "--accept-eula", "--players", "Alice,Bob", "--agent-jar", str(script),
                                 "--project-root", str(self.root), "--mod-classes", "mod", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        compile.assert_called_once()
        self.assertEqual(set(json.loads(result.stdout)["clients"]), {"Alice", "Bob"})
        self.assertEqual(len(commands), 3)
        for command in commands:
            self.assertIn(f"--mcJvmArgs=-Dhorizonqa.multiplayer.dir={root / 'multiplayer'}", command)
            self.assertIn("--mcJvmArgs=-Dhorizonqa.multiplayer.players=Alice,Bob", command)
        for name, command in zip(("Alice", "Bob"), commands[1:]):
            directory = root / "clients" / name
            self.assertIn(f"--username={name}", command)
            self.assertIn("--mcJvmArgs=-Dhorizonqa.client=false", command)
            self.assertIn(f"--mcJvmArgs=-Dhorizonqa.live.dir={directory}", command)
            self.assertNotIn("--mcJvmArgs=-Dhorizonqa.client.window=normal", command)
            self.assertTrue((directory / "cli-state.json").is_file())
        self.assertEqual(live.read_json(root / "cli-state.json")["start"]["players"], "Alice,Bob")

    def test_differing_launch_snapshots_stop_the_entire_group(self):
        def launch(args, directory, player, watch):
            (directory / "runtime").mkdir(parents=True)
            (directory / "runtime/client-classpath-ready").touch()
            (directory / "baseline").mkdir()
            (directory / "baseline/Mod.class").write_bytes(b"other" if player == "Bob" else b"same")
            return Mock(**{"poll.return_value": None}), "launch", "CLIENT" if player else "SERVER"

        with patch.object(live, "launch", side_effect=launch), patch.object(live, "stop_failed_start") as stop:
            result = self.invoke("start", "--accept-eula", "--players", "Alice,Bob", "--agent-jar", str(script),
                                 "--project-root", str(self.root), "--mod-classes", "mod", root=self.root / "mp")
        self.assertEqual(result.returncode, 2)
        self.assertIn("different watched outputs", result.stderr)
        self.assertEqual(stop.call_count, 3)

    def test_invalid_multiplayer_names_fail_before_launch(self):
        with patch.object(subprocess, "Popen") as launch:
            for names in ("Alice", "Alice,alice", "Alice,../Bob", "Alice,", "Bob,thisnameistoolong"):
                result = self.invoke("start", "--accept-eula", "--players", names, "--agent-jar", str(script),
                                     "--mod-classes", "mod", root=self.root / "invalid")
                self.assertEqual(result.returncode, 2)
                self.assertIn("--players", result.stderr)
        launch.assert_not_called()

    def multiplayer(self):
        state = live.read_json(self.root / "cli-state.json")
        for name in ("Alice", "Bob"):
            directory = self.root / "clients" / name
            (directory / "requests").mkdir(parents=True)
            (directory / "replies").mkdir()
            live.write_json(directory / "cli-state.json", dict(state, side="CLIENT", sessionId=name))
        live.write_json(self.root / "cli-state.json", dict(state, players=["Alice", "Bob"]))

    def test_all_prepare_before_any_apply_then_only_server_runs(self):
        self.multiplayer()
        (self.root / "mod/Edit.class").write_bytes(b"edited")
        calls = []

        def reply(path, deadline, check):
            directory = path.parent.parent
            request = live.read_json(directory / "requests" / path.name.replace("reply", "request"))
            calls.append((request["sessionId"], request["command"], request["args"]["transaction"]))
            if request["command"] == "prepare":
                self.assertEqual((directory / "stage/000001/mod/Edit.class").read_bytes(), b"edited")
            return dict(request, code="OK")

        with patch.object(live, "wait_for", side_effect=reply):
            result = self.invoke("run", "--tests", "mod:Suite.test", "--no-wait")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([(name, phase) for name, phase, _ in calls],
                         [(name, phase) for phase in ("prepare", "apply") for name in ("session", "Alice", "Bob")])
        request = live.read_json(self.root / "requests/000003.request.json")
        self.assertEqual(request["command"], "run")
        self.assertEqual({token for _, _, token in calls}, {request["args"]["transaction"]})
        self.assertFalse((self.root / "restart-required.json").exists())

    def test_prepare_rejection_discards_every_plan_without_apply_or_run(self):
        self.multiplayer()
        calls = []

        def reject(directory, phase, *args):
            calls.append((directory.name, phase))
            if phase == "prepare" and directory.name == "Bob":
                return dict(code="TRANSFORMED_CLASS_BLOCKED"), 2
            return dict(code="OK"), 0

        with patch.object(live, "endpoint", side_effect=reject):
            result = self.invoke("run", "--no-wait")
        self.assertEqual(result.returncode, 2)
        self.assertEqual(json.loads(result.stdout)["code"], "TRANSFORMED_CLASS_BLOCKED")
        self.assertEqual([phase for _, phase in calls], ["prepare"] * 3 + ["abortPrepare"] * 3)
        self.assertFalse((self.root / "restart-required.json").exists())

    def test_partial_apply_requires_restart_even_if_next_stage_is_empty(self):
        self.multiplayer()
        calls = []

        def fail(directory, phase, *args):
            calls.append((directory.name, phase))
            if directory.name == "Alice" and phase == "apply":
                return dict(code="INTERNAL_ERROR", restartRequired=False), 2
            return dict(code="OK"), 0

        with patch.object(live, "endpoint", side_effect=fail):
            for _ in range(2):
                result = self.invoke("run", "--no-wait")
                self.assertEqual(result.returncode, 2)
                self.assertTrue(json.loads(result.stdout)["restartRequired"])
        self.assertEqual([phase for _, phase in calls], ["prepare"] * 3 + ["apply"] * 2 + ["abortPrepare"] * 3)

    def test_lost_apply_acknowledgement_is_an_uncertain_commit(self):
        self.multiplayer()
        with patch.object(live, "endpoint", side_effect=lambda directory, phase, *args:
                          self.raise_timeout() if phase == "apply" else (dict(code="OK"), 0)):
            result = self.invoke("run", "--no-wait")
        self.assertEqual(result.returncode, 2)
        self.assertTrue(json.loads(result.stdout)["restartRequired"])

    @staticmethod
    def raise_timeout():
        raise TimeoutError("reply lost")

    def test_clean_stop_checks_each_client_closure_and_exit(self):
        self.multiplayer()
        for directory in (self.root, self.root / "clients/Alice", self.root / "clients/Bob"):
            state = live.read_json(directory / "cli-state.json")
            live.write_json(directory / "closed.json", dict(protocol=1, sessionId=state["sessionId"], reason="stop"))
        with patch.object(live, "alive", return_value=False) as alive, patch.object(live, "cleanup_runtime") as cleanup:
            result = self.invoke("stop")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(alive.call_count, 3)
        self.assertEqual(cleanup.call_count, 3)

    def test_multiplayer_crash_stops_and_waits_for_each_client_before_reporting_server_error(self):
        self.multiplayer()
        (self.root / "multiplayer").mkdir()
        live.write_json(self.root / "closed.json", dict(protocol=1, sessionId="session", reason="crash"))
        stub = """
from pathlib import Path
import json, time
while not Path("stop").is_file():
    time.sleep(.01)
Path("closed.json").write_text(json.dumps(dict(protocol=1, sessionId=Path.cwd().name, reason="stop")))
"""
        children = []
        try:
            for directory in (self.root / "clients").iterdir():
                child = subprocess.Popen([sys.executable, "-c", stub], cwd=directory)
                children.append(child)
                state = live.read_json(directory / "cli-state.json")
                live.write_json(directory / "cli-state.json", dict(state, pid=child.pid))
            # On POSIX a child must be reaped before kill(pid, 0) reports its exit.
            with patch.object(live, "alive", side_effect=lambda pid: any(
                    child.pid == pid and child.poll() is None for child in children)):
                result = self.invoke("stop", "--timeout-seconds", "5")
            self.assertEqual(result.returncode, 2)
            self.assertIn("crash", result.stderr)
            self.assertNotIn("Multiplayer shutdown failed", result.stderr)
            self.assertTrue((self.root / "multiplayer/stop").exists())
            for directory in (self.root / "clients").iterdir():
                self.assertTrue((directory / "stop").exists())
            self.assertEqual([child.poll() for child in children], [0, 0])
        finally:
            for child in children:
                if child.poll() is None:
                    child.kill()
                child.wait()

    def test_multiplayer_restart_preserves_players_and_replaces_all_endpoints(self):
        root = self.restart_source()
        state = live.read_json(root / "cli-state.json")
        state["players"] = ["Alice", "Bob"]
        state["start"]["players"] = "Alice,Bob"
        live.write_json(root / "cli-state.json", state)
        (root / "multiplayer").mkdir()
        for name in state["players"]:
            directory = root / "clients" / name
            directory.mkdir(parents=True)
            live.write_json(directory / "cli-state.json", dict(sessionId=name, pid=42))
            live.write_json(directory / "ready.json", dict(protocol=1, sessionId=name, pid=42))
        with patch.object(live, "alive", return_value=False), patch.object(live, "cleanup_runtime") as stop, \
                patch.object(live, "start", return_value={}) as start:
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual({call.args[0] for call in stop.call_args_list},
                         {root, root / "clients/Alice", root / "clients/Bob"})
        self.assertTrue((root / "multiplayer/stop").is_file())
        self.assertEqual(start.call_args.args[0].players, "Alice,Bob")
        for name in state["players"]:
            self.assertTrue((root / "clients" / name / "stop").is_file())

    def test_status_reports_disconnected_participant(self):
        self.multiplayer()
        self.reply("status", state="PAUSED")
        for name in ("Alice", "Bob"):
            live.write_json(self.root / "clients" / name / "replies/000001.reply.json",
                            dict(protocol=1, seq=1, command="status", code="OK", sessionId=name,
                                 data=dict(state="IDLE" if name == "Alice" else "DISCONNECTED")))
        result = self.invoke("status")
        self.assertEqual(result.returncode, 2)
        self.assertEqual(json.loads(result.stdout)["data"]["clients"]["Bob"]["state"], "DISCONNECTED")

    def test_integrated_client_launch(self):
        root, command = self.launch("--client")
        self.assertIn("-PhorizonQaClientTask=:runClient17", command)
        self.assertIn(f"-PhorizonQaClientReportDir={root / 'runtime'}", command)
        self.assertIn(f"-PhorizonQaLiveOutputs={root / 'runtime/watch.json'}", command)
        self.assertNotIn("-PhorizonQaAcceptEula=true", command)
        self.assertNotIn("--mcJvmArgs=-Dhorizonqa.client.worldCopy=true", command)
        self.assertIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)
        index = command.index(":runClient17")
        self.assertEqual(command[index + 1:index + 5], ["--mcArgs=--width", "--mcArgs=1280",
                                                       "--mcArgs=--height", "--mcArgs=720"])
        for flag in ("mode=ci", "client=true", "world=normal", "turbo=1", "autoRun=false", "stopServer=false",
                     f"live.dir={root}"):
            self.assertIn(f"--mcJvmArgs=-Dhorizonqa.{flag}", command)
        self.assertIn(f"--mcJvmArgs=-javaagent:{script.resolve()}={root / 'baseline'}", command)

    def test_invalid_window_mode_is_rejected(self):
        for mode in ("popup", "background"):
            with self.assertRaises(SystemExit) as failure:
                self.invoke("start", "--client", "--window-mode", mode)
            self.assertEqual(failure.exception.code, 2)

    def test_window_mode_is_forwarded_and_saved_for_restart(self):
        root, command = self.launch("--client", "--window-mode", "hidden")
        self.assertIn("--mcJvmArgs=-Dhorizonqa.client.window=hidden", command)
        self.assertEqual(live.read_json(root / "cli-state.json")["start"]["window_mode"], "hidden")

    def test_world_save_copied_under_launch_id(self):
        save = self.root / "closed save"
        (save / "region").mkdir(parents=True)
        (save / "level.dat").write_bytes(b"level")
        (save / "region/file").write_bytes(b"region")
        root, command = self.launch("--client", "--client-task", ":runClient", "--world-save", save.name)
        self.assertIn("-PhorizonQaClientTask=:runClient", command)
        self.assertIn(":runClient", command)
        self.assertIn("--mcJvmArgs=-Dhorizonqa.client.worldCopy=true", command)
        options = live.read_json(root / "cli-state.json")["start"]
        self.assertTrue(options["client"])
        self.assertEqual(options["client_task"], ":runClient")
        self.assertEqual(options["world_save"], str(save))
        self.assertEqual(options["agent_jar"], str(script.resolve()))
        launch = live.read_json(root / "ready.json")["launchId"]
        copy = root / "runtime/scratch" / f"world-{launch}"
        self.assertEqual((copy / "level.dat").read_bytes(), b"level")
        self.assertEqual((copy / "region/file").read_bytes(), b"region")
        (copy / "level.dat").write_bytes(b"changed")
        self.assertEqual((save / "level.dat").read_bytes(), b"level")

    def test_invalid_world_and_server_arguments_fail_before_launch(self):
        save = self.root / "save"
        save.mkdir()
        root = save / "nested session"
        with patch.object(subprocess, "Popen") as popen:
            for args, message in [((), "--accept-eula"),
                                  (("--accept-eula", "--window-mode", "normal"), "requires --client"),
                                  (("--accept-eula", "--world-save", str(save)), "requires --client"),
                                  (("--client", "--world-save", str(save)), "must contain level.dat")]:
                result = self.invoke("start", "--mod-classes", "mod", *args, root=root)
                self.assertEqual(result.returncode, 2)
                self.assertIn(message, result.stderr)
            (save / "level.dat").touch()
            result = self.invoke("start", "--mod-classes", "mod", "--client", "--world-save", str(save), root=root)
            self.assertEqual(result.returncode, 2)
            self.assertIn("outside the source save", result.stderr)
            popen.assert_not_called()
        self.assertFalse(root.exists())

    def test_dedicated_server_still_uses_eula_and_server_task(self):
        root, command = self.launch("--accept-eula", side="SERVER")
        self.assertIn("-PhorizonQaServerTask=:runServer17", command)
        self.assertIn(f"-PhorizonQaServerReportDir={root / 'runtime'}", command)
        self.assertIn("-PhorizonQaAcceptEula=true", command)
        self.assertNotIn("--mcJvmArgs=-Dhorizonqa.client=true", command)
        self.assertIn(":runServer17", command)
        self.assertIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)

    def test_fullpack_mods_properties_and_jbr_persist_across_restart(self):
        jars = [self.root / name for name in ("hqa.jar", "other mod.jar")]
        for jar in jars:
            jar.touch()
        root, command = self.launch("--accept-eula", "--server-task", ":runFullPackServer",
                                    "--runtime-mod", jars[0].name, "--runtime-mod", str(jars[1]),
                                    "--gradle-prop", "fullPackJbr=25", "--gradle-prop", "key=a=b", side="SERVER")
        saved = live.read_json(root / "cli-state.json")["start"]
        self.assertEqual(saved["runtime_mod"], list(map(str, jars)))
        self.assertEqual(saved["gradle_prop"], ["fullPackJbr=25", "key=a=b"])
        with patch.object(live, "stop_for_restart"), patch.object(live, "alive", return_value=True), \
                patch.object(subprocess, "Popen", side_effect=self.new_server) as launch:
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        for directory, args in ((root, command), (Path(json.loads(result.stdout)["sessionDir"]), launch.call_args.args[0])):
            manifest = directory / "runtime/runtime-mods.json"
            self.assertEqual(live.read_json(manifest), list(map(str, jars)))
            self.assertIn(f"-PhorizonQaRuntimeModsFile={manifest}", args)
            self.assertIn("-PfullPackJbr=25", args)
            self.assertIn("-Pkey=a=b", args)
            self.assertIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", args)

    def test_fullpack_explicit_jvm_override(self):
        _, command = self.launch("--client", "--client-task", ":runFullPack", "--gradle-prop", "fullPackJbr=21",
                                 "--mc-jvm-arg=-XX:-AllowEnhancedClassRedefinition")
        self.assertNotIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)

    def test_invalid_runtime_mods_and_reserved_gradle_properties_fail_before_launch(self):
        (self.root / "prod.jar").touch()
        (self.root / "hqa-dev.jar").touch()
        for flags in (["--runtime-mod", "prod.jar", "--horizon-qa-jar", "dev.jar"],
                      ["--runtime-mod", "missing.jar"], ["--runtime-mod", "hqa-dev.jar"],
                      ["--gradle-prop", "key"], ["--gradle-prop", "=value"],
                      ["--gradle-prop", "horizonQaServerTask=other"]):
            with self.subTest(flags=flags), patch.object(subprocess, "Popen") as launch:
                result = self.invoke("start", "--accept-eula", "--project-root", str(self.root), "--mod-classes",
                                     "mod", "--agent-jar", str(script), *flags, root=self.root / "new")
                self.assertEqual(result.returncode, 2)
                self.assertIn(flags[0], result.stderr)
                launch.assert_not_called()

    def test_java_8_server_task(self):
        _, command = self.launch("--accept-eula", "--server-task", ":examples:runServer", side="SERVER")
        self.assertIn(":examples:runServer", command)
        self.assertNotIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)

    def test_java_8_client_task(self):
        _, command = self.launch("--client", "--client-task", ":examples:runClient")
        self.assertIn(":examples:runClient", command)
        self.assertNotIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)

    def test_explicit_negative_jvm_flag_suppresses_automatic_enhanced_redefinition(self):
        _, command = self.launch("--accept-eula", "--server-task", ":examples:runServer17",
                                 "--mc-jvm-arg=-XX:-AllowEnhancedClassRedefinition", side="SERVER")
        self.assertIn("--mcJvmArgs=-XX:-AllowEnhancedClassRedefinition", command)
        self.assertNotIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)

    def test_enhanced_redefinition_auto_enables_for_modern_java_tasks_and_respects_overrides(self):
        for suffix in ("17", "21", "25"):
            root = self.root / f"jbr-{suffix}"
            with patch.object(subprocess, "Popen", side_effect=lambda cmd, **kw: (
                live.write_json(root / "ready.json", dict(
                    protocol=1,
                    launchId=next(a.split(".launchId=")[1] for a in cmd if ".launchId=" in a),
                    sessionId="session", pid=os.getpid(), side="SERVER")),
                Mock(pid=42, **{"poll.return_value": None}))[1]) as popen:
                result = self.invoke("start", "--accept-eula", "--server-task", f":examples:runServer{suffix}",
                                     "--agent-jar", str(script), "--project-root", str(self.root),
                                     "--mod-classes", "mod", root=root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", popen.call_args.args[0])

        _, disabled = self.launch("--accept-eula", "--server-task", ":examples:runServer17",
                                  "--no-enhanced-redefinition", "--mc-jvm-arg=-Xmx2G", side="SERVER")
        self.assertNotIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", disabled)
        self.assertIn("--mcJvmArgs=-Xmx2G", disabled)

        root = self.root / "forced-jbr"
        with patch.object(subprocess, "Popen", side_effect=lambda cmd, **kw: (
            live.write_json(root / "ready.json", dict(
                protocol=1,
                launchId=next(a.split(".launchId=")[1] for a in cmd if ".launchId=" in a),
                sessionId="session", pid=os.getpid(), side="CLIENT")),
            Mock(pid=42, **{"poll.return_value": None}))[1]) as popen:
            result = self.invoke("start", "--client", "--enhanced-redefinition",
                                 "--agent-jar", str(script), "--project-root", str(self.root),
                                 "--mod-classes", "mod", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", popen.call_args.args[0])

    def test_start_timeout_terminates_process_tree_after_grace_period(self):
        root = self.root / "stuck"
        child = Mock(pid=42)
        child.poll.return_value = None
        child.wait.side_effect = [subprocess.TimeoutExpired("gradle", 2), 1]
        with patch.object(subprocess, "Popen", return_value=child), \
                patch.object(live, "wait_for", side_effect=TimeoutError("no ready.json")), \
                patch.object(live, "terminate_tree") as terminate:
            result = self.invoke("start", "--accept-eula", "--agent-jar", str(script),
                                 "--project-root", str(self.root), "--mod-classes", "mod", root=root)
        self.assertEqual(result.returncode, 2)
        self.assertIn("no ready.json", result.stderr)
        self.assertTrue((root / "stop").is_file())
        self.assertEqual([call.kwargs["timeout"] for call in child.wait.call_args_list], [2, 5])
        terminate.assert_called_once_with(child.pid)

    def test_startup_exit_reports_log_tail_and_requests_shutdown(self):
        root = self.root / "fresh session"

        def launch(command, **kwargs):
            kwargs["stdout"].write(b"startup failed in Gradle\n")
            return Mock(returncode=1, **{"poll.return_value": 1})

        with patch.object(subprocess, "Popen", side_effect=launch):
            result = self.invoke("start", "--accept-eula", "--agent-jar", str(script),
                                 "--project-root", str(self.root), "--mod-classes", "mod", root=root)
        self.assertEqual(result.returncode, 2)
        self.assertIn("Gradle exited with 1", result.stderr)
        self.assertIn("startup failed in Gradle", result.stderr)
        self.assertTrue((root / "stop").exists())

    def stop(self, *args, session="session"):
        self.write_log()
        runtime = self.root / "runtime"
        for directory in ("game/logs", "game/screenshots", "game/crash-reports", "game/world", "classpath"):
            path = runtime / directory / "file"
            path.parent.mkdir(parents=True)
            path.write_bytes(directory.encode())
        capture = self.root / "runs/000001/artifacts/test/inventory.png"
        capture.parent.mkdir(parents=True)
        capture.write_bytes(b"inventory")
        live.write_json(self.root / "runs/000001/live.json", {"exitCode": 0})
        live.write_json(self.root / "ready.json", {"sessionId": "session"})
        self.reply("stop")
        write = live.write_json

        def publish(path, request):
            write(path, request)
            write(self.root / "closed.json", dict(protocol=1, sessionId=session, reason="stop"))

        with patch.object(live, "write_json", side_effect=publish), \
                patch.object(live, "alive", side_effect=[True, True, True, False]):
            return self.invoke("stop", *args)

    def test_stop_preserves_diagnostics_and_session_evidence(self):
        result = self.stop()
        self.assertEqual(result.returncode, 0, result.stderr)
        runtime = self.root / "runtime"
        diagnostics = runtime / "diagnostics"
        self.assertEqual((self.root / "runs/000001/artifacts/test/inventory.png").read_bytes(), b"inventory")
        self.assertEqual((diagnostics / "gradle.log").read_bytes(), (runtime / "gradle.log").read_bytes())
        for name in ("logs", "screenshots", "crash-reports"):
            self.assertEqual((diagnostics / name / "file").read_bytes(), f"game/{name}".encode())
        for name in ("game", "classpath"):
            self.assertFalse((runtime / name).exists())
        for name in ("ready.json", "closed.json", "runs/000001/live.json", "replies/000001.reply.json"):
            self.assertTrue((self.root / name).is_file())

    def test_stop_retries_cleanup_after_closure_without_resubmitting(self):
        with patch.object(live.shutil, "rmtree", side_effect=PermissionError("locked")), \
                patch.object(live.time, "sleep"):
            failed = self.stop()
        self.assertEqual(failed.returncode, 2)
        self.assertIn("locked", failed.stderr)
        runtime = self.root / "runtime"
        self.assertTrue((runtime / "diagnostics/logs/file").is_file())
        with patch.object(live, "alive", return_value=False), patch.object(live, "reserve") as reserve:
            result = self.invoke("stop")
        self.assertEqual(result.returncode, 0, result.stderr)
        reserve.assert_not_called()
        self.assertEqual(json.loads(result.stdout)["data"]["reason"], "stop")
        self.assertEqual((runtime / "diagnostics/logs/file").read_bytes(), b"game/logs")
        self.assertFalse((runtime / "game").exists())
        self.assertFalse((runtime / "classpath").exists())

    @unittest.skipUnless(os.name == "nt", "Windows file locking")
    def test_stop_retries_temporary_windows_locks(self):
        remove = live.shutil.rmtree
        attempts = []

        def locked(path):
            attempts.append(path.name)
            if len(attempts) == 1:
                raise PermissionError("locked")
            if len(attempts) == 2:
                raise OSError(41, "Directory not empty", str(path), 145)
            remove(path)

        with patch.object(live.shutil, "rmtree", side_effect=locked), patch.object(live.time, "sleep"):
            result = self.stop()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(attempts, ["game", "game", "game", "classpath"])

    def test_keep_runtime_files_retains_game_and_classpath(self):
        result = self.stop("--keep-runtime-files")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / "runtime/game/world/file").is_file())
        self.assertTrue((self.root / "runtime/classpath/file").is_file())

    def test_mismatched_closure_prevents_cleanup(self):
        result = self.stop(session="different")
        self.assertEqual(result.returncode, 2)
        self.assertIn("Unexpected shutdown", result.stderr)
        self.assertTrue((self.root / "runtime/game/world/file").is_file())
        self.assertTrue((self.root / "runtime/classpath/file").is_file())

    def test_stop_timeout_leaves_the_running_server_files_alone(self):
        result = self.stop("--timeout-seconds", "0")
        self.assertIn("Server did not exit after stop", result.stderr)
        self.assert_log_tail(result)
        self.assertTrue((self.root / "runtime/game/world/file").is_file())
        self.assertTrue((self.root / "runtime/classpath/file").is_file())

    def test_diagnostics_copy_failure_preserves_the_originals(self):
        with patch.object(live.shutil, "copytree", side_effect=OSError("cannot copy logs")):
            result = self.stop()
        self.assertEqual(result.returncode, 2)
        self.assertIn("cannot copy logs", result.stderr)
        self.assertTrue((self.root / "runtime/game/logs/file").is_file())
        self.assertTrue((self.root / "runtime/classpath/file").is_file())

    def restart_source(self):
        with patch.object(live, "compile_outputs"):
            root, _ = self.launch("--accept-eula", "--server-task", ":examples:runServer25",
                                  "--test-classes", "test", "--mc-jvm-arg=-Xmx2G", "--compile-cmd", "compile",
                                  "--no-enhanced-redefinition", "--timeout-seconds", "42", side="SERVER")
        (root / "requests").mkdir()
        (root / "runtime/game/logs").mkdir(parents=True)
        (root / "runtime/game/logs/latest.log").write_bytes(b"old log")
        return root

    @staticmethod
    def new_server(command, **kwargs):
        root = Path(next(arg.split(".live.dir=")[1] for arg in command if ".live.dir=" in arg))
        launch = next(arg.split(".launchId=")[1] for arg in command if ".launchId=" in arg)
        live.write_json(root / "ready.json", dict(protocol=1, launchId=launch, sessionId="new", pid=5678,
                                                  side="SERVER"))
        return Mock(pid=1234, **{"poll.return_value": None})

    def test_restart_stops_then_launches_with_saved_options_and_next_sibling(self):
        root = self.restart_source()
        root.with_name(root.name + "-restart-1").mkdir()
        target = root.with_name(root.name + "-restart-2")

        def running(pid):
            if pid == 5678:
                return True
            if (root / "stop").exists():
                live.write_json(root / "closed.json", dict(protocol=1, sessionId="session", reason="stop"))
                return False
            return True

        with patch.object(live, "alive", side_effect=running), patch.object(live, "compile_outputs") as compile_cmd, \
                patch.object(subprocess, "Popen", side_effect=self.new_server) as launch:
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        reply = json.loads(result.stdout)
        self.assertEqual(reply["sessionDir"], str(target))
        self.assertEqual(reply["previousSessionDir"], str(root))
        self.assertEqual(reply["sessionId"], "new")
        self.assertTrue((root / "closed.json").is_file())
        self.assertFalse((root / "runtime/game").exists())
        self.assertEqual((root / "runtime/diagnostics/logs/latest.log").read_bytes(), b"old log")
        command = launch.call_args.args[0]
        self.assertIn(":examples:runServer25", command)
        self.assertIn("--mcJvmArgs=-Xmx2G", command)
        self.assertNotIn("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition", command)
        compile_cmd.assert_called_once_with("compile", self.root)
        state = live.read_json(target / "cli-state.json")
        self.assertEqual(state["watch"], self.watch)
        self.assertEqual(state["start"], live.read_json(root / "cli-state.json")["start"])
        self.assertEqual(state["start"]["timeout_seconds"], 42)

    def test_restart_after_crash_keeps_files_and_strict_stop_rejects_crash(self):
        root = self.restart_source()
        target = self.root / "replacement"
        live.write_json(root / "closed.json", dict(protocol=1, sessionId="session", reason="crash"))
        self.assertEqual(self.invoke("stop", root=root).returncode, 2)
        with patch.object(live, "alive", side_effect=lambda pid: pid == 5678), patch.object(live, "compile_outputs"), \
                patch.object(subprocess, "Popen", side_effect=self.new_server):
            result = self.invoke("restart", "--new-session-dir", str(target), "--keep-runtime-files",
                                 "--timeout-seconds", "60", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["sessionDir"], str(target))
        self.assertEqual(live.read_json(target / "cli-state.json")["start"]["timeout_seconds"], 60)
        self.assertFalse((root / "stop").exists())
        self.assertTrue((root / "runtime/game/logs/latest.log").exists())
        self.assertTrue((root / "runtime/diagnostics/logs/latest.log").exists())

    def test_restart_dead_pid_reruns_highest_run_without_recompiling_or_replaying_deletions(self):
        root = self.restart_source()
        params = dict(tests=["example:test"], keepOnFailure=True, startPaused=True,
                      profile=dict(warmupTicks=10, sampleTicks=20))
        for seq, verb, args in [(999999, "run", dict(tests=["older"])), (1000000, "run", params),
                                (1000001, "status", {})]:
            live.write_json(root / f"requests/{seq:06d}.claimed.json",
                            dict(protocol=1, seq=seq, sessionId="session", command=verb,
                                 args=dict(args, deleted={"mod": ["stale"]})))

        def server(command, **kwargs):
            child = self.new_server(command, **kwargs)
            target = root.with_name(root.name + "-restart-1")
            for directory in ("requests", "replies", "baseline/mod", "baseline/test"):
                (target / directory).mkdir(parents=True)
            live.write_json(target / "replies/000001.reply.json",
                            dict(protocol=1, seq=1, sessionId="new", command="run", code="OK", data=dict(exitCode=1)))
            return child

        with patch.object(live, "alive", side_effect=lambda pid: pid == 5678), \
                patch.object(subprocess, "Popen", side_effect=server), patch.object(live, "compile_outputs") as compile_cmd, \
                patch.object(subprocess, "run", return_value=Mock(returncode=1)) as verify:
            result = self.invoke("restart", "--rerun", root=root)
        self.assertEqual(result.returncode, 1, result.stderr)
        reply = json.loads(result.stdout)
        self.assertEqual(reply["command"], "run")
        self.assertEqual(reply["previousSessionDir"], str(root))
        self.assertEqual(reply["data"]["exitCode"], 1)
        target = Path(reply["sessionDir"])
        self.assertEqual(live.read_json(target / "requests/000001.request.json")["args"],
                         dict(params, deleted={"mod": [], "test": []}))
        self.assertIn("example:test", verify.call_args.args[0])
        compile_cmd.assert_called_once_with("compile", self.root)
        self.assertFalse((root / "closed.json").exists())
        self.assertFalse((root / "stop").exists())
        self.assertFalse((root / "runtime/game").exists())

    def test_rerun_recovers_a_run_published_before_a_crash(self):
        live.write_json(self.root / "requests/000001.request.json",
                        dict(protocol=1, seq=1, sessionId="session", command="run", args=dict(tests=["x"])))
        self.assertEqual(live.last_run(self.root, "session"), dict(tests=["x"]))

    def test_restart_rejects_missing_run_and_occupied_destination_before_stopping(self):
        root = self.restart_source()
        for args, message in [(("--rerun",), "No previous run"), (("--new-session-dir", str(self.root)), "fresh")]:
            result = self.invoke("restart", *args, root=root)
            self.assertEqual(result.returncode, 2)
            self.assertIn(message, result.stderr)
        self.assertFalse((root / "stop").exists())
        self.assertTrue((root / "runtime/game").exists())

    def test_restart_forces_hung_process_only_after_grace_period(self):
        root = self.restart_source()
        with patch.object(live, "alive", side_effect=[True, True, False, True]), \
                patch.object(time, "monotonic", side_effect=[0, 11, 12, 13]), \
                patch.object(live, "terminate_session") as terminate, patch.object(live, "compile_outputs"), \
                patch.object(subprocess, "Popen", side_effect=self.new_server):
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        terminate.assert_called_once_with(live.read_json(root / "cli-state.json"),
                                          live.read_json(root / "ready.json")["launchId"])
        self.assertTrue((root / "stop").is_file())
        self.assertTrue((root / "runtime/diagnostics/logs/latest.log").is_file())
        self.assertFalse((root / "runtime/game").exists())

    def test_restart_does_not_clean_or_launch_if_forced_shutdown_fails(self):
        root = self.restart_source()
        with patch.object(live, "alive", return_value=True), patch.object(live, "terminate_session") as terminate, \
                patch.object(time, "monotonic", side_effect=[0, 11, 12, 18]), patch.object(live, "start") as start:
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 2)
        self.assertIn("did not exit", result.stderr)
        terminate.assert_called_once()
        start.assert_not_called()
        self.assertTrue((root / "runtime/game/logs/latest.log").exists())

    def test_restart_refuses_mismatched_closure_before_termination_or_cleanup(self):
        root = self.restart_source()
        live.write_json(root / "closed.json", dict(protocol=1, sessionId="other", reason="crash"))
        with patch.object(live, "terminate_session") as terminate:
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 2)
        self.assertIn("Unexpected shutdown", result.stderr)
        terminate.assert_not_called()
        self.assertTrue((root / "runtime/game/logs/latest.log").exists())

    def test_restart_skips_reused_pid_without_killing_or_waiting_twice(self):
        root = self.restart_source()
        with patch.object(live, "wait_for_exit", side_effect=TimeoutError) as wait, \
                patch.object(live, "terminate_tree") as terminate, patch.object(live, "start", return_value={}), \
                patch.object(subprocess, "run", return_value=Mock(stdout=b"another process", returncode=0)):
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        terminate.assert_not_called()
        wait.assert_called_once()

    def test_termination_refuses_unreadable_identity(self):
        for result in (Mock(stdout=b"  ", returncode=0), Mock(stdout=b"unreadable", returncode=1)):
            with patch.object(subprocess, "run", return_value=result), patch.object(live, "terminate_tree") as terminate:
                with self.assertRaisesRegex(RuntimeError, "identity"):
                    live.terminate_session(dict(pid=os.getpid()), "old-launch")
                terminate.assert_not_called()

    def test_jar_inventory_and_staging_use_entry_bytes_and_ignore_signatures(self):
        jar = self.root / "mod.jar"
        with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as out:
            for name in ("pkg/", "META-INF/MANIFEST.MF", "META-INF/test.SF", "META-INF/test.RSA", "META-INF/x.dsa"):
                out.writestr(name, b"")
            out.writestr("Changed.class", b"edited")
            out.writestr("New.class", b"new")
            out.writestr("same.txt", b"unchanged")
            out.writestr("META-INF/services/example", b"service")
            out.writestr("assets/x/horizonqastructures/t.json", b"{}")
        self.watch["mod"] = [jar]
        base = self.root / "baseline/mod"
        (base / "same.txt").write_bytes(b"unchanged")
        (base / "Changed.class").write_bytes(b"before")
        (base / "Deleted.class").write_bytes(b"deleted")
        stage, deleted = self.stage()
        self.assertEqual(deleted, dict(mod=["Deleted.class"], test=[]))
        self.assertEqual(live.inventory([stage / "mod"]), {
            "Changed.class": b"edited", "New.class": b"new", "META-INF/services/example": b"service",
            "assets/x/horizonqastructures/t.json": b"{}"})
        jar.unlink()

    def test_jar_rejects_escaping_and_duplicate_entries(self):
        jar = self.root / "mod.jar"
        for name in ("../outside", "/absolute", "C:/escape", r"..\outside", "a//b", "a/./b"):
            with zipfile.ZipFile(jar, "w") as out:
                out.writestr(name, b"bad")
            with self.assertRaisesRegex(ValueError, "Invalid watched JAR entry"):
                live.inventory([jar])
        with zipfile.ZipFile(jar, "w") as out:
            out.writestr("Test.class", b"code")
        (self.root / "mod/Test.class").touch()
        with self.assertRaisesRegex(ValueError, "Duplicate watched file"):
            live.inventory([jar, self.root / "mod"])

    def shared(self, *args, first=False):
        config = ["--project-root", str(self.root), "--mod-classes", "mod", "--accept-eula",
                  "--agent-jar", str(script), "--server-task", ":runServer25"] if first else []
        return self.invoke("shared-run", "--test-classes", "test", "--tests", "x:Test", *config, *args)

    def shared_start(self, options):
        root = options.session_dir
        (root / "requests").mkdir()
        for kind in live.KINDS:
            (root / "baseline" / kind).mkdir(parents=True)
        for path in (self.root / "mod").iterdir():
            (root / "baseline/mod" / path.name).write_bytes(path.read_bytes())
        live.write_json(root / "ready.json", dict(protocol=1, sessionId=root.name, pid=os.getpid(), launchId="old"))
        live.write_json(root / "cli-state.json", dict(sessionId=root.name, pid=os.getpid(), project=options.project_root,
                        watch=dict(mod=options.mod_classes, test=options.test_classes),
                        start={k: v for k, v in vars(options).items() if k != "session_dir"}))

    def test_shared_requires_one_test_input(self):
        for flags in ([], ["--test-classes", "out", "--test-sources", "src"]):
            with self.subTest(flags=flags), self.assertRaises(SystemExit) as error:
                self.invoke("shared-run", *flags)
            self.assertEqual(error.exception.code, 2)

    def scratch(self, *args, first=False):
        (self.root / "test/Holder.java").touch()
        config = ["--project-root", str(self.root), "--mod-classes", "mod", "--accept-eula",
                  "--agent-jar", str(script)] if first else []
        return self.invoke("shared-run", "--test-sources", "test", "--tests", "x:Holder.verify", *config, *args)

    def test_scratch_compiles_before_shared_lock_and_stages_isolated_jars(self):
        outputs = []
        events = []
        sdk = self.root / "dev.jar"
        sdk.touch()

        expected_dir = self.root / "test"

        def compile_jar(command, cwd, **kwargs):
            self.assertEqual(cwd, self.root)
            self.assertNotIn("--no-daemon", command)
            self.assertIn(str(live.HOME / "scripts/live-scratch-tests.init.gradle"), command)
            self.assertIn(":examples:hqaScratchJar", command)
            self.assertIn("-PhqaScratchProject=:examples", command)
            self.assertIn(f"-PhqaScratchDir={expected_dir}", command)
            self.assertIn(f"-PhorizonQaJar={sdk}", command)
            jar = Path(next(arg.split("=", 1)[1] for arg in command if arg.startswith("-PhqaScratchOutputJar=")))
            outputs.append(jar)
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("Holder.class", str(len(outputs)))
            events.append("scratch")

        def send(args, params, reserved):
            self.assertEqual(live.inventory([reserved[1]]), {"test/Holder.class": str(len(outputs)).encode()})
            return dict(code="OK"), 0

        acquire = live.acquire_lock

        def lock(path, deadline):
            if path.name == "shared.lock":
                events.append("lock")
            return acquire(path, deadline)

        with patch.object(live, "start", side_effect=self.shared_start), patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "acquire_lock", side_effect=lock), patch.object(live, "send_one", side_effect=send), \
                patch.object(live, "compile_outputs", side_effect=lambda *a: events.append("command")), \
                patch.object(subprocess, "run", side_effect=compile_jar):
            for first in (True, False):
                launch = ["--server-task", ":examples:runServer25", "--horizon-qa-jar", str(sdk)] if first else []
                result = self.scratch("--scratch-project", ":examples", "--compile-cmd", "compile", *launch, first=first)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertTrue(outputs[-1].is_file())
        self.assertEqual(events, ["command", "scratch", "lock"] * 2)
        self.assertEqual(*outputs)
        other = self.root / "other-scratch"
        other.mkdir()
        (other / "Other.java").touch()
        expected_dir = other
        with patch.object(live, "start", side_effect=self.shared_start), patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)), \
                patch.object(subprocess, "run", side_effect=compile_jar):
            result = self.invoke("shared-run", "--test-sources", str(other), "--scratch-project", ":examples",
                                 "--tests", "x:Other.verify")
            self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(outputs[0], outputs[2])

    def test_scratch_fullpack_uses_saved_runtime_and_detects_mod_drift(self):
        runtime = self.root / "horizonqa.jar"
        sdk = self.root / "horizonqa-dev.jar"
        runtime.touch()
        sdk.touch()
        with patch.object(live, "start", side_effect=self.shared_start), patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send, \
                patch.object(live, "compile_scratch", side_effect=lambda *a: zipfile.ZipFile(a[-1], "w").close()) as compile_jar:
            result = self.scratch("--runtime-mod", str(runtime), first=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            (self.root / "mod/Changed.class").touch()
            rejected = self.scratch()
            self.assertEqual(rejected.returncode, 2)
            self.assertIn("Mod outputs differ from the running shared session baseline", rejected.stderr)
            send.assert_called_once()
            self.assertEqual(compile_jar.call_count, 2)
            for call in compile_jar.call_args_list:
                self.assertEqual(call.args[1:4], (self.root, "reobfHqaScratchJar", sdk))
                self.assertEqual(call.args[-1].name, "scratch.jar")
            self.assertEqual(compile_jar.call_args_list[0].args[-1], compile_jar.call_args_list[1].args[-1])

    def test_scratch_fullpack_task_and_failed_compile_leaves_lock_free(self):
        with patch.object(live, "compile_scratch", side_effect=subprocess.CalledProcessError(1, "gradle")) as compile_jar:
            for flags in (["--server-task", ":runFullPackServer"], ["--client", "--client-task", ":mod:runFullPack"]):
                result = self.scratch(*flags, first=True)
                self.assertEqual(result.returncode, 2)
                self.assertEqual(compile_jar.call_args.args[2], "reobfHqaScratchJar")
                self.assertFalse((self.root / "shared/shared.lock").exists())

    def test_dead_shared_session_recompiles_with_new_launch_options(self):
        old_sdk = self.root / "old-dev.jar"
        new_sdk = self.root / "new-dev.jar"
        old_sdk.touch()
        new_sdk.touch()
        with patch.object(live, "start", side_effect=self.shared_start) as start, \
                patch.object(live, "stop_for_restart"), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)), \
                patch.object(live, "compile_scratch", side_effect=lambda *a: zipfile.ZipFile(a[-1], "w").close()) as compile_jar:
            first = self.scratch("--horizon-qa-jar", str(old_sdk), first=True)
            self.assertEqual(first.returncode, 0, first.stderr)
            session_dir = Path(json.loads(first.stdout)["sessionDir"])
            (session_dir / "closed.json").touch()
            replaced = self.scratch("--horizon-qa-jar", str(new_sdk), first=True)
            self.assertEqual(replaced.returncode, 0, replaced.stderr)
        self.assertEqual(start.call_count, 2)
        self.assertEqual(compile_jar.call_args_list[0].args[3], old_sdk)
        self.assertEqual(compile_jar.call_args_list[1].args[3], new_sdk)

    def test_scratch_rejects_runtime_change_while_compiling(self):
        def change_runtime(args, project, task, sdk, output):
            with zipfile.ZipFile(output, "w") as archive:
                archive.writestr("Holder.class", b"development")
            root, state = live.current_shared(self.root / "shared")
            state["start"]["server_task"] = ":runFullPackServer"
            live.write_json(root / "cli-state.json", state)

        with patch.object(live, "start", side_effect=self.shared_start), patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send, \
                patch.object(live, "compile_scratch", side_effect=change_runtime):
            self.assertEqual(self.shared(first=True).returncode, 0)
            result = self.scratch()
            self.assertEqual(result.returncode, 2)
            self.assertIn("Shared launch changed", result.stderr)
            send.assert_called_once()

    def test_ready_bundle_can_run_during_another_callers_build(self):
        with patch.object(live, "start", side_effect=self.shared_start), patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)):
            self.assertEqual(self.shared(first=True).returncode, 0)
            with live.acquire_preparation_lock(self.root, time.monotonic() + 1):
                result = self.shared("--timeout-seconds", "1")
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_shared_run_serializes_processes_and_releases_lock_after_owner_dies(self):
        lock = self.root / "shared/shared.lock"
        program = """import runpy, sys, time
from pathlib import Path
live = runpy.run_path(sys.argv[1])
with live['acquire_lock'](Path(sys.argv[2]), time.monotonic() + 10):
    print('locked', flush=True)
    sys.stdin.readline()
"""
        with subprocess.Popen([sys.executable, "-B", "-c", program, str(script), str(lock)],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as owner:
            try:
                self.assertEqual(owner.stdout.readline().strip(), "locked")
                waiting = self.shared("--timeout-seconds", "1", first=True)
                self.assertEqual(waiting.returncode, 2)
                self.assertIn("Timed out waiting for lock", waiting.stderr)
                self.assertFalse((lock.parent / "sessions").exists())
            finally:
                owner.kill()
        with live.acquire_lock(lock, time.monotonic() + 2):
            self.assertTrue(lock.is_file())

    def test_shared_run_stages_only_the_callers_bundle_and_exports_verified_reports(self):
        def run(args, params, reserved):
            seq, stage = reserved
            self.assertEqual(params["deleted"], dict(mod=[], test=[]))
            self.assertEqual(params["profile"], dict(warmupTicks=3, sampleTicks=8))
            self.assertEqual(params["tests"], ["x:Test"])
            self.assertEqual(live.inventory([stage]), {"test/Test.class": b"test",
                                                       "test/assets/x/horizonqastructures/t.json": b"{}"})
            report = args.session_dir / "runs" / f"{seq:06d}"
            (report / "artifacts").mkdir(parents=True)
            (report / "artifacts/proof").write_bytes(b"proof")
            (report / "TEST-horizonqa.xml").write_bytes(b"report")
            return dict(code="OK", seq=seq), 0

        target = self.root / "export"
        structure = self.root / "test/assets/x/horizonqastructures/t.json"
        structure.parent.mkdir(parents=True)
        structure.write_bytes(b"{}")
        with patch.object(live, "start", side_effect=self.shared_start) as start, \
                patch.object(live, "send_one", side_effect=run), \
                patch.object(live, "compile_outputs", side_effect=lambda *a: (self.root / "test/Test.class").write_bytes(b"test")):
            result = self.shared("--compile-cmd", "compile", "--output-dir", str(target),
                                 "--profile-warmup", "3", "--profile-samples", "8", first=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(start.call_args.args[0].test_classes, [])
        self.assertIsNone(start.call_args.args[0].compile_cmd)
        self.assertEqual((target / "artifacts/proof").read_bytes(), b"proof")
        self.assertEqual((target / "TEST-horizonqa.xml").read_bytes(), b"report")

    @patch.object(live, "shared_healthy", return_value=True)
    def test_shared_rejects_baseline_edits_deletions_and_non_test_resources_before_run(self, healthy):
        mod = self.root / "mod/Mod.class"
        mod.write_bytes(b"original")
        with patch.object(live, "start", side_effect=self.shared_start), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send:
            result = self.shared(first=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            root = Path(json.loads(result.stdout)["sessionDir"])
            (root / "baseline/test/Old.class").write_bytes(b"old")
            send.reset_mock()
            for name in ("Mod.class", "Old.class", "mixins.test.json"):
                candidate = self.root / "test" / name
                candidate.write_bytes(b"changed")
                result = self.shared()
                self.assertEqual(result.returncode, 2)
                self.assertIn("Mod edits require a private session", result.stderr)
                candidate.unlink()
            (root / "baseline/test/Old.class").unlink()
            other = self.root / "other"
            other.mkdir()
            (other / "Mod.class").write_bytes(b"edited")
            self.assertEqual(self.shared("--mod-classes", str(other)).returncode, 2)
            mod.unlink()
            self.assertEqual(self.shared().returncode, 2)
            send.assert_not_called()
            self.assertFalse((self.root / "shared/recycle.flag").exists())

    def test_shared_compile_error_leaves_healthy_session_reusable(self):
        with patch.object(live, "start", side_effect=self.shared_start) as start, \
                patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send:
            self.assertEqual(self.shared(first=True).returncode, 0)
            with patch.object(live, "compile_outputs", side_effect=subprocess.CalledProcessError(1, "compile")):
                self.assertEqual(self.shared("--compile-cmd", "compile").returncode, 2)
            self.assertFalse((self.root / "shared/recycle.flag").exists())
            self.assertEqual(self.shared().returncode, 0)
            self.assertEqual(send.call_count, 2)
            start.assert_called_once()

    def test_shared_launch_conflicts_are_rejected_even_for_explicit_defaults(self):
        with patch.object(live, "start", side_effect=self.shared_start), \
                patch.object(live, "shared_healthy", return_value=True), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send:
            self.assertEqual(self.shared(first=True).returncode, 0)
            self.assertEqual(self.shared("--server-task", ":runServer25", "--mod-classes", "./mod").returncode, 0)
            for option in ("--client", "--project-root=other", "--server-task=:examples:runServer17",
                           "--client-task=:runClient25", "--window-mode=normal", "--world-save=save",
                           "--runtime-mod=mod.jar", "--gradle-prop=key=value", "--mc-jvm-arg=-Xmx4G",
                           "--horizon-qa-jar=qa.jar", "--agent-jar=other.jar", "--enhanced-redefinition",
                           "--no-enhanced-redefinition", "--mod-classes=other"):
                with self.subTest(option=option):
                    result = self.shared(option)
                    self.assertEqual(result.returncode, 2, result.stderr)
                    self.assertIn("conflicts with the shared launch", result.stderr)
            self.assertEqual(send.call_count, 2)

    def test_shared_hidden_window_matches_only_the_platform_default(self):
        saved = dict(client=True, window_mode=None)
        options = dict.fromkeys(("project_root", "client", "server_task", "client_task", "world_save", "runtime_mod",
                                 "gradle_prop", "mc_jvm_arg", "horizon_qa_jar", "agent_jar",
                                 "enhanced_redefinition", "mod_classes"))
        args = argparse.Namespace(**options, window_mode="hidden")
        with patch.object(live.os, "name", "posix"):
            live.check_shared_options(args, saved, self.root)
        with patch.object(live.os, "name", "nt"), self.assertRaisesRegex(ValueError, "conflicts with the shared launch"):
            live.check_shared_options(args, saved, self.root)

    def test_shared_resource_edit_requires_new_baseline_after_stop_or_recycle(self):
        resource = self.root / "mod/mixins.mod.json"
        resource.write_bytes(b"original")
        with patch.object(live, "start", side_effect=self.shared_start) as start, \
                patch.object(live, "stop_for_restart"), patch.object(live, "endpoint", return_value=(
                    dict(code="OK", data=dict(state="IDLE", heldCellCount=0)), 0)), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send:
            result = self.shared(first=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            for reason in ("closed", "marked"):
                root = Path(json.loads(result.stdout)["sessionDir"])
                resource.write_bytes(reason.encode())
                rejected = self.shared()
                self.assertEqual(rejected.returncode, 2)
                self.assertIn("Mod outputs differ", rejected.stderr)
                if reason == "closed":
                    (root / "closed.json").touch()
                else:
                    (self.root / "shared/recycle.flag").touch()
                result = self.shared(first=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertNotEqual(Path(json.loads(result.stdout)["sessionDir"]), root)
            self.assertEqual(start.call_count, 3)
            self.assertEqual(send.call_count, 3)

    def test_shared_run_recycles_reused_protected_pid_without_termination(self):
        with patch.object(live, "start", side_effect=self.shared_start) as start, \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)), \
                patch.object(live, "terminate_tree") as terminate:
            self.assertEqual(self.shared(first=True).returncode, 0)
            with patch.object(live, "alive", side_effect=PermissionError("access denied")), \
                    patch.object(subprocess, "run", return_value=Mock(stdout=b"", returncode=0)):
                result = self.shared()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(start.call_count, 2)
            terminate.assert_not_called()

    def test_restart_finishes_closed_session_when_reused_pid_command_is_unreadable(self):
        root = self.restart_source()
        session_id = live.read_json(root / "cli-state.json")["sessionId"]
        live.write_json(root / "closed.json", dict(protocol=1, sessionId=session_id, reason="crash"))
        with patch.object(live, "wait_for_exit", side_effect=TimeoutError), \
                patch.object(live, "alive", return_value=True), \
                patch.object(live, "terminate_tree") as terminate, \
                patch.object(live, "start", return_value={}), \
                patch.object(subprocess, "run", return_value=Mock(stdout=b"", returncode=0)):
            result = self.invoke("restart", root=root)
        self.assertEqual(result.returncode, 0, result.stderr)
        terminate.assert_not_called()

    def test_shared_run_signals_abandoned_startups_and_cleans_dead_runtimes(self):
        sessions = self.root / "shared/sessions"
        for name in ("session-1", "session-2", "session-3"):
            (sessions / name / "runtime/game").mkdir(parents=True)
        (sessions / "session-2/closed.json").touch()
        live.write_json(sessions / "session-3/ready.json", dict(pid=42))
        with patch.object(live, "start", side_effect=self.shared_start), \
                patch.object(live, "alive", return_value=False), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)):
            result = self.shared(first=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((sessions / "session-1/stop").is_file())
        self.assertFalse((sessions / "session-2/stop").exists())
        self.assertTrue((sessions / "session-3/stop").is_file())
        self.assertFalse((sessions / "session-3/runtime/game").exists())
        self.assertFalse((sessions / "session-4/stop").exists())

    def test_shared_recycles_on_doubt_and_reuses_saved_start(self):
        marker = self.root / "shared/recycle.flag"
        idle = dict(code="OK", data=dict(state="IDLE", heldCellCount=0))
        with patch.object(live, "start", side_effect=self.shared_start) as start, \
                patch.object(live, "stop_for_restart") as stop, patch.object(live, "endpoint", return_value=(idle, 0)), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send:
            self.assertEqual(self.shared(first=True).returncode, 0)
            for reply in (dict(code="OK", restartRequired=True), dict(code="REDEFINE_FAILED"),
                          dict(code="OK", warnings=[dict(code="CELL_NOT_EMPTY")]), TimeoutError("wait")):
                send.side_effect = [reply if isinstance(reply, Exception) else (reply, 0)]
                self.shared()
                self.assertTrue(marker.exists())
                send.side_effect = None
                before = start.call_count
                self.assertEqual(self.shared().returncode, 0)
                self.assertEqual(start.call_count, before + 1)
                self.assertEqual(start.call_args.args[0].server_task, ":runServer25")
                self.assertFalse(marker.exists())
            with patch.object(live, "alive", return_value=False):
                self.assertEqual(self.shared().returncode, 0)
            self.assertEqual(stop.call_count, 5)
            self.assertEqual(start.call_count, 6)
            current = live.read_json(self.root / "shared/current.json")
            (Path(current["sessionDir"]) / "closed.json").touch()
            self.assertEqual(self.shared().returncode, 0)
            self.assertEqual(start.call_count, 7)

    def test_shared_rejected_request_keeps_the_session(self):
        marker = self.root / "shared/recycle.flag"
        with patch.object(live, "start", side_effect=self.shared_start), \
                patch.object(live, "send_one", return_value=(dict(code="OK"), 0)) as send:
            self.assertEqual(self.shared(first=True).returncode, 0)
            self.assertTrue(send.call_args.args[1]["ignoreBreakpoints"])
        idle = dict(code="OK", data=dict(state="IDLE", heldCellCount=0))
        with patch.object(live, "start") as start, patch.object(live, "endpoint", return_value=(idle, 0)):
            for code in live.REJECTED:
                with self.subTest(code=code), patch.object(live, "send_one", return_value=(dict(code=code), 2)):
                    self.assertEqual(self.shared().returncode, 2)
                    self.assertFalse(marker.exists())
            start.assert_not_called()

    def test_shared_run_does_not_export_unverified_reports(self):
        target = self.root / "export"
        with patch.object(live, "start", side_effect=self.shared_start), \
                patch.object(live, "send_one", side_effect=ValueError("Report verification disagrees")):
            result = self.shared("--output-dir", str(target), first=True)
        self.assertEqual(result.returncode, 2)
        self.assertFalse(target.exists())
        self.assertTrue((self.root / "shared/recycle.flag").exists())

    def test_shared_health_rejects_busy_held_and_failed_status(self):
        for state, held in (("RUNNING", 0), ("IDLE", 1)):
            reply = dict(code="OK", data=dict(state=state, heldCellCount=held))
            with patch.object(live, "endpoint", return_value=(reply, 0)):
                self.assertFalse(live.shared_healthy(self.root, {"pid": os.getpid()}, 1))
        with patch.object(live, "endpoint", side_effect=TimeoutError), patch.object(sys, "stderr", io.StringIO()):
            self.assertFalse(live.shared_healthy(self.root, {"pid": os.getpid()}, 1))

    def test_cumulative_changes_and_revert(self):
        (self.root / "baseline/mod/A.class").write_bytes(b"first")
        current = self.root / "mod/A.class"
        current.write_bytes(b"second")
        (self.root / "test/New.class").write_bytes(b"new")
        for _ in range(2):
            stage, deleted = self.stage()
            self.assertEqual(deleted, dict(test=[], mod=[]))
            self.assertEqual((stage / "mod/A.class").read_bytes(), b"second")
            self.assertEqual((stage / "test/New.class").read_bytes(), b"new")
        current.write_bytes(b"first")
        stage, _ = self.stage()
        self.assertFalse((stage / "mod/A.class").exists())
        current.unlink()
        self.assertEqual(self.stage()[1]["mod"], ["A.class"])

    def test_whole_structure_across_roots_including_deleted_legacy_sidecar(self):
        stem = "assets/example/horizonqastructures/subdir/a.b"
        for kind, suffix in (("mod", ".json"), ("mod", ".snbt"), ("test", "_entities.nbt"),
                             ("test", "_tiles.nbt"), ("test", ".nbt")):
            for parent in (self.root, self.root / "baseline"):
                file = parent / kind / (stem + suffix)
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(b"same")
        (self.root / "test" / (stem + "_tiles.nbt")).unlink()
        stage, deleted = self.stage()
        self.assertEqual(deleted["test"], [stem + "_tiles.nbt"])
        self.assertEqual(set(live.inventory([stage / "mod"])), {stem + ".json", stem + ".snbt"})
        self.assertEqual(set(live.inventory([stage / "test"])), {stem + ".nbt", stem + "_entities.nbt"})

    def test_whole_structure_on_sidecar_edit_deletion_and_binary_addition(self):
        stem = "assets/example/horizonqastructures/subdir/a.b"
        for parent in (self.root, self.root / "baseline"):
            for kind, suffix in (("mod", ".json"), ("test", ".snbt")):
                path = parent / kind / (stem + suffix)
                path.parent.mkdir(parents=True)
                path.write_bytes(b"original")
        snbt = self.root / "test" / (stem + ".snbt")
        snbt.write_bytes(b"edited")
        stage, deleted = self.stage()
        self.assertEqual(deleted["test"], [])
        self.assertEqual((stage / "mod" / (stem + ".json")).read_bytes(), b"original")
        self.assertEqual((stage / "test" / (stem + ".snbt")).read_bytes(), b"edited")
        snbt.unlink()
        stage, deleted = self.stage()
        self.assertEqual(deleted["test"], [stem + ".snbt"])
        self.assertTrue((stage / "mod" / (stem + ".json")).is_file())
        self.assertFalse((stage / "test" / (stem + ".snbt")).exists())
        snbt.write_bytes(b"original")
        snbt.with_suffix(".nbt").write_bytes(b"binary")
        stage, deleted = self.stage()
        self.assertEqual(deleted["test"], [])
        self.assertEqual(set(live.inventory([stage / "test"])), {stem + ".snbt", stem + ".nbt"})
        self.assertEqual((stage / "test" / (stem + ".nbt")).read_bytes(), b"binary")
        self.assertTrue((stage / "mod" / (stem + ".json")).is_file())

    def test_compile_error_does_not_publish_or_reserve_request(self):
        failed = subprocess.run([sys.executable, str(script), "run", "--session-dir", str(self.root),
                                 "--compile-cmd", f'"{sys.executable}" -c "raise SystemExit(4)"'],
                                capture_output=True, text=True)
        self.assertEqual(failed.returncode, 2)
        self.assertIn("exit status 4", failed.stderr)
        self.assertFalse(any((self.root / "requests").iterdir()))
        self.assertFalse((self.root / "stage").exists())

    def test_preparation_lock_blocks_concurrent_process_until_released(self):
        project = self.root / "project"
        project.mkdir()
        ready = project / "locked"
        release = project / "release"
        holder_code = (
            "import importlib.util, pathlib, time\n"
            f"spec = importlib.util.spec_from_file_location('hqa_live', {str(script)!r})\n"
            "mod = importlib.util.module_from_spec(spec)\n"
            "spec.loader.exec_module(mod)\n"
            f"lock = mod.acquire_preparation_lock(pathlib.Path({str(project)!r}), time.monotonic() + 5)\n"
            f"pathlib.Path({str(ready)!r}).write_text('ok')\n"
            f"while not pathlib.Path({str(release)!r}).exists():\n"
            "    time.sleep(0.02)\n"
            "mod.release_preparation_lock(lock)\n"
        )
        holder = subprocess.Popen(
            [sys.executable, "-c", holder_code],
            stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
        try:
            deadline = time.monotonic() + 5
            while not ready.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertTrue(ready.exists(), holder.stderr.read() if holder.poll() is not None else "holder did not lock")
            with self.assertRaises(TimeoutError):
                live.acquire_preparation_lock(project, time.monotonic() + 0.25)
            release.write_text("go")
            holder.wait(timeout=5)
            self.assertEqual(holder.returncode, 0, holder.stderr.read())
            lock = live.acquire_preparation_lock(project, time.monotonic() + 2)
            live.release_preparation_lock(lock)
        finally:
            release.write_text("go")
            holder.wait(timeout=5)
            holder.stderr.close()

    def test_reply_for_a_different_session_cannot_establish_success(self):
        live.write_json(self.root / "replies/000001.reply.json",
                        dict(protocol=1, seq=1, command="status", code="OK", sessionId="stale"))
        result = subprocess.run([sys.executable, str(script), "status", "--session-dir", str(self.root)],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 2)
        self.assertIn("Mismatched reply envelope", result.stderr)
        request = json.loads((self.root / "requests/000001.request.json").read_text(encoding="utf-8"))
        self.assertEqual(request, dict(protocol=1, seq=1, command="status", sessionId="session", args={}))

    def test_interactive_run_act_and_finish_lifecycle_and_exit_codes(self):
        # 1. run --interactive READY pass -> exit 0
        self.reply("run", outcome="PASSED", scenario=dict(seq=1, phase="READY", verdict="PASSED", actions=[]))
        result = self.invoke("run", "--interactive", "--tests", "mod:Suite.prepared")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.request()["args"]["interactive"])

        # 2. act passing -> exit 0, act failing -> exit 1, act stale seq -> exit 2
        live.write_json(self.root / "replies/000002.reply.json",
                        dict(protocol=1, seq=2, command="act", code="OK", sessionId="session",
                             data=dict(outcome="PASSED", ticks=2, steps=[],
                                       scenario=dict(seq=1, phase="READY", verdict="PASSED", actions=[]))))
        act_pass = self.invoke("act", "--seq", "1", "--action", "scratch.OpenBus.run", "--timeout-ticks", "150")
        self.assertEqual(act_pass.returncode, 0, act_pass.stderr)
        act_req = live.read_json(self.root / "requests/000002.request.json")
        self.assertEqual(act_req["args"], dict(seq=1, action="scratch.OpenBus.run", timeoutTicks=150,
                                               deleted=dict(mod=[], test=[])))

        live.write_json(self.root / "replies/000003.reply.json",
                        dict(protocol=1, seq=3, command="act", code="OK", sessionId="session",
                             data=dict(outcome="FAILED", message="wrong count", ticks=1, steps=[],
                                       scenario=dict(seq=1, phase="READY", verdict="FAILED", actions=[]))))
        act_fail = self.invoke("act", "--seq", "1", "--action", "scratch.CheckBus.run")
        self.assertEqual(act_fail.returncode, 1, act_fail.stderr)

        live.write_json(self.root / "replies/000004.reply.json",
                        dict(protocol=1, seq=4, command="act", code="INVALID_STATE",
                             message="Scenario sequence 99 does not match", sessionId="session", data={}))
        stale = self.invoke("act", "--seq", "99", "--action", "scratch.CheckBus.run")
        self.assertEqual(stale.returncode, 2)

        # 3. finish verifies against original run 1 selectors and launch ID; repeat finish recovers lost reply
        (self.root / "requests/000001.request.json").rename(self.root / "requests/000001.claimed.json")
        for seq in (5, 6):
            live.write_json(self.root / f"replies/{seq:06d}.reply.json",
                            dict(protocol=1, seq=seq, command="finish", code="OK", sessionId="session",
                                 data=dict(exitCode=1)))
        with patch.object(subprocess, "run", return_value=Mock(returncode=1)) as verify:
            first_finish = self.invoke("finish", "--seq", "1")
            recovered_finish = self.invoke("finish", "--seq", "1")
        self.assertEqual(first_finish.returncode, 1, first_finish.stderr)
        self.assertEqual(recovered_finish.returncode, 1, recovered_finish.stderr)
        self.assertEqual(verify.call_count, 2)
        self.assertEqual(verify.call_args.args[0][-4:],
                         ["--tests", "mod:Suite.prepared", "--launch-id", "session-1"])

    def test_interactive_run_failed_preparation_exits_one_and_no_wait_act_waits_cleanly(self):
        self.reply("run", outcome="FAILED", message="prep broke",
                   scenario=dict(seq=1, phase="READY", verdict="FAILED", actions=[]))
        prep_fail = self.invoke("run", "--interactive", "--tests", "mod:Suite.prepared")
        self.assertEqual(prep_fail.returncode, 1, prep_fail.stderr)

        submitted = self.invoke("act", "--seq", "1", "--action", "scratch.Inspect.run", "--no-wait")
        self.assertEqual(submitted.returncode, 0, submitted.stderr)
        self.assertEqual(json.loads(submitted.stdout), dict(seq=2, command="act", status="submitted"))
        (self.root / "requests/000002.request.json").rename(self.root / "requests/000002.claimed.json")
        live.write_json(self.root / "replies/000002.reply.json",
                        dict(protocol=1, seq=2, command="act", code="OK", sessionId="session",
                             data=dict(outcome="PASSED", ticks=1, steps=[],
                                       scenario=dict(seq=1, phase="READY", verdict="FAILED", actions=[]))))
        waited = self.invoke("wait", "--seq", "2")
        self.assertEqual(waited.returncode, 0, waited.stderr)

    def test_interactive_compile_failure_and_invalid_args_leave_scenario_untouched(self):
        src = self.root / "scratch-src"
        src.mkdir()
        (src / "Broken.java").write_text("class Broken {", encoding="utf-8")
        with patch.object(live, "compile_scratch", side_effect=subprocess.CalledProcessError(1, "gradlew")):
            failed = self.invoke("act", "--seq", "1", "--action", "Broken.run", "--test-sources", str(src))
        self.assertEqual(failed.returncode, 2)
        self.assertFalse(any((self.root / "requests").iterdir()))
        self.assertFalse((self.root / "stage").exists())

        for bad in (["act", "--seq", "0", "--action", "a.b"],
                    ["act", "--seq", "1", "--action", "noDot"],
                    ["act", "--seq", "1", "--action", "a.b", "--timeout-ticks", "0"],
                    ["finish", "--seq", "0"],
                    ["run", "--interactive", "--profile-samples", "5", "--tests", "a:b.c"]):
            self.assertEqual(self.invoke(*bad).returncode, 2)
        self.assertFalse(any((self.root / "requests").iterdir()))

    def test_interactive_scratch_selects_fullpack_or_dev_task_and_stages_with_watched_outputs(self):
        src = self.root / "scratch-src"
        src.mkdir()
        (src / "Step1.java").write_text("public class Step1 {}", encoding="utf-8")
        (self.root / "mod/ModChanged.class").write_bytes(b"edited-mod")
        seen_tasks = []

        def fake_compile(args, project, task, sdk, output):
            seen_tasks.append((task, sdk))
            with zipfile.ZipFile(output, "w") as jar:
                jar.writestr("scratch/Step1.class", b"new-action")

        # Dev session -> hqaScratchJar
        live.write_json(self.root / "cli-state.json",
                        dict(sessionId="session", pid=os.getpid(), side="CLIENT", project=str(self.root),
                             watch=self.watch, compile="./gradlew classes",
                             start=dict(client=True, client_task=":runClient25", server_task=":runServer25",
                                        runtime_mod=[], horizon_qa_jar=None)))
        with patch.object(live, "compile_scratch", side_effect=fake_compile):
            res = self.invoke("act", "--seq", "1", "--action", "scratch.Step1.run",
                              "--test-sources", str(src), "--no-wait")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(seen_tasks[-1][0], "hqaScratchJar")
        # Both watched mod edit AND scratch action class are staged so JVM detects mod edits!
        self.assertEqual((self.root / "stage/000001/mod/ModChanged.class").read_bytes(), b"edited-mod")
        self.assertEqual((self.root / "stage/000001/test/scratch/Step1.class").read_bytes(), b"new-action")

        # FullPack session -> reobfHqaScratchJar with sibling -dev.jar SDK
        libs = self.root / "libs"
        libs.mkdir()
        (libs / "horizonqa.jar").write_bytes(b"prod")
        (libs / "horizonqa-dev.jar").write_bytes(b"dev")
        live.write_json(self.root / "cli-state.json",
                        dict(sessionId="session", pid=os.getpid(), side="CLIENT", project=str(self.root),
                             watch=self.watch, compile="./gradlew reobfJar",
                             start=dict(client=True, client_task=":runFullPack", server_task=":runFullPackServer",
                                        runtime_mod=[str(libs / "horizonqa.jar")], horizon_qa_jar=None)))
        with patch.object(live, "compile_scratch", side_effect=fake_compile):
            res_fp = self.invoke("act", "--seq", "1", "--action", "scratch.Step1.run",
                                 "--test-sources", str(src), "--no-wait")
        self.assertEqual(res_fp.returncode, 0, res_fp.stderr)
        self.assertEqual(seen_tasks[-1], ("reobfHqaScratchJar", (libs / "horizonqa-dev.jar").resolve()))

    def test_interactive_rejected_for_multiplayer_and_shared_run_and_rerun_refuses_scratch(self):
        # Multiplayer rejects --interactive, act, finish
        live.write_json(self.root / "cli-state.json",
                        dict(sessionId="session", pid=os.getpid(), side="SERVER", project=str(self.root),
                             watch=self.watch, compile=None, players=["Alice", "Bob"]))
        for cmd in (["run", "--interactive", "--tests", "a:b.c"],
                    ["act", "--seq", "1", "--action", "a.b"],
                    ["finish", "--seq", "1"]):
            self.assertEqual(self.invoke(*cmd).returncode, 2)

        # shared-run does not accept --interactive
        with self.assertRaises(SystemExit) as exit_info:
            self.invoke("shared-run", "--interactive", "--test-classes", str(self.root / "test"),
                        "--mod-classes", str(self.root / "mod"))
        self.assertEqual(exit_info.exception.code, 2)

        # last_run preserves interactive=True, refuses scratchSources=True
        live.write_json(self.root / "requests/000001.claimed.json",
                        dict(protocol=1, seq=1, sessionId="session", command="run",
                             args=dict(tests=["mod:Suite.prep"], interactive=True)))
        self.assertEqual(live.last_run(self.root, "session"),
                         dict(tests=["mod:Suite.prep"], interactive=True))
        live.write_json(self.root / "requests/000002.claimed.json",
                        dict(protocol=1, seq=2, sessionId="session", command="run",
                             args=dict(tests=["mod:Suite.prep"], interactive=True, scratchSources=True)))
        with self.assertRaises(ValueError):
            live.last_run(self.root, "session")

    def test_timeout_error_includes_wait_seq_guidance(self):
        result = self.invoke("status", "--timeout-seconds", "0")
        self.assertEqual(result.returncode, 2)
        self.assertIn("wait --seq 1", result.stderr)


if __name__ == "__main__":
    unittest.main()
