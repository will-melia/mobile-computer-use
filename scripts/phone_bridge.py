"""Connects Claude Code and Muse to the phone. Standard library only, so any Python from 3.9 up can run it.

  phone_bridge.py              MCP server on stdin/stdout (Claude Code starts it through mcp.sh)
  phone_bridge.py pair [addr]  pair this computer with the phone, once (see pair.sh)
  phone_bridge.py status       is the phone paired and reachable?
  phone_bridge.py tool ...     do one thing on the phone and stop, for Muse (see muse.sh)

The tools themselves live in the app on the phone; this only passes messages on, over TLS with a pinned certificate.
"""
import base64
import contextlib
import hashlib
import hmac
import http.client
import json
import os
import queue
import re
import secrets
import select
import shlex
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from urllib.parse import urlsplit

SCRIPTS = Path(__file__).resolve().parent
CONFIG_DIR = Path(os.environ.get("PHONE_CONFIG_DIR") or Path.home() / ".config/mobile-computer-use")
CONFIG = CONFIG_DIR / "phone.json"
CACHE = CONFIG_DIR / "cache.json"  # the last initialize and tools/list answers, for when the phone is off
LOCK_DIR = Path(os.environ.get("PHONE_LOCK_DIR") or Path.home() / ".cache/mobile-computer-use/phone.lock")
LOG_DIR = Path(os.environ.get("PHONE_LOG_DIR") or Path.home() / ".local/state/mobile-computer-use/steps")
SHOTS = Path(os.environ.get("PHONE_SHOT_DIR") or Path.home() / "Muse/phone")  # Muse can read files in ~/Muse
LOGGING = os.environ.get("PHONE_LOG") != "off"
PAIR = shlex.quote(str(SCRIPTS / "pair.sh"))
MUSE = shlex.quote(str(SCRIPTS / "muse.sh"))

PORT = 8722
SERVICE = "_computeruse._tcp"
VERSIONS = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"]
ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

CONNECT_TIMEOUT = 2
QUICK = 3.5          # for everything but tools/call: Claude Code is waiting to start
FIND_TIMEOUT = 7     # tools/call: connecting, including searching for a new address
CALL_TIMEOUT = 90    # tools/call: the answer; wait_for alone may take 60
RETRY_AFTER = 10     # after a failure, answer from the cache for this long instead of trying again
MAX_IDLE = 20        # reopen a connection idle for longer; the phone closes it at 30
LOCK_WAIT = 20       # seconds to wait for another agent before saying "busy"
IDLE_RELEASE = 60    # seconds without a call before the phone lock is let go
KEEP_LOGS = 30       # days
ASK_FOR = 60         # seconds to wait for the user to approve something for Muse


class BridgeError(Exception):
    """A problem to report to Claude or the user, in words they can act on."""


class NotPaired(BridgeError):
    pass


class Unreachable(BridgeError):
    def __init__(self, detail=""):
        super().__init__("The phone cannot be reached. Ask the user to check that it is on, on the same Wi-Fi as this "
                         "computer, and that Mobile Computer Use is switched on, both in the app and in Settings > Accessibility." + detail)


class Dropped(BridgeError):
    def __init__(self):
        super().__init__("The connection dropped while doing this, so it may or may not have happened. "
                         "Call look to check.")


class Refused(BridgeError):
    """The phone did not accept the pairing code."""


class WrongPhone(Exception):
    """Something answered, but not with the certificate we paired with."""


def log(text):
    """Diagnostics. Never pass anything from the phone, or any secret, to this."""
    with contextlib.suppress(OSError):
        print(f"[phone] {text}", file=sys.stderr, flush=True)


# --- files -------------------------------------------------------------------

def read_json(path):
    try:
        data = json.loads(path.read_text("utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def write_json(path, data):
    """Atomic, and never readable by others: mkstemp creates the file with mode 0600."""
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=path.name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f)
        os.replace(tmp, path)
    except BaseException:
        os.unlink(tmp)
        raise


def load_config():
    cfg = read_json(CONFIG)
    if not all(cfg.get(k) for k in ("host", "port", "fingerprint", "token")):
        raise NotPaired(f"The phone is not paired with this computer. Ask the user to run {PAIR} in a terminal.")
    return cfg


def remember(method, result):
    cache = read_json(CACHE)
    if cache.get(method) != result:
        with contextlib.suppress(OSError):
            write_json(CACHE, {**cache, method: result})


# --- finding the phone (mDNS) ------------------------------------------------

children = set()  # running dns-sd processes; they never stop by themselves


def dns_sd(timeout, *args):
    """Yield the output lines of macOS's dns-sd for at most `timeout` seconds."""
    end = time.monotonic() + timeout
    p = subprocess.Popen(["dns-sd", *args], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                         stderr=subprocess.DEVNULL)
    children.add(p)
    try:
        rest = b""
        while select.select([p.stdout], [], [], max(0, end - time.monotonic()))[0]:
            data = os.read(p.stdout.fileno(), 65536)
            if not data:
                return
            *lines, rest = (rest + data).split(b"\n")
            for line in lines:
                yield line.decode("utf-8", "replace")
    finally:
        p.kill()
        p.wait()
        p.stdout.close()
        children.discard(p)


def first_match(pattern, timeout, *args):
    with contextlib.closing(dns_sd(timeout, *args)) as lines:
        return next(filter(None, (re.search(pattern, line) for line in lines)), None)


def can_discover():
    return shutil.which("dns-sd") is not None


def discover(timeout):
    """Yield (name, address, port) of each phone on this network, as soon as it is found."""
    end = time.monotonic() + timeout
    if timeout <= 0 or not can_discover():
        return
    seen = set()

    def left():
        return min(2, end - time.monotonic())

    with contextlib.closing(dns_sd(timeout, "-B", SERVICE, "local.")) as lines:
        for line in lines:
            found = re.search(rf"\sAdd\s.*\s{re.escape(SERVICE)}\. +(.+)$", line)
            if not found or found[1] in seen:  # listed once per network interface
                continue
            seen.add(found[1])
            target = first_match(r" can be reached at (\S+):(\d+) \(", left(), "-L", found[1], SERVICE, "local.")
            # dns-sd resolves too, because getaddrinfo can hang on .local names. 0.0.0.0 means "no such record".
            address = target and first_match(r"\sAdd\s.*\s(?!0\.0\.0\.0)(\d+\.\d+\.\d+\.\d+)\s", left(),
                                             "-G", "v4", target[1])
            if address:
                yield found[1], address[1], int(target[2])


# --- talking to the phone ----------------------------------------------------

def tls():
    """The certificate is self-signed, so it is checked against the paired fingerprint, not against a CA."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    return ctx


class Connection(http.client.HTTPSConnection):
    """HTTPS that fails to connect, before anything is sent, unless the certificate has the wanted fingerprint."""

    def __init__(self, host, port, fingerprint, timeout):
        super().__init__(host, port, timeout=timeout, context=tls())
        self.wanted, self.fingerprint = fingerprint, None

    def connect(self):
        try:
            super().connect()
            self.fingerprint = hashlib.sha256(self.sock.getpeercert(True)).hexdigest()
            if self.wanted and self.fingerprint != self.wanted:
                raise WrongPhone
        except BaseException:
            self.close()
            raise

    def post(self, path, body, timeout, headers=()):
        self.sock.settimeout(timeout)
        self.request("POST", path, json.dumps(body).encode(), {"Content-Type": "application/json", **dict(headers)})
        r = self.getresponse()
        return r.status, r.read()


class Phone:
    """One kept-alive connection. Only used from one thread."""

    def __init__(self):
        self.conn = self.key = None
        self.used = 0

    def close(self):
        if self.conn:
            self.conn.close()
        self.conn = None

    def _reusable(self, key):
        # Wall-clock time, because the monotonic clock stops while a Mac sleeps.
        return (self.conn and self.conn.sock and self.key == key and 0 <= time.time() - self.used < MAX_IDLE
                and not select.select([self.conn.sock], [], [], 0)[0])  # readable now means closed by the phone

    def connect(self, cfg, budget):
        """Make sure there is an open, verified connection. Raises Unreachable, with nothing sent, if not."""
        end = time.monotonic() + budget
        host, port, pin = cfg["host"], cfg["port"], cfg["fingerprint"]
        if self._reusable((host, port, pin)):
            return
        self.close()

        def attempt(host, port):
            conn = Connection(host, port, pin, min(CONNECT_TIMEOUT, max(0.1, end - time.monotonic())))
            conn.connect()
            self.conn, self.key, self.used = conn, (host, port, pin), time.time()

        def addresses():
            yield host, port
            with contextlib.closing(discover(end - time.monotonic())) as found:
                for _, *address in found:
                    yield address

        wrong = False
        with contextlib.closing(addresses()) as candidates:
            for address in candidates:
                try:
                    attempt(*address)
                except WrongPhone:
                    wrong = True
                    continue
                except OSError as e:
                    log(f"no connection: {type(e).__name__}")
                    continue
                if self.key != (host, port, pin):
                    log("found the phone at a new address")
                    cfg.update(host=self.key[0], port=self.key[1])
                    if read_json(CONFIG).get("token") == cfg["token"]:  # not paired anew meanwhile
                        with contextlib.suppress(OSError):
                            write_json(CONFIG, cfg)
                return
        if wrong:
            raise Unreachable(" Something answered with a different identity than the paired phone. If the app was "
                              f"reinstalled or the phone replaced, ask the user to pair again with {PAIR}.")
        raise Unreachable("" if can_discover() else f" If its address changed, pair again: {PAIR} <address>")

    def rpc(self, cfg, msg, quick=True):
        """Send one JSON-RPC request and return the response."""
        end = time.monotonic() + (QUICK if quick else FIND_TIMEOUT)
        for last_try in (False, True):
            self.connect(cfg, end - time.monotonic())
            try:
                status, body = self.conn.post("/mcp", msg, max(0.1, end - time.monotonic()) if quick else CALL_TIMEOUT,
                                              {"Authorization": "Bearer " + cfg["token"]})
                break
            except (OSError, http.client.HTTPException) as e:
                log(f"connection lost: {type(e).__name__}")
                self.close()
                # A tool call may already have reached the phone, and doing it twice could be harmful.
                if msg["method"] == "tools/call":
                    raise Dropped()
                if last_try:
                    raise Unreachable()
        self.used = time.time()
        if status == 401:
            raise NotPaired(f"The phone no longer accepts this computer. Ask the user to pair again with {PAIR}.")
        if status != 200:
            raise BridgeError(f"The phone refused the request (HTTP {status}).")
        try:
            answer = json.loads(body)
            return {"jsonrpc": "2.0", "id": msg["id"],
                    **({"error": answer["error"]} if "error" in answer else {"result": answer["result"]})}
        except (ValueError, KeyError, TypeError):
            raise BridgeError("The phone sent an answer that could not be read, so this may or may not have happened. "
                              "Call look to check.")


# --- the shared lock ---------------------------------------------------------

class Lock:
    """Same machine-wide lock as on-phone.sh: a directory holding '<pid> <who>'."""

    who = "Claude Code phone MCP"

    def __init__(self, path=LOCK_DIR):
        self.path, self.held = Path(path), False
        self.mutex = threading.RLock()  # so that exiting cannot leave a half-made lock behind

    def _owner(self):
        try:
            return (self.path / "owner").read_text().strip()
        except OSError:
            return ""

    def acquire(self, wait=None):
        """Returns True if newly taken, False if we already had it."""
        if self.held and self._owner().split(" ")[0] == str(os.getpid()):
            return False
        self.path.parent.mkdir(parents=True, exist_ok=True)
        deadline = time.monotonic() + (LOCK_WAIT if wait is None else wait)
        while True:
            with self.mutex, contextlib.suppress(FileExistsError):
                self.path.mkdir()
                (self.path / "owner").write_text(f"{os.getpid()} {self.who} (pid {os.getpid()})\n")
                self.held = True
                return True
            owner = self._owner()
            pid = owner.split(" ")[0]
            if pid.isdigit() and not self._alive(int(pid)):
                self._remove()
                continue
            if time.monotonic() >= deadline:
                raise BridgeError(f"The phone is busy, used by: {owner.partition(' ')[2] or 'another agent'}. "
                                  "Try again shortly.")
            time.sleep(1)

    def release(self):
        with self.mutex:
            if self.held and self._owner().split(" ")[0] == str(os.getpid()):
                self._remove()
            self.held = False

    def _remove(self):
        with contextlib.suppress(OSError):
            (self.path / "owner").unlink()
        with contextlib.suppress(OSError):
            self.path.rmdir()

    @staticmethod
    def _alive(pid):
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return False
        except PermissionError:
            pass
        return True


# --- the step log ------------------------------------------------------------

WHY = {"type": "string", "description": "one short sentence: what you see now and why this is the next step"}


def ask_why(tools):
    """The same tools, with a 'why' that the bridge logs and does not pass on."""
    def add(tool):
        schema = tool.get("inputSchema", {})
        return {**tool, "inputSchema": {**schema, "properties": {"why": WHY, **schema.get("properties", {})},
                                        "required": ["why", *schema.get("required", [])]}}
    return [add(t) for t in tools]


class StepLog:
    """One file per session, one JSON line per tool call. Holds what was on the screen, so only the user can read it."""

    def __init__(self):
        self.path, self.count = None, 0

    def add(self, tool, args, why, started, ms, result):
        content = result.get("content", [])
        self.count += 1
        step = {"step": self.count, "at": started, "ms": ms, "tool": tool, "args": args, "why": why,
                "ok": not result.get("isError", False),
                "result": "\n".join(c["text"] for c in content if c.get("type") == "text"),
                "screenshot": any(c.get("type") == "image" for c in content)}
        try:
            if not self.path:
                self._open()
            with open(self.path, "a", encoding="utf-8") as f:
                f.write(json.dumps(step, ensure_ascii=False) + "\n")
        except (OSError, ValueError) as e:  # never let logging get in the way of the phone
            log(f"step not logged: {type(e).__name__}")

    def _open(self):
        LOG_DIR.mkdir(mode=0o700, parents=True, exist_ok=True)
        for old in LOG_DIR.glob("*.jsonl"):
            if time.time() - old.stat().st_mtime > KEEP_LOGS * 86400:
                old.unlink()
        path = LOG_DIR / f"{time.strftime('%Y%m%d-%H%M%S')}-{os.getpid()}.jsonl"
        os.close(os.open(path, os.O_CREAT | os.O_WRONLY, 0o600))
        self.path = path


# --- the MCP server ----------------------------------------------------------

def tool_error(text):
    return {"content": [{"type": "text", "text": text}], "isError": True}


class Bridge:
    """The caller's thread reads messages and answers pings; one worker does the requests, in order."""

    def __init__(self, send):
        self.send = send
        self.phone, self.lock, self.steps = Phone(), Lock(), StepLog()
        self.queue = queue.Queue()
        self.pending = set()  # ids still to be answered; cancelling takes them out
        self.failed_at = float("-inf")

    def receive(self, line):
        """Handle one line of input. Never blocks on the phone."""
        try:
            msg = json.loads(line)
        except (ValueError, RecursionError):
            return self._fail(None, -32700, "Parse error")
        if isinstance(msg, dict) and "method" not in msg and ("result" in msg or "error" in msg):
            return  # an answer; we never ask anything
        id = msg.get("id") if isinstance(msg, dict) else None
        if (not isinstance(msg, dict) or not isinstance(msg.get("method"), str)
                or not isinstance(msg.get("params", {}), dict) or ("id" in msg and not isinstance(id, (str, int)))):
            return self._fail(id if isinstance(id, (str, int)) else None, -32600, "Invalid request")
        if "id" not in msg:  # the phone keeps no session, so it does not need notifications
            cancelled = msg.get("params", {}).get("requestId")
            if msg["method"] == "notifications/cancelled" and isinstance(cancelled, (str, int)):
                self.pending.discard(cancelled)
        elif msg["method"] == "ping":
            self.send({"jsonrpc": "2.0", "id": id, "result": {}})
        elif msg["method"] in ("initialize", "tools/list", "tools/call"):
            self.pending.add(id)
            self.queue.put(msg)
        else:  # e.g. the server/discover that Claude Code tries first; do not let it wait for a phone that is off
            self._fail(id, -32601, "Method not found")

    def _fail(self, id, code, text):
        self.send({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": text}})

    def work(self):
        while True:
            try:
                msg = self.queue.get(timeout=IDLE_RELEASE if self.lock.held else None)
            except queue.Empty:
                self.lock.release()
                continue
            if msg["id"] not in self.pending:
                continue
            answer = self._logged_call(msg) if msg["method"] == "tools/call" else self._start(msg)
            if LOGGING and msg["method"] == "tools/list" and "result" in answer:
                answer["result"] = {**answer["result"], "tools": ask_why(answer["result"].get("tools", []))}
            if msg["id"] in self.pending:
                self.pending.discard(msg["id"])
                self.send(answer)

    def _logged_call(self, msg):
        params = msg.get("params", {})
        args = params.get("arguments")
        why = args.pop("why", None) if isinstance(args, dict) else None
        started, clock = time.time(), time.monotonic()
        answer = self._call(msg)
        if LOGGING and answer:  # None: cancelled before it began
            result = answer.get("result") or tool_error(str(answer.get("error", {}).get("message")))
            self.steps.add(params.get("name"), args or {}, why, round(started, 3),
                           round((time.monotonic() - clock) * 1000), result)
        return answer

    def _call(self, msg):
        release = msg.get("params", {}).get("name") == "release"
        keep = False
        try:
            cfg = load_config()
            if release and not self.lock.held:  # nothing to let go, and another agent may be using the phone
                return {"jsonrpc": "2.0", "id": msg["id"], "result": {"content": [{"type": "text", "text": "Phone released"}]}}
            if not release:
                self.lock.acquire()
                if msg["id"] not in self.pending:  # cancelled while waiting
                    return None
            answer = self.phone.rpc(cfg, msg, quick=False)
            self.failed_at = float("-inf")
            keep = not release
            return answer
        except Dropped as e:
            keep = not release
            text = str(e)
        except BridgeError as e:
            text = str(e)
        except Exception as e:
            log(f"unexpected {type(e).__name__}")
            text = f"The phone bridge failed ({type(e).__name__}), so this may or may not have happened."
        finally:
            if not keep:
                self.lock.release()
        return {"jsonrpc": "2.0", "id": msg["id"], "result": tool_error(text)}

    def _start(self, msg):
        """initialize and tools/list. Without the phone, answer as it would have, so the tools are there once it is."""
        method = msg["method"]
        try:
            cfg = load_config()
            if time.monotonic() - self.failed_at < RETRY_AFTER:
                raise Unreachable()
            answer = self.phone.rpc(cfg, msg)
            if "result" in answer:
                remember(method, answer["result"])
            return answer
        except Exception as e:
            if not isinstance(e, NotPaired):
                self.failed_at = time.monotonic()
            why = str(e) if isinstance(e, BridgeError) else f"The phone bridge failed ({type(e).__name__})."
        if method == "initialize":
            result = offline_initialize(msg.get("params", {}).get("protocolVersion"), why)
        else:
            result = read_json(CACHE).get(method) or {"tools": []}
        return {"jsonrpc": "2.0", "id": msg["id"], "result": result}


def offline_initialize(version, why):
    result = read_json(CACHE).get("initialize") or {
        "capabilities": {"tools": {}}, "serverInfo": {"name": "phone", "version": "0"},
        "instructions": f"There are no phone tools yet. {why} If it was never paired, that is done with {PAIR}. "
                        "Afterwards the user should reconnect this server with /mcp."}
    return {**result, "protocolVersion": version if version in VERSIONS else VERSIONS[0]}


def serve():
    out, writing = sys.stdout.buffer, threading.Lock()

    def stop(*_):
        bridge.lock.mutex.acquire()  # and keep it, so the worker cannot take the lock again
        bridge.lock.release()
        for p in list(children):
            p.kill()
        os._exit(0)

    def send(msg):
        try:
            with writing:
                out.write(json.dumps(msg).encode() + b"\n")
                out.flush()
        except OSError:  # Claude Code is gone
            stop()

    bridge = Bridge(send)
    for s in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(s, stop)
    threading.Thread(target=bridge.work, daemon=True).start()
    for line in iter(sys.stdin.buffer.readline, b""):
        if line.strip():
            bridge.receive(line)
    stop()


# --- one tool call at a time, for Muse ----------------------------------------

USAGE = f"""Usage: {MUSE} TOOL name=value ...
For example:
  {MUSE} open_app name=Calculator why='The sum has to be done there'
  {MUSE} tap 'ids=[12, 15]' why='Pressing 4 and 7'
Each call does one thing on the phone, prints the new screen and stops. Quote a value with spaces or symbols.
Lists and objects are JSON. With screenshot=true the picture is saved, and its path printed: open it with files.read.
The exit code is 1 if it was not done."""

SETUP = f"""Paste this into the Muse app on this Mac:

Save a skill called "phone", for whenever I ask you to do or check something on my Android phone. It controls the phone
from my Mac. First run this program on my Mac with system.run, and follow what it prints:
{MUSE} help
Only use the phone through that program. Try it now: tell me which app is open on my phone."""

ASK = """on run argv
tell current application to activate
display dialog (item 1 of argv) with title "Muse wants to use your phone" buttons {"Don't allow", "Allow"} ¬
default button 1 cancel button 1 with icon caution giving up after (item 2 of argv as integer)
end run"""


def parse_args(tool, words):
    """name=value words as the arguments of this tool, going by its schema."""
    schema = tool.get("inputSchema", {})
    known, args = {"why": WHY, **schema.get("properties", {})}, {}
    for word in words:
        name, equals, value = word.partition("=")
        if not equals or name not in known:
            raise BridgeError(f"'{printable(word)}' is not name=value with one of these names: {', '.join(known)}. "
                              "Nothing was done.")
        if known[name].get("type") != "string":
            try:
                value = json.loads(value)
            except ValueError:
                raise BridgeError(f"{name} must be {known[name].get('type', 'JSON')}, not '{printable(value)}'. "
                                  "Nothing was done.")
        args[name] = value
    missing = [name for name in schema.get("required", []) if name not in args]
    if missing:
        raise BridgeError(f"Missing: {', '.join(missing)}. Nothing was done.")
    return args


def ask_user(args):
    """Claude Code asks before a sensitive tap by itself. Muse may not, so ask here, whatever Muse was allowed to run."""
    label, effect = (" ".join(str(args.get(k, "")).split()) for k in ("label", "effect"))
    if len(label) > 200 or len(effect) > 600 or not (label + effect).isprintable():
        raise BridgeError("The label or effect is too long or has odd characters, so the user cannot judge it. Nothing was done.")
    try:
        p = subprocess.run(["osascript", "-e", ASK, f"Tap “{label}” on the phone?\n\nMuse says this will: {effect}", str(ASK_FOR)],
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=ASK_FOR + 10)
        allowed = p.returncode == 0 and p.stdout.startswith("button returned:Allow,")
    except (OSError, subprocess.TimeoutExpired):
        allowed = False
    if not allowed:
        raise BridgeError("The user did not approve this in the window on the Mac, so nothing was done. "
                          "Do not try again unless the user asks.")


def save_screenshot(data):
    SHOTS.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = SHOTS / "screen.jpg"  # one file, so that old screens do not pile up
    fd, tmp = tempfile.mkstemp(dir=SHOTS)  # readable only by the user
    with os.fdopen(fd, "wb") as f:
        f.write(base64.b64decode(data))
    os.replace(tmp, path)
    return path


def tool(words):
    """Returns the exit code."""
    if words == ["setup"]:
        print(SETUP)
        return 0
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))  # so that the lock and dns-sd are cleaned up
    bridge = Bridge(lambda msg: None)
    bridge.lock.who = "Muse"

    def start(method):
        return bridge._start({"id": 1, "method": method})["result"]

    if not words or words[0] == "help":
        load_config()
        tools = start("tools/list")["tools"]
        print(start("initialize").get("instructions", ""), USAGE, "Tools:", sep="\n\n")
        for t in ask_why(tools) if LOGGING else tools:
            schema = t.get("inputSchema", {})
            print(f"\n{t['name']}: {t.get('description', '')}")
            for name, p in schema.get("properties", {}).items():
                notes = [p.get("type", "any"), *(["required"] if name in schema.get("required", []) else []),
                         *(["one of " + ", ".join(p["enum"])] if "enum" in p else [])]
                print(f"  {name} ({', '.join(notes)})" + (f": {p['description']}" if "description" in p else ""))
        return 0

    load_config()
    tools = {t["name"]: t for t in (read_json(CACHE).get("tools/list") or start("tools/list"))["tools"]}
    if words[0] not in tools:
        raise BridgeError(f"There is no tool '{printable(words[0])}'. The tools: {', '.join(tools)}. For more: {MUSE} help")
    args = parse_args(tools[words[0]], words[1:])
    if tools[words[0]].get("annotations", {}).get("destructiveHint"):
        ask_user(args)
    if words[0] == "release":
        (SHOTS / "screen.jpg").unlink(missing_ok=True)
        with contextlib.suppress(BridgeError):  # another agent is using the phone, so leave it on
            bridge.lock.acquire(0)
    bridge.pending.add(1)
    try:
        answer = bridge._logged_call({"id": 1, "method": "tools/call", "params": {"name": words[0], "arguments": args}})
    finally:
        bridge.lock.release()  # the ids on the screen stay valid: the phone never gives out the same one twice
    result = answer.get("result") or tool_error(str(answer.get("error", {}).get("message")))
    for c in result.get("content", []):
        print(f"Screenshot: {save_screenshot(c['data'])}" if c.get("type") == "image" else c.get("text", ""))
    return 1 if result.get("isError") else 0


# --- pairing and status ------------------------------------------------------

def normalise(code):
    code = code.upper().translate(str.maketrans("OIL", "011"))
    return "".join(c for c in code if c in ALPHABET)


def sign(code, *parts):
    return hmac.new(code.encode(), "|".join(parts).encode(), hashlib.sha256).hexdigest()


def printable(text):
    """Not paired yet, so do not let whatever answered write escape codes to the terminal."""
    return "".join(c for c in str(text) if c.isprintable())[:200]


NOT_FOUND = """Could not find the phone. Check that:
  - Mobile Computer Use is open on the phone, showing the pairing code
  - it is switched on in Settings > Accessibility
  - the phone and this computer are on the same Wi-Fi (not a guest network or VPN)
  - macOS lets this terminal use the network: System Settings > Privacy & Security > Local Network"""
BY_ADDRESS = f"Or give the address shown in the app, for example: {PAIR} 192.168.1.20"


def parse_address(text):
    try:
        url = urlsplit(text if "//" in text else "//" + text)
        host, port = url.hostname, url.port or PORT
        host.encode("idna")
        return host, port
    except (ValueError, AttributeError):
        raise BridgeError(f"'{printable(text)}' is not an address. It should look like 192.168.1.20")


def find_phone(address):
    """The (host, port) to pair with."""
    if address:
        found = [("", *parse_address(address))]
    elif can_discover():
        print("Looking for the phone...", flush=True)
        found = list(discover(4))
    else:
        raise BridgeError("This computer cannot search for the phone. Give the address shown in the app, "
                          f"for example: {PAIR} 192.168.1.20")
    reachable = {}
    for name, host, port in found:
        with contextlib.suppress(OSError):
            conn = Connection(host, port, None, 5)
            conn.connect()
            conn.close()
            reachable[host, port] = name
    if not reachable:
        raise BridgeError(NOT_FOUND + ("" if address else "\n" + BY_ADDRESS))
    if len(reachable) > 1:
        phones = "\n".join(f"  {host}:{port}  {printable(name)}" for (host, port), name in reachable.items())
        raise BridgeError(f"Found more than one phone:\n{phones}\nRun this again with the right address.")
    return next(iter(reachable))


def exchange(host, port, code):
    """Prove to the phone that we know its code, check that it knows it too, and return the config to save."""
    conn = Connection(host, port, None, 5)
    try:
        conn.connect()
        # Both proofs cover the certificate seen here, so nobody in between can pass them on.
        pin, nonce = conn.fingerprint, secrets.token_hex(16)
        status, body = conn.post("/pair", {"name": socket.gethostname(), "nonce": nonce,
                                           "proof": sign(code, "client", pin, nonce)}, 10)
    except (OSError, http.client.HTTPException):
        raise BridgeError("The connection to the phone dropped. Try again.")
    finally:
        conn.close()
    try:
        answer = json.loads(body)
        if status != 200:
            raise Refused(f"Not paired. The phone says: {printable(answer['error'])}")
        token, proof = str(answer["token"]), str(answer["proof"])
    except (ValueError, KeyError, TypeError):
        raise BridgeError(f"Not paired. The phone sent an unexpected answer (HTTP {status}). Is the app up to date?")
    if not re.fullmatch("[0-9a-f]{64}", token) or not hmac.compare_digest(
            proof.encode("utf-8", "replace"), sign(code, "server", pin, nonce, token).encode()):
        raise BridgeError("Not paired: what answered could not prove that it is your phone, so nothing was saved. "
                          "Someone may be interfering with this network. Try again on a Wi-Fi you trust.")
    return {"host": host, "port": port, "name": printable(answer.get("device") or "phone"), "fingerprint": pin,
            "token": token}


def claude_hint():
    """What is left to do in Claude Code."""
    script = str(SCRIPTS / "mcp.sh")
    add = f"claude mcp add -s user phone -- {shlex.quote(script)}"
    servers = read_json(Path(os.environ.get("CLAUDE_CONFIG_DIR") or Path.home()) / ".claude.json").get("mcpServers")
    current = servers.get("phone") if isinstance(servers, dict) else None
    if not current:
        return f"Now add it to Claude Code:\n  {add}"
    if isinstance(current, dict) and script in [current.get("command"), *(current.get("args") or [])]:
        return "Claude Code already knows it. In an open session, reconnect with /mcp."
    return f"Claude Code has another server called phone. Replace it with this one:\n  claude mcp remove -s user phone\n  {add}"


def pair(address=None):
    host, port = find_phone(address)
    for tries_left in (2, 1, 0):
        try:
            code = normalise(input("Code shown on the phone: "))
        except EOFError:
            raise BridgeError("No code given.")
        if len(code) != 12:
            print("The code has 12 letters and digits, like ABCD-EFGH-JKMN.")
            continue
        try:
            cfg = exchange(host, port, code)
            break
        except Refused as e:
            if not tries_left:
                raise
            print(e)
    else:
        raise BridgeError("Not paired.")
    write_json(CONFIG, cfg)
    print(f"Paired with {cfg['name']}.")
    phone = Phone()
    try:
        for method, params in (("initialize", {"protocolVersion": VERSIONS[0], "capabilities": {},
                                               "clientInfo": {"name": "pair", "version": "1"}}), ("tools/list", {})):
            remember(method, phone.rpc(cfg, {"jsonrpc": "2.0", "id": 1, "method": method, "params": params})["result"])
    except (BridgeError, KeyError):
        print("It did not answer a first request, though. Check it with: "
              f"{shlex.quote(str(SCRIPTS / 'mcp.sh'))} status")
    print(claude_hint())
    print(f"For the Muse app, see what to paste into it with:\n  {MUSE} setup")


def status():
    cfg = load_config()
    Phone().rpc(cfg, {"jsonrpc": "2.0", "id": 1, "method": "ping"})
    print(f"{cfg.get('name', 'The phone')} is paired and reachable at {cfg['host']}:{cfg['port']}.")


def main(args):
    if not args:
        return serve()
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(errors="replace")
    try:
        if args[0] == "pair" and len(args) <= 2:
            pair(*args[1:])
        elif args == ["status"]:
            status()
        elif args[0] == "tool":
            return tool(args[1:])
        else:
            print(__doc__, file=sys.stderr)
            return 2
        return 0
    except BridgeError as e:
        print(e, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
