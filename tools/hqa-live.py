#!/usr/bin/env python3
"""Control persistent Horizon-QA server, client and multiplayer sessions (Python 3.9+)."""

import argparse
from collections import deque
from contextlib import nullcontext
from decimal import Decimal
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time
import uuid
import zipfile


TOOLS = Path(__file__).resolve().parent
HOME = TOOLS.parent
KINDS = ("mod", "test")
STRUCTURE = re.compile(r"(assets/[^/]+/horizonqastructures/.+?)(?:_tiles\.nbt|_entities\.nbt|\.json|\.snbt|\.nbt)")


def write_json(path, value):
    tmp = path.with_name(f"{path.name}.{uuid.uuid4().hex}.tmp")
    try:
        tmp.write_text(json.dumps(value), encoding="utf-8")
        for attempt in range(6):
            try:
                os.replace(tmp, path)
                return
            except PermissionError:
                if attempt == 5:
                    raise
                time.sleep(0.005 * 2**attempt)
    finally:
        tmp.unlink(missing_ok=True)


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def print_log_tail(root):
    log = root / "runtime/gradle.log"
    try:
        with log.open(encoding="utf-8", errors="replace") as stream:
            tail = deque(stream, maxlen=30)
    except OSError:
        return
    if tail:
        print(f"Last {len(tail)} lines of {log}:", file=sys.stderr)
        sys.stderr.writelines(tail)


def alive(pid):
    if os.name == "nt":
        import ctypes
        from ctypes import wintypes

        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.restype = wintypes.HANDLE
        handle = kernel.OpenProcess(0x00100000, False, pid)  # SYNCHRONIZE
        if not handle:
            error = ctypes.get_last_error()
            if error == 87:  # ERROR_INVALID_PARAMETER: no process with this PID
                return False
            raise ctypes.WinError(error)
        try:
            result = kernel.WaitForSingleObject(wintypes.HANDLE(handle), 0)
            if result == -1:  # WAIT_FAILED
                raise ctypes.WinError(ctypes.get_last_error())
            return result == 258  # WAIT_TIMEOUT
        finally:
            kernel.CloseHandle(wintypes.HANDLE(handle))
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    return True


def acquire_preparation_lock(project, deadline):
    return acquire_lock(project / ".gradle" / "horizonqa-client-preparation.lock", deadline)


def acquire_lock(lock_path, deadline):
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    stream = lock_path.open("a+b")
    try:
        while True:
            if try_lock_file(stream):
                return stream
            if time.monotonic() >= deadline:
                raise TimeoutError(f"Timed out waiting for lock: {lock_path}")
            time.sleep(0.1)
    except BaseException:
        stream.close()
        raise


def try_lock_file(stream):
    if os.name == "nt":
        import ctypes
        from ctypes import wintypes
        import msvcrt

        class OVERLAPPED(ctypes.Structure):
            _fields_ = [("Internal", ctypes.c_void_p), ("InternalHigh", ctypes.c_void_p),
                        ("Offset", wintypes.DWORD), ("OffsetHigh", wintypes.DWORD), ("hEvent", wintypes.HANDLE)]

        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.LockFileEx.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.DWORD,
                                      wintypes.DWORD, wintypes.DWORD, ctypes.POINTER(OVERLAPPED)]
        kernel.LockFileEx.restype = wintypes.BOOL
        handle = msvcrt.get_osfhandle(stream.fileno())
        overlapped = OVERLAPPED()
        if kernel.LockFileEx(handle, 0x00000003, 0, 1, 0, ctypes.byref(overlapped)):
            return True
        error = ctypes.get_last_error()
        if error == 33:  # ERROR_LOCK_VIOLATION
            return False
        raise ctypes.WinError(error)
    import fcntl
    try:
        fcntl.lockf(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except BlockingIOError:
        return False


def release_preparation_lock(stream):
    if stream is None:
        return None
    try:
        if os.name != "nt":
            import fcntl
            fcntl.lockf(stream.fileno(), fcntl.LOCK_UN)
    finally:
        stream.close()
    return None


def wait_for(path, deadline, check):
    while not path.is_file():
        try:
            check()
        except RuntimeError:
            # The JVM can publish the final reply and close between the two file checks.
            if path.is_file():
                break
            raise
        if time.monotonic() >= deadline:
            raise TimeoutError(f"Timed out waiting for {path}")
        time.sleep(0.05)
    return read_json(path)


def compile_outputs(command, project):
    if command:
        subprocess.run(command, cwd=project, shell=True, stdout=sys.stderr, check=True)


def check_save_entries(directory, names):
    # Reject redirected files and directories, including Windows junctions.
    for name in names:
        path = Path(directory) / name
        if path.resolve() != path or not (path.is_dir() or path.is_file()):
            raise ValueError(f"Refusing to copy linked or special save entry: {path}")
    return []


def terminate_tree(pid):
    if os.name == "nt":
        result = subprocess.run(["taskkill", "/F", "/T", "/PID", str(pid)], stdout=subprocess.DEVNULL, timeout=5)
        if result.returncode and alive(pid):
            result.check_returncode()
    else:
        try:
            os.killpg(pid, signal.SIGTERM)
            time.sleep(0.5)
            os.killpg(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


def stop_failed_start(root, child):
    try:
        (root / "stop").touch()
    except OSError as error:
        print(f"Cannot request startup shutdown: {error}", file=sys.stderr)
    if child.poll() is not None:
        return
    try:
        child.wait(timeout=2)
    except subprocess.TimeoutExpired:
        if child.poll() is None:
            terminate_tree(child.pid)
            child.wait(timeout=5)


def prepare_start(args):
    root = args.session_dir.resolve()
    project = Path(args.project_root).resolve()
    if args.runtime_mod and args.horizon_qa_jar:
        raise ValueError("--runtime-mod cannot be combined with --horizon-qa-jar")
    mods = [(project / path).resolve() for path in args.runtime_mod]
    for jar in mods:
        if not jar.is_file() or jar.suffix != ".jar" or jar.name.endswith("-dev.jar"):
            raise ValueError(f"Expected --runtime-mod to point to a production JAR: {jar}")
    for prop in args.gradle_prop:
        key, sep, _ = prop.partition("=")
        if not sep or not key or any(c.isspace() for c in key) or key.startswith("horizonQa"):
            raise ValueError(f"Expected --gradle-prop KEY=VALUE with a non-reserved key: {prop}")
    if args.players is not None:
        names = [name.strip() for name in args.players.split(",")]
        if (args.client or len(names) < 2 or any(not re.fullmatch(r"[a-zA-Z0-9_]{1,16}", name) for name in names)
                or len(set(name.lower() for name in names)) != len(names)):
            raise ValueError("--players requires at least two distinct Minecraft usernames and excludes --client")
        args.players = ",".join(names)
    if args.window_mode and not (args.client or args.players):
        raise ValueError("--window-mode requires --client")
    save = None
    if args.world_save is not None:
        if not args.client:
            raise ValueError("--world-save requires --client")
        save = (project / args.world_save).resolve()
        if not (save / "level.dat").is_file() or (save / "level.dat").is_symlink():
            raise ValueError(f"--world-save must contain level.dat: {save}")
        if root.is_relative_to(save):
            raise ValueError("The session directory must be outside the source save")
    if not args.client and not args.accept_eula:
        raise ValueError("Confirm the Minecraft EULA with --accept-eula to start the server")
    if args.timeout_seconds <= 0:
        raise ValueError("Timeout must be positive")
    if root.exists() and any(root.iterdir()):
        raise ValueError(f"Use a fresh session directory: {root}")
    watch = {kind: [str((project / path).resolve()) for path in getattr(args, kind + "_classes")]
             for kind in KINDS}
    if any(root.is_relative_to(Path(path)) for paths in watch.values() for path in paths):
        raise ValueError("The session directory must be outside watched outputs")
    agent = Path(args.agent_jar) if args.agent_jar else None
    if agent is None:
        directory = HOME / "live-agent/build/libs" if (HOME / "live-agent").is_dir() else HOME / "agent"
        agent = directory / "horizonqa-live-agent.jar"
    if not agent.is_file():
        raise ValueError(f"Missing agent {agent}. Build :live-agent:jar or pass --agent-jar")
    root.mkdir(parents=True, exist_ok=True)
    return argparse.Namespace(session_dir=root, project_root=str(project), client=args.client,
                              server_task=args.server_task or ":runServer17",
                              client_task=args.client_task or ":runClient17", accept_eula=args.accept_eula,
                              window_mode=args.window_mode, players=args.players,
                              world_save=str(save) if save else None, mod_classes=watch["mod"], test_classes=watch["test"],
                              compile_cmd=args.compile_cmd, agent_jar=str(agent.resolve()),
                              horizon_qa_jar=str(Path(args.horizon_qa_jar).resolve()) if args.horizon_qa_jar else None,
                              runtime_mod=list(map(str, mods)), gradle_prop=args.gradle_prop,
                              enhanced_redefinition=args.enhanced_redefinition, mc_jvm_arg=args.mc_jvm_arg,
                              timeout_seconds=args.timeout_seconds)


def gradle_wrapper(project):
    return str(project / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def launch(args, root, player, watch):
    project = Path(args.project_root)
    client = args.client or player is not None
    launch_id = str(uuid.uuid4())
    runtime = root / "runtime"
    runtime.mkdir(parents=True)
    if args.world_save is not None:
        shutil.copytree(args.world_save, runtime / "scratch" / f"world-{launch_id}", ignore=check_save_entries)
    manifest = runtime / "watch.json"
    write_json(manifest, watch)
    # The isolation task copies the baseline from its final post-compile snapshot before JavaExec.
    role = "Client" if client else "Server"
    task = args.client_task if client else args.server_task
    command = [gradle_wrapper(project), "--no-daemon", "--no-problems-report",
               "--init-script", str(HOME / "scripts/client-test-isolation.init.gradle"),
               f"-PhorizonQa{role}Task={task}", f"-PhorizonQa{role}ReportDir={runtime}",
               f"-PhorizonQaLiveOutputs={manifest}"]
    if not client:
        command.append("-PhorizonQaAcceptEula=true")
    if args.horizon_qa_jar:
        command.append(f"-PhorizonQaJar={args.horizon_qa_jar}")
    if args.runtime_mod:
        mods_file = runtime / "runtime-mods.json"
        write_json(mods_file, args.runtime_mod)
        command.append(f"-PhorizonQaRuntimeModsFile={mods_file}")
    command.extend(f"-P{prop}" for prop in args.gradle_prop)
    command.append(task)
    if client:
        command.extend(["--mcArgs=--width", "--mcArgs=1280", "--mcArgs=--height", "--mcArgs=720",
                        f"--mcJvmArgs=-Dhorizonqa.client={'true' if args.client else 'false'}", "--mcJvmArgs=-Dhorizonqa.world=normal",
                        "--mcJvmArgs=-Dhorizonqa.turbo=1"])
        if args.window_mode:
            command.append(f"--mcJvmArgs=-Dhorizonqa.client.window={args.window_mode}")
        if args.world_save is not None:
            command.append("--mcJvmArgs=-Dhorizonqa.client.worldCopy=true")
    if args.players:
        command.extend([f"--mcJvmArgs=-Dhorizonqa.multiplayer.dir={args.session_dir / 'multiplayer'}",
                        f"--mcJvmArgs=-Dhorizonqa.multiplayer.players={args.players}"])
        if player:
            command.extend([f"--username={player}", f"--mcJvmArgs=-Dhorizonqa.multiplayer.client={player}"])
        else:
            command.extend(["--mcJvmArgs=-Dhorizonqa.turbo=1", "--mcJvmArgs=-Dhorizonqa.world=void"])
    command.extend(["--mcJvmArgs=-Dhorizonqa.mode=ci",
                    "--mcJvmArgs=-Dhorizonqa.autoRun=false", "--mcJvmArgs=-Dhorizonqa.stopServer=false",
                    f"--mcJvmArgs=-Dhorizonqa.live.dir={root}", f"--mcJvmArgs=-Dhorizonqa.launchId={launch_id}",
                    f"--mcJvmArgs=-javaagent:{args.agent_jar}={root / 'baseline'}"])
    extra_jvm_args = args.mc_jvm_arg
    enhanced = args.enhanced_redefinition
    if enhanced is None:
        props = dict(prop.split("=", 1) for prop in args.gradle_prop)
        enhanced = ((task.endswith(("17", "21", "25")) or props.get("fullPackJbr") in ("17", "21", "25"))
                    and "-XX:-AllowEnhancedClassRedefinition" not in extra_jvm_args)
    if enhanced and "-XX:+AllowEnhancedClassRedefinition" not in extra_jvm_args:
        command.append("--mcJvmArgs=-XX:+AllowEnhancedClassRedefinition")
    for jvm_arg in extra_jvm_args:
        command.append(f"--mcJvmArgs={jvm_arg}")
    log = runtime / "gradle.log"
    flags = subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    with log.open("wb") as output:
        child = subprocess.Popen(command, cwd=project, stdin=subprocess.DEVNULL, stdout=output,
                                 stderr=subprocess.STDOUT, start_new_session=os.name != "nt", creationflags=flags)

    return child, launch_id, role.upper()


def participant_dirs(root, players):
    return {name: root / "clients" / name for name in players}


def start(args):
    root = args.session_dir
    project = Path(args.project_root)
    watch = {kind: getattr(args, kind + "_classes") for kind in KINDS}
    players = args.players.split(",") if args.players else []
    clients = participant_dirs(root, players)
    for player in players:
        (root / "multiplayer" / f"player-{player}").mkdir(parents=True)
    deadline = time.monotonic() + args.timeout_seconds
    children = {}
    prep_lock = acquire_preparation_lock(project, deadline)

    def check_launch():
        nonlocal prep_lock
        if not players and prep_lock is not None and (root / "runtime/client-classpath-ready").is_file():
            prep_lock = release_preparation_lock(prep_lock)
        for directory, (child, _, _) in children.items():
            if (directory / "closed.json").exists():
                raise RuntimeError(f"Startup failed: {read_json(directory / 'closed.json')}")
            if child.poll() is not None:
                raise RuntimeError(f"Gradle exited with {child.returncode} before readiness. See {directory / 'runtime/gradle.log'}")
        for marker in (root / "multiplayer").glob("player-*/disconnected"):
            raise RuntimeError(f"{marker.parent.name} disconnected: {read_json(marker)}")

    try:
        compile_outputs(args.compile_cmd, project)
        for player, directory in [(None, root), *clients.items()]:
            children[directory] = launch(args, directory, player, watch)
            # Each Gradle task must freeze its classpath before the next task can rebuild it.
            if players:
                while not (directory / "runtime/client-classpath-ready").is_file():
                    check_launch()
                    if time.monotonic() >= deadline:
                        raise TimeoutError(f"Timed out preparing {directory}")
                    time.sleep(0.05)
        if players:
            prep_lock = release_preparation_lock(prep_lock)
            baseline = baseline_hashes(root)
            for name, directory in clients.items():
                if baseline_hashes(directory) != baseline:
                    raise RuntimeError(f"{name} and the server started from different watched outputs")
        ready = {}
        for directory, (child, launch_id, side) in children.items():
            info = wait_for(directory / "ready.json", deadline, check_launch)
            check_launch()
            if (info["protocol"] != 1 or info["launchId"] != launch_id
                    or info["side"] != side or not alive(info["pid"])):
                raise RuntimeError(f"Invalid or stale ready.json. See {directory / 'runtime/gradle.log'}")
            ready[directory] = info
            state = dict(project=str(project), watch=watch, compile=args.compile_cmd, gradlePid=child.pid,
                         pid=info["pid"], side=side, sessionId=info["sessionId"])
            if directory == root:
                state["start"] = {key: value for key, value in vars(args).items() if key != "session_dir"}
                state["players"] = players
            write_json(directory / "cli-state.json", state)
        if clients:
            ready[root]["clients"] = {name: ready[path] for name, path in clients.items()}
        return ready[root]
    except (Exception, KeyboardInterrupt):
        if players:
            try:
                (root / "multiplayer/stop").touch()
            except OSError as error:
                print(f"Cannot signal multiplayer shutdown: {error}", file=sys.stderr)
        for directory, (child, _, _) in children.items():
            try:
                stop_failed_start(directory, child)
            except (OSError, subprocess.SubprocessError) as error:
                print(f"Cannot terminate Gradle process tree: {error}", file=sys.stderr)
        raise
    finally:
        release_preparation_lock(prep_lock)


def inventory(paths):
    files = {}

    def add(name, data):
        if name in files:
            raise ValueError(f"Duplicate watched file: {name}")
        files[name] = data

    for source in paths:
        root = Path(source)
        if root.is_dir():
            for path in root.rglob("*"):
                if path.is_file():
                    add(path.relative_to(root).as_posix(), path.read_bytes())
        elif root.is_file() and root.suffix == ".jar":
            with zipfile.ZipFile(root) as jar:
                for entry in jar.infolist():
                    name = entry.orig_filename
                    # Match HorizonQaRuntime.copyBaseline for top-level JAR signature files.
                    if entry.is_dir() or re.fullmatch(r"META-INF/(MANIFEST\.MF|[^/]*\.(SF|DSA|RSA))", name, re.I | re.ASCII):
                        continue
                    if "\\" in name or ":" in name or any(part in ("", ".", "..") for part in name.split("/")):
                        raise ValueError(f"Invalid watched JAR entry: {name}")
                    add(name, jar.read(entry))
        else:
            raise ValueError(f"Expected a watched output directory or JAR: {root}")
    return files


def baseline_hashes(root):
    return {name: hashlib.sha256(data).digest()
            for name, data in inventory([root / "baseline"]).items()}


def structure_stem(path):
    match = STRUCTURE.fullmatch(path)
    return match.group(1) if match else None


def stage_changes(root, watch, stage, extra_test_paths=None):
    deleted = {}
    current = {}
    changes = set()
    stems = set()
    for kind in KINDS:
        (stage / kind).mkdir()
        baseline = inventory([root / "baseline" / kind])
        sources = [*watch[kind], *(extra_test_paths or [])] if kind == "test" else watch[kind]
        current[kind] = files = inventory(sources)
        deleted[kind] = sorted(baseline.keys() - files.keys())
        for name in baseline.keys() | files.keys():
            if baseline.get(name) == files.get(name):
                continue
            changes.add((kind, name))
            stem = structure_stem(name)
            if stem:
                stems.add(stem)
    for kind, files in current.items():
        for name, data in files.items():
            if (kind, name) in changes or structure_stem(name) in stems:
                stage_file(stage / kind, name, data)
    return deleted


def stage_file(directory, name, data):
    target = directory / name
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("xb") as stream:
        stream.write(data)


def reserve(root):
    # Directory creation reserves a unique sequence even with concurrent run and status clients.
    stages = root / "stage"
    stages.mkdir(exist_ok=True)
    seq = 1 + max((int(path.name.split(".")[0]) for directory in (stages, root / "requests")
                   for path in directory.iterdir() if path.name.split(".")[0].isdigit()), default=0)
    while True:
        stage = stages / f"{seq:06d}"
        try:
            stage.mkdir()
            return seq, stage
        except FileExistsError:
            seq += 1


def cleanup_runtime(root, keep_runtime_files):
    runtime = root / "runtime"
    if not runtime.is_dir():
        return
    game = runtime / "game"
    classpath = runtime / "classpath"
    diagnostics = runtime / "diagnostics"
    for path in (runtime, game, classpath, diagnostics):
        if path.resolve() != path:
            raise ValueError(f"Refusing to clean redirected runtime path: {path}")
    diagnostics.mkdir(parents=True, exist_ok=True)
    log = runtime / "gradle.log"
    if log.is_file():
        shutil.copy2(log, diagnostics / log.name)
    for name in ("logs", "crash-reports", "screenshots"):
        source = game / name
        if source.is_dir():
            shutil.copytree(source, diagnostics / name, symlinks=True, dirs_exist_ok=True)
    if not keep_runtime_files:
        for path in (game, classpath):
            if path.is_dir():
                for attempt in range(6):
                    try:
                        shutil.rmtree(path)
                        break
                    except OSError:
                        if os.name != "nt" or attempt == 5:
                            raise
                        time.sleep(0.05 * 2**attempt)


def last_run(root, session):
    requests = root / "requests"
    sequences = {int(match[1]) for path in requests.iterdir()
                 if (match := re.fullmatch(r"([0-9]{6,19})\.(?:claimed|request)\.json", path.name))
                 and match[1] == f"{int(match[1]):06d}"}
    for seq in sorted(sequences, reverse=True):
        # The mailbox can rename a pending request while we are reading the directory.
        claimed = requests / f"{seq:06d}.claimed.json"
        pending = requests / f"{seq:06d}.request.json"
        try:
            request = read_json(claimed if claimed.exists() else pending)
        except FileNotFoundError:
            request = read_json(claimed)
        except json.JSONDecodeError:
            continue
        if not isinstance(request, dict) or request.get("command") != "run":
            continue
        if request["protocol"] != 1 or request["sessionId"] != session or request["seq"] != seq:
            raise ValueError(f"Mismatched run request {seq}")
        params = request["args"]
        if not isinstance(params, dict) or not isinstance(params.get("tests", []), list):
            raise ValueError(f"Invalid run arguments for sequence {seq}")
        if params.get("scratchSources"):
            raise ValueError(f"Cannot --rerun run {seq} because it used --test-sources")
        result = {key: params[key] for key in ("keepOnFailure", "startPaused", "profile", "interactive") if key in params}
        result["tests"] = params.get("tests", [])
        return result
    raise ValueError(f"No previous run request in {requests}")


def terminate_session(state, launch_id):
    pid = state["pid"]
    if type(pid) is not int or pid <= 1:
        raise ValueError("Invalid live JVM PID")
    # A stale session can outlive its PID. Never force a different process to exit.
    if os.name == "nt":
        query = ["powershell.exe", "-NoProfile", "-Command",
                 f'(Get-CimInstance Win32_Process -Filter "ProcessId={pid}").CommandLine']
    else:
        query = ["ps", "-ww", "-p", str(pid), "-o", "args="]
    result = subprocess.run(query, stdout=subprocess.PIPE, timeout=5)
    command = result.stdout.strip()
    launch_arg = f"-Dhorizonqa.launchId={launch_id}".encode()
    if not result.returncode and command and not any(arg.strip(b'"') == launch_arg for arg in command.split()):
        return False
    try:
        if not alive(pid):
            return False
    except PermissionError:
        return False
    if result.returncode or not command:
        raise RuntimeError(f"Cannot verify live JVM identity for PID {pid}")
    if os.name == "nt":
        terminate_tree(pid)
    else:
        group = os.getpgid(pid)
        if group not in (pid, state["gradlePid"]):
            raise RuntimeError(f"Cannot verify live process group {group}")
        terminate_tree(group)
    return True


def stop_for_restart(root, state, timeout, keep_runtime_files):
    if state.get("players"):
        stop_participants(root, participant_dirs(root, state["players"]), timeout, keep_runtime_files, restart=True)
    ready = read_json(root / "ready.json")
    if ready["protocol"] != 1 or ready["sessionId"] != state["sessionId"] or ready["pid"] != state["pid"]:
        raise ValueError("Mismatched ready.json")
    closed = root / "closed.json"
    if closed.is_file():
        validate_closure(state, read_json(closed))
    else:
        try:
            running = alive(state["pid"])
        except PermissionError:
            # The stop marker belongs to this session even if its PID has been reused.
            running = True
        if running:
            (root / "stop").touch()
    try:
        wait_for_exit(state, time.monotonic() + min(timeout, 10))
    except (TimeoutError, PermissionError):
        try:
            if terminate_session(state, ready["launchId"]):
                wait_for_exit(state, time.monotonic() + 5)
        except RuntimeError:
            if not closed.is_file():
                raise
    if closed.is_file():
        validate_closure(state, read_json(closed))
    cleanup_runtime(root, keep_runtime_files)


def restart_directory(root):
    base = re.sub(r"-restart-[0-9]+$", "", root.name)
    number = 1
    while True:
        target = root.with_name(f"{base}-restart-{number}")
        try:
            target.mkdir()
            return target
        except FileExistsError:
            number += 1


def restart(args):
    root = args.session_dir.resolve()
    state = read_json(root / "cli-state.json")
    if "start" not in state:
        raise ValueError("This session has no saved start configuration. Launch a new session with start.")
    params = last_run(root, state["sessionId"]) if args.rerun else None
    target = args.new_session_dir or restart_directory(root)
    if target.resolve().is_relative_to(root):
        raise ValueError("Use a fresh session directory outside the old session")
    options = argparse.Namespace(session_dir=target, **state["start"])
    if args.timeout_seconds is not None:
        options.timeout_seconds = args.timeout_seconds
    options = prepare_start(options)
    stop_for_restart(root, state, options.timeout_seconds, args.keep_runtime_files)
    args.session_dir = options.session_dir
    ready = start(options)
    if args.rerun:
        print(f"Rerunning in {options.session_dir}", file=sys.stderr)
        run = argparse.Namespace(command="run", session_dir=options.session_dir, timeout_seconds=options.timeout_seconds,
                                 no_compile=True, no_wait=False, interactive=bool(params.get("interactive")),
                                 test_sources=None, scratch_project=":", compile_cmd=None)
        reply, code = send(run, params)
    else:
        reply, code = ready, 0
    return dict(reply, sessionDir=str(options.session_dir), previousSessionDir=str(root)), code


# These requests fail before a test starts and leave the JVM healthy
REJECTED = ("INVALID_REQUEST", "NO_TESTS_MATCHED", "DISCOVERY_FAILED")


def needs_recycle(reply):
    return (reply["code"] not in ("OK", *REJECTED) or reply.get("restartRequired")
            or any(warning["code"] == "CELL_NOT_EMPTY" for warning in reply.get("warnings", [])))


def shared_healthy(root, state, timeout):
    try:
        if (root / "closed.json").exists() or not alive(state["pid"]):
            return False
        reply, code = endpoint(root, "status", min(timeout, 5), {})
        return (not code and reply["code"] == "OK" and not needs_recycle(reply) and reply["data"]["state"] == "IDLE"
                and reply["data"]["heldCellCount"] == 0)
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        print(f"Recycling unresponsive session {root}: {error}", file=sys.stderr)
        return False


def check_shared_bundle(root, watch, bundle, mod_paths):
    # A caller supplies an overlay, never a replacement for either launch output.
    error = "Mod edits require a private session; shared sessions accept test classes only"
    for name in bundle:
        if name.endswith(".class"):
            # ClassPlanner derives binary names by replacing path separators with dots.
            if "." in name[:-6] or any((root / "baseline" / kind / name).exists() for kind in KINDS):
                raise ValueError(f"{error}: {name}")
        elif not structure_stem(name):
            raise ValueError(f"{error}: {name}")
    for kind in KINDS:
        paths = mod_paths if kind == "mod" and mod_paths else watch[kind]
        baseline = inventory([root / "baseline" / kind])
        if any(not Path(path).exists() for path in paths) or inventory(paths) != baseline:
            if kind == "mod":
                raise ValueError("Mod outputs differ from the running shared session baseline. "
                                 "Use a private session for mod edits or restart the shared session")
            raise ValueError(f"{error}: {kind} outputs differ from the launch baseline")


def check_shared_options(args, saved, project):
    for key in ("project_root", "client", "server_task", "client_task", "window_mode", "world_save", "runtime_mod",
                "gradle_prop", "mc_jvm_arg", "horizon_qa_jar", "agent_jar", "enhanced_redefinition", "mod_classes"):
        value = getattr(args, key)
        if value is None or value == [] or (key == "client" and not value):
            continue
        expected = saved[key]
        if key in ("mod_classes", "runtime_mod"):
            value = [str((project / path).resolve()) for path in value]
        elif key == "world_save":
            value = str((project / value).resolve())
        elif key in ("project_root", "agent_jar", "horizon_qa_jar"):
            value = str(value.resolve())
        elif key == "window_mode" and saved["client"] and expected is None and os.name != "nt":
            expected = "hidden"
        if value != expected:
            raise ValueError(f"--{key.replace('_', '-')} conflicts with the shared launch configuration. "
                             "Use a separate --shared-dir for different launch options")


def stop_abandoned_sessions(sessions, current):
    for path in sessions.glob("session-*"):
        if (path == current or not path.name[8:].isdigit() or not path.is_dir()
                or path.resolve() != path or (path / "closed.json").exists()):
            continue
        (path / "stop").touch()
        ready = path / "ready.json"
        if ready.is_file():
            try:
                if not alive(read_json(ready)["pid"]):
                    cleanup_runtime(path, False)
            except OSError as error:
                print(f"Cannot clean abandoned session {path}: {error}", file=sys.stderr)


def current_shared(shared):
    pointer = shared / "current.json"
    if pointer.exists():
        root = Path(read_json(pointer)["sessionDir"]).resolve()
        if root.parent != shared / "sessions" or not re.fullmatch(r"session-[0-9]+", root.name):
            raise ValueError("Invalid shared session directory")
        if root.exists():
            return root, read_json(root / "cli-state.json")
    return None, None


def shared_compilation(args, state):
    project_root = getattr(args, "project_root", None)
    project = (project_root or (Path(state["project"]) if state else Path.cwd())).resolve()
    if not getattr(args, "test_sources", None):
        return project, None, None
    launch = state.get("start") if state else vars(args)
    if launch is None:
        launch = {}
    task = launch.get("client_task" if launch.get("client") else "server_task") or ""
    mods = launch.get("runtime_mod") or []
    fullpack = bool(mods) or task.split(":")[-1].startswith("runFullPack")
    sdk = launch.get("horizon_qa_jar")
    for path in mods:
        jar = (project / path).resolve()
        dev = jar.with_name(jar.stem + "-dev.jar")
        if (jar.stem == "horizonqa" or jar.stem.startswith("horizonqa-")) and dev.is_file():
            sdk = dev
            break
    return project, "reobfHqaScratchJar" if fullpack else "hqaScratchJar", Path(sdk).resolve() if sdk else None


def build_scratch_jar(args, project, task, sdk):
    sources = (project / args.test_sources).resolve()
    key = hashlib.sha256(os.path.normcase(str(sources)).encode()).hexdigest()[:16]
    output = project / "build/horizonqa-scratch" / key / "scratch.jar"
    output.parent.mkdir(parents=True, exist_ok=True)
    compile_scratch(args, project, task, sdk, output)
    return output


def compile_scratch(args, project, task, sdk, output):
    sources = (project / args.test_sources).resolve()
    if not sources.is_dir() or not any(sources.rglob("*.java")):
        raise ValueError(f"Expected --test-sources to contain Java sources: {sources}")
    target = args.scratch_project
    if not re.fullmatch(r":|(?::[\w.-]+)+", target):
        raise ValueError("Expected --scratch-project to be a Gradle project path such as :examples")
    command = [gradle_wrapper(project), "--init-script", str(HOME / "scripts/live-scratch-tests.init.gradle"),
               f"-PhqaScratchDir={sources}", f"-PhqaScratchOutputJar={output}", f"-PhqaScratchProject={target}",
               f"{target.rstrip(':')}:{task}"]
    if sdk:
        command.append(f"-PhorizonQaJar={sdk}")
    elif task == "reobfHqaScratchJar":
        print("Warning: no matching -dev.jar beside the FullPack Horizon-QA runtime mod; "
              "compiling scratch tests against the project's HQA dependency", file=sys.stderr)
    subprocess.run(command, cwd=project, stdout=sys.stderr, check=True)


def shared_session(args, shared, marker, compilation, bundle):
    sessions = shared / "sessions"
    pointer = shared / "current.json"
    root, state = current_shared(shared)
    stop_abandoned_sessions(sessions, root)
    project = compilation[0]
    mod_paths = [project / path for path in args.mod_classes or []]
    reuse = root and not marker.exists() and shared_healthy(root, state, args.timeout_seconds)
    use_saved_launch = reuse or (root and not mod_paths)
    if compilation != shared_compilation(args, state if use_saved_launch else None):
        raise ValueError("Shared launch changed during compilation. "
                         "Retry, or stop the current session before changing launch options")
    if use_saved_launch:
        check_shared_options(args, state["start"], project)
        check_shared_bundle(root, state["watch"], bundle, mod_paths)
    if reuse:
        return root

    number = 1 + max((int(path.name[8:]) for path in sessions.glob("session-*")
                      if path.name[8:].isdigit()), default=0)
    target = sessions / f"session-{number}"
    # A test bundle must never be part of the launch baseline or saved restart configuration.
    options = argparse.Namespace(**(vars(args) if mod_paths else state["start"]))
    if mod_paths:
        options.project_root = project
    options.test_classes = []
    options.compile_cmd = None
    options.session_dir = target
    options.timeout_seconds = args.timeout_seconds
    options = prepare_start(options)
    if root:
        stop_for_restart(root, state, args.timeout_seconds, False)
    args.session_dir = target
    start(options)
    try:
        write_json(pointer, {"sessionDir": str(target)})
    except OSError:
        stop_for_restart(target, read_json(target / "cli-state.json"), args.timeout_seconds, False)
        raise
    marker.unlink(missing_ok=True)
    check_shared_bundle(target, read_json(target / "cli-state.json")["watch"], bundle, mod_paths)
    return target


def shared_run(args):
    shared = args.shared_dir.resolve()
    timeout = args.timeout_seconds
    if timeout <= 0:
        raise ValueError("Timeout must be positive")
    params = command_args(args)
    root, state = current_shared(shared)
    if state and args.mod_classes:
        try:
            dead = (root / "closed.json").exists() or not alive(state["pid"])
        except PermissionError:
            dead = True
        if dead or (shared / "recycle.flag").exists():
            state = None
    if not state and not args.mod_classes:
        raise ValueError("The first shared-run requires --mod-classes")
    compilation = shared_compilation(args, state)
    project, task, sdk = compilation
    if state and not args.mod_classes:
        check_shared_options(args, state["start"], project)
    paths = [project / path for path in args.test_classes]
    # Serialize builds of the same checkout without blocking callers with ready bundles
    building = args.compile_cmd or task
    with acquire_preparation_lock(project, time.monotonic() + timeout) if building else nullcontext():
        compile_outputs(args.compile_cmd, project)
        if task:
            paths = [build_scratch_jar(args, project, task, sdk)]
        bundle = inventory(paths)

    with acquire_lock(shared / "shared.lock", time.monotonic() + timeout):
        if args.output_dir:
            if args.output_dir.resolve().is_relative_to(shared / "sessions"):
                raise ValueError("--output-dir must be outside shared session directories")
            if args.output_dir.exists() and any(args.output_dir.iterdir()):
                raise ValueError("Use an empty --output-dir for the verified run")
        marker = shared / "recycle.flag"
        root = shared_session(args, shared, marker, compilation, bundle)
        # Leave the marker in place if the caller dies or verification fails mid-request.
        marker.touch()
        seq, stage = reserve(root)
        for kind in KINDS:
            (stage / kind).mkdir()
        for name, data in bundle.items():
            stage_file(stage / "test", name, data)
        params["deleted"] = {kind: [] for kind in KINDS}
        # Nobody can resume a breakpoint while this caller holds the lock and waits for its result
        params["ignoreBreakpoints"] = True
        run = argparse.Namespace(command="run", session_dir=root, timeout_seconds=timeout, no_wait=False)
        reply, code = send_one(run, params, (seq, stage))
        if args.output_dir and reply["code"] == "OK" and code in (0, 1):
            shutil.copytree(root / "runs" / f"{seq:06d}", args.output_dir.resolve(), dirs_exist_ok=True,
                            ignore=check_save_entries)
        if not needs_recycle(reply) and (code != 2 or reply["code"] in REJECTED):
            marker.unlink()
        return dict(reply, sessionDir=str(root)), code


def command_args(args):
    if args.command == "command":
        return {"command": args.server_command}
    if args.command == "status":
        return {key: True for key in ("gc", "threads") if getattr(args, key)}
    if args.command in ("run", "shared-run"):
        if not 0 <= args.profile_warmup <= 120000:
            raise ValueError("--profile-warmup must be in 0..120000")
        if args.profile_samples is not None and not 1 <= args.profile_samples <= 12000:
            raise ValueError("--profile-samples must be in 1..12000")
        if getattr(args, "interactive", False) and args.profile_samples is not None:
            raise ValueError("--interactive cannot be combined with profiling")
        tests = [token.strip() for group in args.tests for token in group.split(",")]
        if "" in tests:
            raise ValueError("Empty test selector")
        params = dict(tests=tests, keepOnFailure=args.keep_on_failure, startPaused=args.start_paused)
        if getattr(args, "interactive", False):
            params["interactive"] = True
        if args.profile_samples is not None:
            params["profile"] = dict(warmupTicks=args.profile_warmup, sampleTicks=args.profile_samples)
        return params
    if args.command == "act":
        if args.seq < 1:
            raise ValueError("Expected a positive --seq")
        action = args.action.strip()
        dot = action.rfind(".")
        if dot <= 0 or dot >= len(action) - 1 or any(ch.isspace() for ch in action):
            raise ValueError("Expected --action as package.Class.method")
        if args.timeout_ticks is not None and args.timeout_ticks < 1:
            raise ValueError("--timeout-ticks must be positive")
        params = dict(seq=args.seq, action=action)
        if args.timeout_ticks is not None:
            params["timeoutTicks"] = args.timeout_ticks
        return params
    if args.command == "finish":
        if args.seq < 1:
            raise ValueError("Expected a positive --seq")
        return dict(seq=args.seq)
    if args.command not in ("step", "inspect"):
        return {}
    inspect = {}
    if args.test_id is not None:
        inspect["testId"] = args.test_id
    if args.box is not None:
        coords = [int(value) for value in args.box.split(",")]
        if len(coords) != 6:
            raise ValueError("Expected six box coordinates")
        inspect["box"] = coords
    if args.max_blocks is not None:
        inspect["maxBlocks"] = args.max_blocks
    if args.command == "step":
        if not 1 <= args.ticks <= 12000:
            raise ValueError("Expected 1..12000 ticks")
        params = dict(ticks=args.ticks)
        if inspect:
            params["inspect"] = inspect
        if args.client_diff:
            params["clientDiff"] = True
        return params
    if args.gui:
        inspect["gui"] = True
    if args.include is not None:
        inspect["include"] = [section.strip() for section in args.include.split(",")]
    if args.label is not None:
        inspect["label"] = args.label
    return inspect


def validate_closure(state, summary, *, require_stop=False):
    if (summary["protocol"] != 1 or summary["sessionId"] != state["sessionId"]
            or (require_stop and summary["reason"] != "stop")):
        raise RuntimeError(f"Unexpected shutdown: {summary}")


def finish_stop(args, root, state, summary, deadline):
    validate_closure(state, summary, require_stop=True)
    wait_for_exit(state, deadline)
    cleanup_runtime(root, args.keep_runtime_files)


def wait_for_exit(state, deadline):
    while alive(state["pid"]):
        if time.monotonic() >= deadline:
            raise TimeoutError(f"{state['side'].title()} did not exit after stop")
        time.sleep(0.05)


def endpoint(directory, command, timeout, params, reserved=None):
    args = argparse.Namespace(session_dir=directory, command=command, timeout_seconds=timeout, no_wait=True)
    return send_one(args, params, reserved)


def coordinate_reload(root, clients, timeout, params, stages):
    transaction = {"transaction": str(uuid.uuid4())}
    endpoints = [root, *clients.values()]
    phase = "prepare"
    complete = False
    try:
        for directory in endpoints:
            reply, code = endpoint(directory, phase, timeout, dict(transaction, deleted=params["deleted"]),
                                   stages[directory])
            if code:
                return dict(reply, endpoint=str(directory)), 2
        phase = "apply"
        # A lost apply acknowledgement also leaves the JVM versions uncertain.
        marker = root / "restart-required.json"
        write_json(marker, transaction)
        for directory in endpoints:
            reply, code = endpoint(directory, phase, timeout, transaction)
            if code:
                return dict(reply, endpoint=str(directory), restartRequired=True), 2
        marker.unlink()
        complete = True
        return transaction, 0
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        return dict(command=phase, code="INTERNAL_ERROR", message=str(error),
                    restartRequired=phase == "apply"), 2
    finally:
        if not complete:
            for directory in endpoints:
                try:
                    endpoint(directory, "abortPrepare", min(timeout, 5), transaction)
                except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
                    print(f"Could not discard prepared reload at {directory}: {error}", file=sys.stderr)


def multiplayer_run(args, root, state, clients, params):
    timeout = args.timeout_seconds
    lock = acquire_preparation_lock(Path(state["project"]), time.monotonic() + timeout)
    try:
        if (root / "restart-required.json").exists():
            return dict(command="run", code="INVALID_STATE", restartRequired=True,
                        message="Incomplete multiplayer apply. Restart the session."), 2
        if not args.no_compile:
            compile_outputs(args.compile_cmd if args.compile_cmd is not None else state["compile"], state["project"])
        stages = {directory: reserve(directory) for directory in (root, *clients.values())}
        stage = stages[root][1]
        params["deleted"] = stage_changes(root, state["watch"], stage)
        for directory in clients.values():
            shutil.copytree(stage, stages[directory][1], dirs_exist_ok=True)
        transaction, code = coordinate_reload(root, clients, timeout, params, stages)
        if code:
            return transaction, code
        submitted, code = endpoint(root, "run", timeout, dict(params, **transaction), reserve(root))
    finally:
        release_preparation_lock(lock)
    if code or args.no_wait:
        return submitted, code
    wait = argparse.Namespace(command="wait", session_dir=root, timeout_seconds=timeout, seq=submitted["seq"])
    return send_one(wait)


def send(args, params=None):
    root = args.session_dir.resolve()
    state = read_json(root / "cli-state.json")
    clients = participant_dirs(root, state.get("players", []))
    if clients and args.command in ("act", "finish"):
        raise ValueError(f"{args.command} is not supported in multiplayer sessions")
    if clients and args.command == "run":
        if getattr(args, "interactive", False) or (params and params.get("interactive")):
            raise ValueError("--interactive is not supported in multiplayer sessions")
        if getattr(args, "test_sources", None):
            raise ValueError("--test-sources is not supported in multiplayer sessions")
        return multiplayer_run(args, root, state, clients, params if params is not None else command_args(args))
    if clients and args.command == "stop":
        try:
            reply, code = send_one(args, params)
        except (OSError, ValueError, KeyError, RuntimeError) as error:
            try:
                stop_participants(root, clients, args.timeout_seconds, args.keep_runtime_files)
            except RuntimeError as client_error:
                raise RuntimeError(f"{error}. {client_error}") from error
            raise
        stop_participants(root, clients, args.timeout_seconds, args.keep_runtime_files)
        return reply, code
    reply, code = send_one(args, params)
    if clients and args.command == "status":
        reply["data"]["clients"] = {}
        for name, directory in clients.items():
            status, failed = endpoint(directory, "status", args.timeout_seconds, command_args(args))
            reply["data"]["clients"][name] = status["data"]
            if failed or status["data"].get("state") == "DISCONNECTED":
                code = 2
        if (root / "restart-required.json").exists():
            reply["restartRequired"] = True
    return reply, code


def stop_participants(root, clients, timeout, keep_runtime_files, *, restart=False):
    errors = []
    for directory in [root / "multiplayer", *clients.values()]:
        if directory.is_dir():
            try:
                (directory / "stop").touch()
            except OSError as error:
                errors.append(str(error))
    deadline = time.monotonic() + timeout
    for name, directory in clients.items():
        try:
            client = read_json(directory / "cli-state.json")
            if restart:
                stop_for_restart(directory, client, timeout, keep_runtime_files)
            else:
                wait_for_exit(client, deadline)
                validate_closure(client, read_json(directory / "closed.json"), require_stop=True)
                cleanup_runtime(directory, keep_runtime_files)
        except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError) as error:
            errors.append(f"{name}: {error}")
    if errors:
        raise RuntimeError("Multiplayer shutdown failed: " + "; ".join(errors))


def original_run_tests(root, session, run_seq):
    requests = root / "requests"
    claimed = requests / f"{run_seq:06d}.claimed.json"
    pending = requests / f"{run_seq:06d}.request.json"
    original = read_json(claimed if claimed.exists() else pending)
    if (not isinstance(original, dict) or original.get("protocol") != 1
            or original.get("sessionId") != session or original.get("seq") != run_seq
            or original.get("command") != "run"):
        raise ValueError(f"Mismatched original run request {run_seq}")
    tests = original.get("args", {}).get("tests", [])
    if not isinstance(tests, list):
        raise ValueError(f"Invalid original run selectors for sequence {run_seq}")
    return tests


def verify_run_reports(root, session, run_seq, reply, tests=None):
    if tests is None:
        tests = original_run_tests(root, session, run_seq)
    directory = root / "runs" / f"{run_seq:06d}"
    verified = subprocess.run([sys.executable, str(TOOLS / "verify-client-reports.py"), str(directory),
                               "--tests", ",".join(tests), "--launch-id", f"{session}-{run_seq}"],
                              stdout=sys.stderr)
    code = reply["data"]["exitCode"]
    if verified.returncode != code or code not in (0, 1, 2):
        raise ValueError("Report verification disagrees with the live run")
    return code


def interactive_outcome_code(reply):
    data = reply["data"]
    outcome = data.get("outcome")
    if outcome is None and isinstance(data.get("scenario"), dict):
        outcome = data["scenario"].get("verdict")
    if outcome in ("PASSED", "SKIPPED"):
        return 0
    if outcome in ("FAILED", "TIMED_OUT"):
        return 1
    return 2


def send_one(args, params=None, reserved=None):
    root = args.session_dir.resolve()
    state = read_json(root / "cli-state.json")
    closed = root / "closed.json"
    session = state["sessionId"]
    if args.command == "stop" and closed.is_file():
        summary = read_json(closed)
        finish_stop(args, root, state, summary, time.monotonic() + args.timeout_seconds)
        return dict(protocol=1, seq=None, sessionId=session, command="stop", code="OK",
                    message=None, restartRequired=False, warnings=[], data=summary), 0

    def check_runtime():
        if closed.is_file():
            raise RuntimeError(f"Live session closed: {read_json(closed)}")
        if not alive(state["pid"]):
            raise RuntimeError(f"{state['side'].title()} process {state['pid']} exited")

    if args.command == "wait":
        if args.seq < 1:
            raise ValueError("Expected a positive sequence")
        seq = args.seq
    else:
        check_runtime()
        if params is None:
            params = command_args(args)
        if reserved is not None:
            seq, stage = reserved
        elif args.command in ("run", "act"):
            prep_lock = acquire_preparation_lock(Path(state["project"]), time.monotonic() + args.timeout_seconds)
            try:
                if not args.no_compile:
                    if args.command == "run":
                        compile_outputs(
                            args.compile_cmd if args.compile_cmd is not None else state["compile"],
                            state["project"])
                    elif args.compile_cmd is not None:
                        compile_outputs(args.compile_cmd, state["project"])
                    elif not getattr(args, "test_sources", None):
                        compile_outputs(state["compile"], state["project"])
                extra_test_paths = []
                if getattr(args, "test_sources", None):
                    project, task, sdk = shared_compilation(args, state)
                    extra_test_paths = [build_scratch_jar(args, project, task, sdk)]
                    if args.command == "run":
                        params["scratchSources"] = True
                seq, stage = reserve(root)
                params["deleted"] = stage_changes(root, state["watch"], stage, extra_test_paths)
            finally:
                release_preparation_lock(prep_lock)
        else:
            seq, stage = reserve(root)
        check_runtime()
        request = dict(protocol=1, seq=seq, sessionId=session, command=args.command)
        write_json(root / "requests" / f"{seq:06d}.request.json", dict(request, args=params))
        if args.command in ("run", "act") and args.no_wait:
            return dict(seq=seq, command=args.command, status="submitted"), 0
    deadline = time.monotonic() + args.timeout_seconds
    try:
        reply = wait_for(root / "replies" / f"{seq:06d}.reply.json", deadline, check_runtime)
    except TimeoutError as error:
        raise TimeoutError(f"{error} (use 'wait --seq {seq}' instead of resubmitting)") from error
    if args.command == "wait":
        claimed = root / "requests" / f"{seq:06d}.claimed.json"
        pending = root / "requests" / f"{seq:06d}.request.json"
        original = read_json(claimed if claimed.exists() else pending)
        request = dict(protocol=1, seq=seq, sessionId=session, command=original["command"])
        if any(original[key] != value for key, value in request.items()):
            raise ValueError("Mismatched claimed request")
        params = original["args"]
    if any(reply[key] != value for key, value in request.items()):
        raise ValueError("Mismatched reply envelope")
    if reply["code"] != "OK":
        return reply, 2
    if request["command"] == "run":
        if "exitCode" in reply["data"]:
            return reply, verify_run_reports(root, session, seq, reply, params["tests"])
        if "scenario" in reply["data"]:
            return reply, interactive_outcome_code(reply)
        raise ValueError("Run reply is missing exitCode and scenario")
    if request["command"] == "act":
        if "exitCode" in reply["data"]:
            return reply, verify_run_reports(root, session, params["seq"], reply)
        return reply, interactive_outcome_code(reply)
    if request["command"] == "finish":
        return reply, verify_run_reports(root, session, params["seq"], reply)
    if args.command == "stop":
        summary = wait_for(closed, deadline, check_runtime)
        finish_stop(args, root, state, summary, deadline)
        reply["data"] = summary
    return reply, 0


PROFILE_METRICS = ("minMs", "meanMs", "p50Ms", "p95Ms", "p99Ms", "effectiveTps", "allocatedBytesPerTick",
                   "gcCountDelta", "gcTimeMsDelta", "heapDeltaBytes")
PROFILE_ENVIRONMENT = ("javaVersion", "turboMultiplier", "requestedWarmupTicks", "requestedSampleTicks",
                       "classesRedefined")
PROFILE_FLAGS = ("interrupted", "truncated")


def load_profile(path):
    profile = read_json(path)
    if not isinstance(profile, dict):
        raise ValueError(f"{path}: expected a profile object")
    for key in (*PROFILE_METRICS, *PROFILE_ENVIRONMENT, *PROFILE_FLAGS, "actualWarmupTicks", "actualSampleTicks", "name"):
        if key not in profile:
            raise ValueError(f"{path}: missing {key}")
        value = profile[key]
        if key == "allocatedBytesPerTick" and value is None:
            continue
        if key in PROFILE_FLAGS:
            valid = isinstance(value, bool)
        elif key in ("javaVersion", "name"):
            valid = isinstance(value, str) and value.strip()
        elif key.endswith("Ms") or key in ("effectiveTps", "allocatedBytesPerTick"):
            valid = type(value) in (int, float) and math.isfinite(value) and value >= 0
        else:
            valid = type(value) is int and (value >= 0 or key == "heapDeltaBytes")
        if not valid:
            raise ValueError(f"{path}: invalid {key}")
    if (profile["requestedSampleTicks"] < 1 or profile["actualSampleTicks"] > profile["requestedSampleTicks"]
            or profile["actualWarmupTicks"] > profile["requestedWarmupTicks"]):
        raise ValueError(f"{path}: invalid tick counts")
    return profile


def compare(args):
    baseline, candidate = load_profile(args.baseline), load_profile(args.candidate)
    if args.max_alloc_regression_pct is not None and (baseline["truncated"] or candidate["truncated"]):
        raise ValueError("--max-alloc-regression-pct cannot compare truncated profiles")
    warnings = [f"{key} differs: {baseline[key]} -> {candidate[key]}" for key in PROFILE_ENVIRONMENT
                if baseline[key] != candidate[key]]
    for label, profile in (("baseline", baseline), ("candidate", candidate)):
        warnings.extend(f"{label} is {key}" for key in PROFILE_FLAGS if profile[key])
    metrics = {}
    for key in PROFILE_METRICS:
        before, after = baseline[key], candidate[key]
        if before is None or after is None:
            continue
        # Subtract the decimal values as written before converting the result to a JSON number.
        delta = Decimal(str(after)) - Decimal(str(before))
        pct = float(100 * delta / Decimal(str(before))) if before > 0 else None
        change = int(delta) if isinstance(before, int) and isinstance(after, int) else float(delta)
        metrics[key] = dict(baseline=before, candidate=after, delta=change, pctChange=pct)
    violations = []
    for key, limit in (("meanMs", args.max_mean_regression_pct), ("p95Ms", args.max_p95_regression_pct),
                       ("allocatedBytesPerTick", args.max_alloc_regression_pct)):
        if limit is None:
            continue
        if not math.isfinite(limit) or limit < 0:
            raise ValueError(f"{key}: expected a finite, non-negative regression budget")
        if not baseline["actualSampleTicks"] or not candidate["actualSampleTicks"] or key not in metrics:
            raise ValueError(f"{key}: budget requires samples and measurements in both profiles")
        metric = metrics[key]
        # With a zero baseline any positive increase exceeds a finite percentage budget.
        pct = metric["pctChange"]
        if (metric["delta"] > 0 if pct is None else pct > limit):
            violations.append(dict(metric=key, pctChange=pct, maxRegressionPct=limit))
    output = json.dumps(dict(metrics=metrics, warnings=warnings, budgetViolations=violations,
                             regression=bool(violations)), allow_nan=False)
    for warning in warnings:
        print(f"warning: {warning}", file=sys.stderr)
    print(output)
    return 1 if violations else 0


def run_summary(directory, session):
    seq = int(directory.name)
    reply = read_json(directory / "live.json")
    if reply["sessionId"] != session or reply["seq"] != seq:
        raise ValueError(f"{directory}: mismatched run identifiers")
    data = reply["data"]
    if reply["code"] != "OK" or not data:
        return dict(seq=seq, code=reply["code"], message=reply.get("message"),
                    restartRequired=reply.get("restartRequired", False), exitCode=2, status=None,
                    tests=[test["id"] for test in data.get("tests", [])], counts=data.get("counts", {}),
                    wallTimeSeconds=None, applied=data.get("applied", {}), held=data.get("held"),
                    profileMeanMs=None, profileP95Ms=None, failures=run_failures(data.get("tests", [])))
    result = read_json(directory / "horizonqa-result.json")
    if result["launchId"] != f"{session}-{seq}":
        raise ValueError(f"{directory}: mismatched run identifiers")
    tests = data["tests"]
    profile_path = directory / "profile.json"
    profile = read_json(profile_path) if profile_path.is_file() else None
    return dict(seq=seq, tests=[test["id"] for test in tests], exitCode=data["exitCode"], status=result["status"],
                counts=data["counts"], wallTimeSeconds=result["wallTimeSeconds"], applied=data["applied"],
                held=data["held"], profileMeanMs=profile["meanMs"] if profile is not None else None,
                profileP95Ms=profile["p95Ms"] if profile is not None else None, failures=run_failures(tests))


def run_failures(tests):
    return [dict(id=test["id"], status=test["status"], message=test["message"])
            for test in tests if test["status"] in ("FAILED", "TIMED_OUT", "ERROR")]


def history(args):
    root = args.session_dir
    session = read_json(root / "cli-state.json")["sessionId"]
    if not isinstance(session, str) or not session.strip():
        raise ValueError(f"{root}: invalid session id")
    # The server creates the directory before running and publishes live.json on completion.
    directories = [path for path in (root / "runs").iterdir()
                   if path.name.isdecimal() and (path / "live.json").is_file()]
    runs = [run_summary(path, session) for path in sorted(directories, key=lambda path: int(path.name))]
    print(json.dumps(dict(sessionId=session, runs=runs), allow_nan=False))
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    comparison = commands.add_parser("compare", help="Compare two tick profile artifacts offline")
    comparison.add_argument("baseline", type=Path)
    comparison.add_argument("candidate", type=Path)
    for metric in ("mean", "p95", "alloc"):
        comparison.add_argument(f"--max-{metric}-regression-pct", type=float, metavar="PCT")
    experiments = commands.add_parser("history", help="Summarize completed runs in a live or stopped session")
    experiments.add_argument("--session-dir", type=Path, required=True)
    for name in ("start", "restart", "run", "act", "finish", "shared-run", "status", "stop", "wait", "pause", "resume",
                 "step", "inspect", "release", "command", "handoff", "reclaim"):
        command = commands.add_parser(name)
        shared = name == "shared-run"
        command.add_argument("--shared-dir" if shared else "--session-dir", type=Path, required=True)
        timeout = {"start": 180, "shared-run": 180, "restart": None, "step": 660}.get(name, 120)
        command.add_argument("--timeout-seconds", type=int, default=timeout)
        if name in ("start", "run", "act", "shared-run"):
            command.add_argument("--compile-cmd")
        if shared:
            command.add_argument("--output-dir", type=Path)
            command.set_defaults(players=None, keep_on_failure=False, start_paused=False)
        if name == "start" or shared:
            command.add_argument("--project-root", type=Path, default=None if shared else Path.cwd())
            command.add_argument("--server-task")
            if not shared:
                command.add_argument("--players", help="Launch a dedicated server and these comma-separated clients")
            command.add_argument("--client", action="store_true", help="Launch an integrated client")
            command.add_argument("--client-task")
            command.add_argument("--window-mode", choices=("hidden", "normal"),
                                 help="SDL client window mode (default: behind other windows on Windows, hidden elsewhere)")
            command.add_argument("--world-save", type=Path, help="Copy a closed save into the integrated client")
            command.add_argument("--accept-eula", action="store_true")
            command.add_argument("--mod-classes", type=Path, action="append", required=not shared)
            inputs = command.add_mutually_exclusive_group(required=True) if shared else command
            inputs.add_argument("--test-classes", type=Path, action="append", default=[])
            if shared:
                inputs.add_argument("--test-sources", type=Path, help="Compile a scratch test directory for this run")
                command.add_argument("--scratch-project", default=":", help="Gradle project for scratch tests (default: :)")
            command.add_argument("--agent-jar", type=Path)
            command.add_argument("--horizon-qa-jar", type=Path)
            command.add_argument("--runtime-mod", type=Path, action="append", default=[], metavar="JAR")
            command.add_argument("--gradle-prop", action="append", default=[], metavar="KEY=VALUE")
            command.add_argument("--mc-jvm-arg", action="append", default=[], metavar="ARG",
                                 help="Forward an additional JVM flag to Minecraft via --mcJvmArgs (use --mc-jvm-arg=-Flag)")
            redef = command.add_mutually_exclusive_group()
            redef.add_argument("--enhanced-redefinition", dest="enhanced_redefinition", action="store_true", default=None,
                               help="Pass -XX:+AllowEnhancedClassRedefinition (auto-enabled for JBR tasks and fullPackJbr=17/21/25)")
            redef.add_argument("--no-enhanced-redefinition", dest="enhanced_redefinition", action="store_false",
                               help="Disable automatic -XX:+AllowEnhancedClassRedefinition")
        if name == "run" or shared:
            command.add_argument("--tests", action="append", default=[])
            command.add_argument("--profile-warmup", type=int, default=0, metavar="N")
            command.add_argument("--profile-samples", type=int, metavar="N")
        if name == "run":
            command.add_argument("--interactive", action="store_true",
                                 help="Keep one selected case open after preparation for act and finish")
            command.add_argument("--no-compile", action="store_true")
            command.add_argument("--keep-on-failure", action="store_true")
            command.add_argument("--start-paused", action="store_true")
            command.add_argument("--no-wait", action="store_true", help="Print the sequence for a later wait")
            command.add_argument("--test-sources", type=Path, help="Compile a scratch test directory for this run")
            command.add_argument("--scratch-project", default=":", help="Gradle project for scratch tests (default: :)")
        if name == "act":
            command.add_argument("--seq", type=int, required=True, help="Sequence number of the open interactive run")
            command.add_argument("--action", required=True, help="Public static action method as package.Class.method")
            command.add_argument("--timeout-ticks", type=int, help="Tick budget for this action")
            command.add_argument("--test-sources", type=Path, help="Compile a scratch test directory for this action")
            command.add_argument("--scratch-project", default=":", help="Gradle project for scratch tests (default: :)")
            command.add_argument("--no-compile", action="store_true")
            command.add_argument("--no-wait", action="store_true", help="Print the sequence for a later wait")
        if name == "finish":
            command.add_argument("--seq", type=int, required=True, help="Sequence number of the interactive run")
        if name == "wait":
            command.add_argument("--seq", type=int, required=True)
        if name in ("step", "inspect"):
            prefix = "--inspect-" if name == "step" else "--"
            target = command.add_mutually_exclusive_group()
            target.add_argument(prefix + "test-id", dest="test_id")
            target.add_argument(prefix + "box", dest="box", metavar="MINX,MINY,MINZ,MAXX,MAXY,MAXZ")
            command.add_argument("--max-blocks", type=int)
            if name == "step":
                command.add_argument("--ticks", required=True, type=int)
                command.add_argument("--client-diff", action="store_true", help="Compare the stepped area with the integrated client")
            else:
                command.add_argument("--gui", action="store_true", help="Read the integrated client's current screen")
                command.add_argument("--label")
                command.add_argument("--include")
        if name == "status":
            command.add_argument("--threads", action="store_true", help="Include JVM deadlocks and thread stacks")
            command.add_argument("--gc", action="store_true", help="Request JVM garbage collection before sampling memory")
        if name == "command":
            command.add_argument("server_command", help="One quoted server command, with or without a leading slash")
        if name == "restart":
            command.add_argument("--new-session-dir", type=Path)
            command.add_argument("--rerun", action="store_true", help="Repeat the most recent run after startup")
        if name in ("stop", "restart"):
            command.add_argument("--keep-runtime-files", action="store_true", help="Keep the game and classpath directories")
    args = parser.parse_args()
    try:
        if args.command == "compare":
            return compare(args)
        if args.command == "history":
            return history(args)
        if args.command == "start":
            reply, code = start(prepare_start(args)), 0
        elif args.command == "shared-run":
            reply, code = shared_run(args)
        elif args.command == "restart":
            reply, code = restart(args)
        else:
            reply, code = send(args)
        print(json.dumps(reply))
        return code
    except (OSError, ValueError, KeyError, TypeError, RuntimeError, OverflowError,
            zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"hqa-live: {error}", file=sys.stderr)
        if hasattr(args, "session_dir") and isinstance(error, (RuntimeError, TimeoutError)):
            print_log_tail(args.session_dir)
        return 2


if __name__ == "__main__":
    sys.exit(main())
