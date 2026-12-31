# /// script
# requires-python = ">=3.11"
# dependencies = ["mcp==2.4.1", "pytest>=8"]
# ///
"""Offline tests, no phone and no network needed: uv run tests/test_bridge.py"""
import asyncio
import json
import os
import re
import select
import signal
import socket
import stat
import subprocess
import sys
import threading
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent
sys.path[:0] = [str(ROOT / "scripts"), str(ROOT / "tests")]
import phone_bridge as B
from fake_phone import CODE, TOKEN, FakePhone, make_cert

BRIDGE = str(ROOT / "scripts/phone_bridge.py")
MCP_SH = str(ROOT / "scripts/mcp.sh")
MUSE_SH = str(ROOT / "scripts/muse.sh")
INIT = {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}


@pytest.fixture(scope="session")
def certs(tmp_path_factory):
    folder = tmp_path_factory.mktemp("certs")
    return make_cert(folder, "phone"), make_cert(folder, "other")


@pytest.fixture
def start(certs):
    """Starts fake phones."""
    phones = []

    def start(cert=0, **settings):
        phones.append(FakePhone(certs[cert], **settings))
        threading.Thread(target=phones[-1].serve_forever, args=(0.05,), daemon=True).start()
        return phones[-1]
    yield start
    for p in phones:
        p.shutdown()
        p.server_close()


@pytest.fixture
def phone(start):
    return start()


@pytest.fixture(autouse=True)
def sandbox(tmp_path, monkeypatch):
    """Keep every test away from the real config, lock, Claude Code settings and network."""
    monkeypatch.setattr(B, "CONFIG", tmp_path / "config/phone.json")
    monkeypatch.setattr(B, "CACHE", tmp_path / "config/cache.json")
    monkeypatch.setattr(B, "LOCK_DIR", tmp_path / "lock")
    monkeypatch.setattr(B, "LOG_DIR", tmp_path / "steps")
    monkeypatch.setattr(B, "SHOTS", tmp_path / "Muse/phone")
    monkeypatch.setattr(B.Lock.__init__, "__defaults__", (tmp_path / "lock",))
    found(monkeypatch)
    bin = tmp_path / "bin"
    bin.mkdir()
    fake_dns_sd(bin, "exec sleep 30")
    fake_osascript(bin, "exit 1")
    for k, v in {"PHONE_CONFIG_DIR": tmp_path / "config", "PHONE_LOCK_DIR": tmp_path / "lock", "PHONE_LOG_DIR": tmp_path / "steps", "PHONE_SHOT_DIR": tmp_path / "Muse/phone", "HOME": tmp_path,
                 "CLAUDE_CONFIG_DIR": tmp_path, "PATH": f"{bin}:{os.environ['PATH']}"}.items():
        monkeypatch.setenv(k, str(v))


def found(monkeypatch, *phones):
    """Set what searching the network finds."""
    monkeypatch.setattr(B, "discover", lambda timeout: (p for p in phones))


def fake_dns_sd(folder, script):
    (folder / "dns-sd").write_text(f"#!/bin/bash\n{script}\n")
    (folder / "dns-sd").chmod(0o755)


def fake_osascript(folder, script):
    """So that no test ever opens a window."""
    (folder / "osascript").write_text(f"#!/bin/bash\n{script}\n")
    (folder / "osascript").chmod(0o755)


def paired(phone, **changes):
    B.write_json(B.CONFIG, {"host": "127.0.0.1", "port": phone.port, "name": "Pixel 7",
                            "fingerprint": phone.fingerprint, "token": TOKEN, **changes})


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Client:
    """A Bridge in this process, spoken to in lines like Claude Code does."""

    def __init__(self):
        self.out, self.last = [], 0
        self.bridge = B.Bridge(self.out.append)
        threading.Thread(target=self.bridge.work, daemon=True).start()

    def send(self, method, **params):
        self.last += 1
        self.bridge.receive(json.dumps({"jsonrpc": "2.0", "id": self.last, "method": method, "params": params}).encode())
        return self.last

    def answer(self, id, timeout=10):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            for m in self.out:
                if m["id"] == id:
                    return m
            time.sleep(0.01)
        raise TimeoutError(id)

    def ask(self, method, **params):
        return self.answer(self.send(method, **params))

    def call(self, name, /, **args):
        """Returns (text, is error)."""
        r = self.ask("tools/call", name=name, arguments=args)["result"]
        return r["content"][0]["text"], r.get("isError", False)


@pytest.fixture
def client():
    c = Client()
    yield c
    c.bridge.lock.release()


# --- pairing -----------------------------------------------------------------

def run_pair(monkeypatch, phone, *codes):
    codes = iter(codes)
    monkeypatch.setattr("builtins.input", lambda *_: next(codes))
    return B.main(["pair", f"127.0.0.1:{phone.port}"])


def test_pairing(phone, monkeypatch, capsys):
    assert run_pair(monkeypatch, phone, "7kq2-oxwm 4ipz") == 0  # O and I are read as 0 and 1
    cfg = json.loads(B.CONFIG.read_text())
    assert cfg["fingerprint"] == phone.fingerprint and cfg["token"] in phone.tokens and cfg["name"] == "Pixel 7 é"
    assert stat.S_IMODE(B.CONFIG.stat().st_mode) == 0o600
    cache = json.loads(B.CACHE.read_text())
    assert cache["tools/list"]["tools"] and cache["initialize"]["instructions"] == "Control the fake phone."
    out = capsys.readouterr()
    assert "Paired with Pixel 7 é." in out.out and f"claude mcp add -s user phone -- {MCP_SH}" in out.out
    assert cfg["token"] not in out.out + out.err


def test_wrong_code(phone, monkeypatch, capsys):
    assert run_pair(monkeypatch, phone, "short", "0000-0000-0000", "1111-1111-1111") == 1
    out = capsys.readouterr()
    assert "12 letters and digits" in out.out and "Wrong code." in out.out + out.err
    assert phone.wrong_proofs == 2 and not B.CONFIG.exists()
    assert run_pair(monkeypatch, phone, "0000-0000-0000", CODE) == 0 and B.CONFIG.exists()


def test_pairing_closed_or_no_phone(start, monkeypatch, capsys):
    assert run_pair(monkeypatch, start(code=None), CODE, CODE, CODE) == 1
    assert "Open the pairing screen" in capsys.readouterr().err
    assert B.main(["pair", f"127.0.0.1:{free_port()}"]) == 1
    assert "Accessibility" in capsys.readouterr().err
    assert B.main(["pair", "not an address:x"]) == 1
    assert "not an address" in capsys.readouterr().err
    assert B.main(["pair"]) == 1
    assert "same Wi-Fi" in capsys.readouterr().err


def test_pairing_finds_the_phone(start, monkeypatch, capsys):
    a, b = start(), start()
    found(monkeypatch, ("old", "127.0.0.1", free_port()), ("Pixel 7", "127.0.0.1", a.port), ("P8", "127.0.0.1", b.port))
    assert B.main(["pair"]) == 1 and f"127.0.0.1:{a.port}  Pixel 7" in capsys.readouterr().err
    found(monkeypatch, ("old", "127.0.0.1", free_port()), ("Pixel 7", "127.0.0.1", a.port))
    monkeypatch.setattr("builtins.input", lambda *_: CODE)
    assert B.main(["pair"]) == 0 and json.loads(B.CONFIG.read_text())["port"] == a.port


def test_man_in_the_middle(start, certs, monkeypatch, capsys):
    """Its own certificate, passing messages to and from the real phone, which signs its own certificate."""
    middle = start(cert=1, claims=certs[0][1])
    assert run_pair(monkeypatch, middle, CODE, CODE, CODE) == 1  # the phone refuses our proof
    assert not B.CONFIG.exists() and middle.tokens == {TOKEN}

    def accept_anything(body):
        token = "cd" * 32
        return 200, {"token": token, "proof": B.sign(CODE, "server", certs[0][1], body["nonce"], token), "device": "x"}
    middle.pair = accept_anything
    assert run_pair(monkeypatch, middle, CODE) == 1              # and we refuse the phone's
    assert "could not prove" in capsys.readouterr().err and not B.CONFIG.exists()


def test_claude_hint(tmp_path):
    settings = tmp_path / ".claude.json"
    settings.write_text(json.dumps({"mcpServers": {"phone": {"command": MCP_SH, "args": []}}}))
    assert "already" in B.claude_hint()
    settings.write_text(json.dumps({"mcpServers": {"phone": {"command": "/old/mcp.sh"}}}))
    assert "claude mcp remove -s user phone" in B.claude_hint()


def test_status(phone, capsys):
    assert B.main(["status"]) == 1 and "not paired" in capsys.readouterr().err
    paired(phone)
    assert B.main(["status"]) == 0 and "reachable" in capsys.readouterr().out
    phone.tokens.clear()
    assert B.main(["status"]) == 1 and "pair again" in capsys.readouterr().err


# --- connection --------------------------------------------------------------

def test_wrong_certificate_gets_nothing(start, certs, client):
    other = start(cert=1)
    paired(other, fingerprint=certs[0][1])
    text, error = client.call("look")
    assert error and "different identity" in text
    assert client.ask("tools/list")["result"] == {"tools": []}
    assert other.connections and not other.requests


def test_phone_off(phone, client):
    paired(phone)
    live = client.ask("initialize", **INIT)["result"], client.ask("tools/list")["result"]
    paired(phone, port=free_port())
    off = Client()
    assert (off.ask("initialize", **INIT)["result"], off.ask("tools/list")["result"]) == live
    assert off.ask("initialize", **{**INIT, "protocolVersion": "1999-01-01"})["result"]["protocolVersion"] == B.VERSIONS[0]
    text, error = off.call("look")
    assert error and "same Wi-Fi" in text and "Accessibility" in text
    assert not B.LOCK_DIR.exists()
    paired(phone)                                  # back on: works at once
    assert off.call("look")[1] is False
    off.bridge.lock.release()


def test_silent_phone_answers_in_time(client):
    """Accepts the connection but never says anything."""
    with socket.create_server(("127.0.0.1", 0)) as s:
        B.write_json(B.CONFIG, {"host": "127.0.0.1", "port": s.getsockname()[1], "fingerprint": "x", "token": TOKEN})
        t = time.monotonic()
        assert client.ask("server/discover")["error"]["code"] == -32601 and time.monotonic() - t < 0.2
        assert B.PAIR in client.ask("initialize", **INIT)["result"]["instructions"]
        assert client.ask("tools/list")["result"] == {"tools": []}
        assert time.monotonic() - t < 4


def test_not_paired(phone, client):
    assert B.PAIR in client.ask("initialize", **INIT)["result"]["instructions"]
    text, error = client.call("look")
    assert error and B.PAIR in text
    paired(phone, token="0" * 64)                  # 401: the phone forgot us
    text, error = client.call("look")
    assert error and "pair again" in text and not B.LOCK_DIR.exists()
    paired(phone)                                  # paired while running
    assert client.call("look")[1] is False


def test_dropped_call_is_not_repeated(phone, client):
    paired(phone)
    phone.drop = "tools/call"
    text, error = client.call("tap", id=1)
    assert error and "may or may not have happened" in text
    assert phone.calls == ["tap"]
    assert client.call("look")[1] is False         # and it recovers
    phone.drop = "tools/list"
    assert client.ask("tools/list")["result"]["tools"]  # harmless, so this one is


def test_keep_alive(phone, client, monkeypatch):
    paired(phone)
    for _ in range(3):
        client.call("look")
    assert phone.connections == 1
    monkeypatch.setattr(B, "MAX_IDLE", 0)
    client.call("look")
    assert phone.connections == 2


def test_connection_closed_by_the_phone(start, client):
    phone = start(idle=0.2)
    paired(phone)
    client.call("look")
    time.sleep(0.5)
    assert client.call("look")[1] is False and phone.connections == 2 and phone.calls == ["look", "look"]


def test_new_address(start, certs, client, monkeypatch):
    phone, other = start(), start(cert=1)
    paired(phone, port=free_port())
    found(monkeypatch, ("Pixel", "127.0.0.1", other.port), ("Pixel 7 (2)", "127.0.0.1", phone.port))
    assert client.call("look")[1] is False
    assert not other.requests
    assert json.loads(B.CONFIG.read_text())["port"] == phone.port
    assert stat.S_IMODE(B.CONFIG.stat().st_mode) == 0o600


def test_discover(tmp_path, monkeypatch):
    """Real dns-sd output; it never exits by itself."""
    monkeypatch.undo()
    fake_dns_sd(tmp_path / "bin", r"""
echo "$$" >> "$(dirname "$0")/pids"
case "$1" in
-B) echo 'Timestamp     A/R    Flags  if Domain               Service Type         Instance Name'
    echo '18:45:21.213  Add        3   6 local.               _mobileskydive._tcp. Pixel 7 é.x (2)'
    echo '18:45:21.213  Add        2  12 local.               _mobileskydive._tcp. Pixel 7 é.x (2)'
    echo '18:45:21.214  Rmv        0   6 local.               _mobileskydive._tcp. Old' ;;
-L) [ "$2|$3|$4" = 'Pixel 7 é.x (2)|_mobileskydive._tcp|local.' ] &&
    echo '18:45:22.725  Pixel\0327\032é\.x\032(2)._mobileskydive._tcp.local. can be reached at Android.local.:8722 (interface 6)' ;;
-G) [ "$2 $3" = 'v4 Android.local.' ] &&
    echo '18:45:24.229  Add  40000002       6  Android.local.                         0.0.0.0                                      1   No Such Record' &&
    echo '18:45:24.229  Add  40000002       6  Android.local.                         192.168.1.20                                 120' ;;
esac
exec sleep 30""")
    monkeypatch.setenv("PATH", f"{tmp_path}/bin:/usr/bin:/bin")
    t = time.monotonic()
    assert list(B.discover(1.5)) == [("Pixel 7 é.x (2)", "192.168.1.20", 8722)]
    assert time.monotonic() - t < 2.5 and not B.children
    for pid in (tmp_path / "bin/pids").read_text().split():
        assert not B.Lock._alive(int(pid))


# --- lock --------------------------------------------------------------------

def test_lock_is_kept_until_idle_or_released(phone, client, monkeypatch):
    paired(phone)
    client.ask("tools/list")
    assert not B.LOCK_DIR.exists()
    client.call("look")
    assert (B.LOCK_DIR / "owner").read_text().startswith(f"{os.getpid()} ")
    assert client.call("release") == ("Phone released", False) and phone.calls[-1] == "release"
    assert not B.LOCK_DIR.exists()
    client.call("release")
    assert not B.LOCK_DIR.exists()
    monkeypatch.setattr(B, "IDLE_RELEASE", 0.3)
    client.call("look")
    assert B.LOCK_DIR.exists()
    time.sleep(0.6)
    assert not B.LOCK_DIR.exists()


def test_lock_busy_and_dead_owner(phone, client, monkeypatch):
    paired(phone)
    monkeypatch.setattr(B, "LOCK_WAIT", 0)
    B.LOCK_DIR.mkdir()
    owner = B.LOCK_DIR / "owner"
    owner.write_text(f"{os.getppid()} other worktree (pid 1)\n")  # alive
    text, error = client.call("look")
    assert error and "busy, used by: other worktree" in text and not phone.calls and owner.exists()
    client.call("release")
    assert owner.exists() and not phone.calls                     # not ours to let go
    dead = subprocess.Popen(["true"])
    dead.wait()
    owner.write_text(f"{dead.pid} gone\n")
    assert client.call("look")[1] is False


# --- the step log ------------------------------------------------------------

def steps():
    found = [json.loads(line) for f in B.LOG_DIR.glob("*.jsonl") for line in f.read_text("utf-8").splitlines()]
    return sorted(found, key=lambda s: s["at"])


def test_steps_are_logged(phone, client):
    paired(phone)
    tools = {t["name"]: t["inputSchema"] for t in client.ask("tools/list")["result"]["tools"]}
    assert tools["tap"]["required"] == ["why"] and set(tools["tap"]["properties"]) == {"why", "id"}
    assert "why" not in B.CACHE.read_text()
    assert not B.LOG_DIR.exists()
    client.call("open_app", name="Calculator", why="Starting é")
    client.call("tap", id=-1)
    client.ask("tools/call", name="nope", arguments={"why": "x"})
    first, second, third = steps()
    assert b"Starting" not in phone.requests[-3][2] and b"Calculator" in phone.requests[-3][2]
    assert (first["step"], first["tool"], first["args"], first["why"], first["ok"]) == (
        1, "open_app", {"name": "Calculator"}, "Starting é", True)
    assert "App: com.google.android.calculator" in first["result"] and first["ms"] >= 0 and not first["screenshot"]
    assert second["why"] is None and not second["ok"] and "not on the current screen" in second["result"]
    assert not third["ok"] and "Unknown tool" in third["result"]
    file, = B.LOG_DIR.iterdir()
    assert stat.S_IMODE(file.stat().st_mode) == 0o600 and stat.S_IMODE(B.LOG_DIR.stat().st_mode) == 0o700


def test_unreachable_phone_is_logged_and_old_logs_go(phone, client):
    B.LOG_DIR.mkdir()
    old, recent = B.LOG_DIR / "old.jsonl", B.LOG_DIR / "recent.jsonl"
    for f in (old, recent):
        f.write_text("")
    os.utime(old, (0, 0))
    assert client.call("look", why="x")[1]
    assert steps()[0]["ok"] is False and B.PAIR in steps()[0]["result"]
    assert not old.exists() and recent.exists()


def test_logging_off_or_impossible(phone, client, monkeypatch, tmp_path):
    paired(phone)
    (tmp_path / "file").write_text("")
    monkeypatch.setattr(B, "LOG_DIR", tmp_path / "file/steps")
    assert client.call("look", why="x")[1] is False
    monkeypatch.setattr(B, "LOG_DIR", tmp_path / "steps")
    monkeypatch.setattr(B, "LOGGING", False)
    assert client.call("look")[1] is False and not B.LOG_DIR.exists()
    assert "why" not in json.dumps(client.ask("tools/list"))


# --- messages ----------------------------------------------------------------

def test_ping_and_cancel_during_a_slow_call(start, client):
    phone = start(delay=0.6)
    paired(phone)
    slow, queued = client.send("tools/call", name="look"), client.send("tools/call", name="open_app", arguments={"name": "x"})
    t = time.monotonic()
    assert client.ask("ping")["result"] == {} and time.monotonic() - t < 0.2
    client.bridge.receive(json.dumps({"jsonrpc": "2.0", "method": "notifications/cancelled",
                                      "params": {"requestId": queued}}))
    client.answer(slow)
    client.call("look")
    assert phone.calls == ["look", "look"] and queued not in [m["id"] for m in client.out]


def test_bad_input(phone, client):
    paired(phone)
    for line, code in ((b"{nope", -32700), (b"\xff\xfe", -32700), (b"[1]", -32600), (b'{"id":7}', -32600),
                       (b'{"id":[],"method":"ping"}', -32600), (b'{"id":7,"method":"x","params":[]}', -32600)):
        client.bridge.receive(line)
        assert client.out[-1]["error"]["code"] == code
    count = len(client.out)
    client.bridge.receive(b'{"jsonrpc":"2.0","method":"notifications/initialized"}')
    client.bridge.receive(b'{"jsonrpc":"2.0","id":1,"result":{}}')
    assert len(client.out) == count
    assert client.ask("tools/call", name="nope")["error"]["code"] == -32602
    text, error = client.call("open_app", name="x" * 1_100_000)
    assert error and "413" in text
    assert client.call("look")[1] is False


# --- the real thing, as a subprocess -------------------------------------------

def spawn():
    return subprocess.Popen([MCP_SH], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def talk(p, *messages):
    """Send messages, then read one answer line for each with an id."""
    p.stdin.write(b"".join(json.dumps({"jsonrpc": "2.0", **m}).encode() + b"\n" for m in messages))
    p.stdin.flush()
    return [json.loads(p.stdout.readline()) for m in messages if "id" in m]


@pytest.mark.parametrize("end", ["eof", "sigterm", "sigterm while searching"])
def test_process(phone, tmp_path, end):
    paired(phone)
    phone.calc.open, phone.calc.shown = True, "secret 秘密"
    p = spawn()
    # What Claude Code 2.1 sends, in this order.
    probe, _, tools, call = talk(p, {"id": "probe-1", "method": "server/discover", "params": {}}, {"id": 0, "method": "initialize", "params": {**INIT, "protocolVersion": "2025-11-25"}},
                          {"method": "notifications/initialized"}, {"id": 1, "method": "tools/list"},
                          {"id": 2, "method": "tools/call", "params": {"name": "look", "arguments": {}}})
    assert probe["error"]["code"] == -32601
    assert len(tools["result"]["tools"]) == 6 and "secret 秘密" in call["result"]["content"][0]["text"]
    assert B.LOCK_DIR.exists()
    if end == "sigterm while searching":
        fake_dns_sd(tmp_path / "bin", f'echo $$ > "{tmp_path}/pid"; exec sleep 30')
        paired(phone, port=free_port())
        p.stdin.write(b'{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"look"}}\n')
        p.stdin.flush()
        while not (tmp_path / "pid").exists() or not (tmp_path / "pid").read_text():
            time.sleep(0.05)
    t = time.monotonic()
    if end == "eof":
        p.stdin.close()
    else:
        p.send_signal(signal.SIGTERM)
    assert p.wait(5) == 0 and time.monotonic() - t < 1
    assert not B.LOCK_DIR.exists()
    if (tmp_path / "pid").exists():
        assert not B.Lock._alive(int((tmp_path / "pid").read_text()))
    assert p.stdout.read() == b""
    errors = p.stderr.read().decode()
    assert TOKEN not in errors and "secret" not in errors and "Traceback" not in errors


def test_pair_and_status_scripts(phone):
    """Through the shell scripts, so also with the Python that they pick."""
    def run(*args, **kw):
        return subprocess.run(args, capture_output=True, text=True, timeout=20, **kw)
    p = run(ROOT / "scripts/pair.sh", f"127.0.0.1:{phone.port}", input=CODE + "\n")
    assert p.returncode == 0 and "Paired with Pixel 7 é." in p.stdout and not p.stderr
    assert run(MCP_SH, "status").returncode == 0
    p = run(ROOT / "scripts/pair.sh", f"127.0.0.1:{free_port()}")
    assert p.returncode == 1 and "Could not find the phone" in p.stderr


def test_process_with_dead_phone_starts_fast(phone):
    paired(phone, port=free_port())
    p = spawn()
    t = time.monotonic()
    init, tools = talk(p, {"id": 0, "method": "initialize", "params": INIT}, {"id": 1, "method": "tools/list"})
    assert time.monotonic() - t < 4.5 and init["result"]["protocolVersion"] == "2025-06-18"
    p.kill()


@pytest.mark.parametrize("command", [[MCP_SH], ["/usr/bin/python3", BRIDGE], [sys.executable, BRIDGE]],
                         ids=["mcp.sh", "system python", "this python"])
def test_calculator_end_to_end(phone, command):
    from mcp import Client as McpClient, StdioServerParameters

    async def go():
        server = StdioServerParameters(command=command[0], args=command[1:], env=dict(os.environ))
        async with McpClient(server) as c:
            assert "tap" in {t.name for t in (await c.list_tools()).tools}
            screen = (await c.call_tool("open_app", {"name": "Calculator"})).content[0].text
            for key in "47×19=":
                id = int(re.search(rf"^\[(\d+)\] {re.escape(key)}$", screen, re.M)[1])
                screen = (await c.call_tool("tap", {"id": id})).content[0].text
            await c.call_tool("release", {})
            return screen
    paired(phone)
    assert re.search(r"\] 893 \(input\)", asyncio.run(go()))
    assert phone.calls == ["open_app", *["tap"] * 6, "release"] and not B.LOCK_DIR.exists()


# --- Muse --------------------------------------------------------------------

def muse(*words):
    p = subprocess.run([MUSE_SH, *words], capture_output=True, text=True, timeout=20)
    assert "Traceback" not in p.stderr and TOKEN not in p.stdout + p.stderr
    return p.returncode, p.stdout + p.stderr


def test_muse_calculator(phone):
    """Every key is a new process, so the ids must stay valid and the lock must be let go in between."""
    paired(phone)
    code, screen = muse("open_app", "name=Calculator", "why=It's a = b")
    for key in "47×19=":
        id = re.search(rf"^\[(\d+)\] {re.escape(key)}$", screen, re.M)[1]
        code, screen = muse("tap", f"id={id}")
        assert code == 0 and not B.LOCK_DIR.exists()
    assert re.search(r"\] 893 \(input\)", screen)
    assert muse("release") == (0, "Phone released\n") and phone.calls[-1] == "release"
    assert steps()[0]["args"] == {"name": "Calculator"} and {"It's a = b"} <= {s["why"] for s in steps()}


def test_muse_help_and_setup(phone):
    assert MUSE_SH in muse("setup")[1]
    code, text = muse("help")
    assert code == 1 and B.PAIR in text
    paired(phone)
    code, text = muse("help")
    assert code == 0 and "Control the fake phone." in text and MUSE_SH in text
    assert "\ntap: tap (fake)\n  why (string, required)" in text and "  id (integer)" in text


def test_muse_mistakes_do_nothing(phone):
    paired(phone)
    for words, said in ((["nope"], "open_app"), (["tap", "x=1"], "why, id"), (["tap", "12"], "why, id"),
                        (["tap", "id=one"], "must be integer")):
        code, text = muse(*words)
        assert code == 1 and said in text
    assert not phone.calls
    assert muse("tap", "id=-1")[0] == 1 and phone.calls == ["tap"]


def test_muse_screenshot(phone, tmp_path):
    paired(phone)
    shot = tmp_path / "Muse/phone/screen.jpg"
    assert f"Screenshot: {shot}" in muse("look", "screenshot=true")[1]
    assert shot.read_bytes() == b"jpeg" and stat.S_IMODE(shot.stat().st_mode) == 0o600
    muse("release")
    assert not shot.exists()


def test_muse_asks_before_a_sensitive_tap(phone, tmp_path):
    paired(phone)
    phone.calc.open = True
    screen = muse("look")[1]
    tap = ["tap_sensitive", f"id={re.search(r'^.([0-9]+). 7$', screen, re.M)[1]}", "label=7", "effect=pays \"£5\" to Bob"]
    for answer in ("exit 1", "echo 'button returned:, gave up:true'", "echo \"button returned:Don't allow, gave up:false\""):
        fake_osascript(tmp_path / "bin", answer)
        code, text = muse(*tap)
        assert code == 1 and "did not approve" in text
    fake_osascript(tmp_path / "bin", f'printf "%s" "$3" > "{tmp_path}/asked"; echo "button returned:Allow, gave up:false"')
    code, text = muse(*tap[:3], "effect=" + "x" * 601)
    assert code == 1 and "cannot judge" in text and phone.calls == ["look"]
    assert muse(*tap)[0] == 0 and phone.calls == ["look", "tap_sensitive"]
    asked = (tmp_path / "asked").read_text()
    assert "Tap “7” on the phone?" in asked and 'pays "£5" to Bob' in asked


def test_muse_waits_its_turn(phone, monkeypatch, capsys):
    paired(phone)
    monkeypatch.setattr(B, "LOCK_WAIT", 0)
    B.LOCK_DIR.mkdir()
    (B.LOCK_DIR / "owner").write_text(f"{os.getppid()} other worktree (pid 1)\n")
    assert B.main(["tool", "look"]) == 1 and "busy" in capsys.readouterr().out
    assert B.main(["tool", "release"]) == 0 and not phone.calls and B.LOCK_DIR.exists()


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-q", "-p", "no:cacheprovider"]))
