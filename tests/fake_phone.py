"""A stand-in for the app on the phone: the same wire protocol, with a Calculator that works."""
import contextlib
import hashlib
import hmac
import json
import ssl
import subprocess
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSIONS = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"]
CODE = "7KQ20XWM41PZ"
TOKEN = "ab" * 32


def tool(name, /, **properties):
    return {"name": name, "description": f"{name} (fake)", "inputSchema": {"type": "object", "properties": properties}}


TOOLS = [tool("look", screenshot={"type": "boolean"}), tool("tap", id={"type": "integer"}), tool("open_app", name={"type": "string"}),
         tool("wait_for", text={"type": "string"}, timeout={"type": "integer"}), tool("release"),
         {**tool("tap_sensitive", id={"type": "integer"}, label={"type": "string"}, effect={"type": "string"}),
          "annotations": {"destructiveHint": True}}]


def make_cert(folder, name):
    """Returns (pem file, fingerprint)."""
    pem, key = folder / f"{name}.pem", folder / f"{name}.key"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                    "-days", "2", "-subj", "/CN=Mobile Computer Use", "-keyout", key, "-out", pem],
                   check=True, capture_output=True)
    der = ssl.PEM_cert_to_DER_cert(pem.read_text())
    pem.write_text(pem.read_text() + key.read_text())
    return pem, hashlib.sha256(der).hexdigest()


def sign(code, *parts):
    return hmac.new(code.encode(), "|".join(parts).encode(), hashlib.sha256).hexdigest()


class Calculator:
    KEYS = "7 8 9 ÷ 4 5 6 × 1 2 3 − 0 = AC +".split()

    def __init__(self):
        self.open, self.shown, self.first_id = False, "", 1

    def screen(self):
        self.first_id += 100  # ids change on every read
        if not self.open:
            return "App: com.google.android.apps.nexuslauncher\n[1] Calculator"
        keys = [f"[{self.first_id + i}] {k}" for i, k in enumerate(self.KEYS)]
        return "\n".join(["App: com.google.android.calculator", f"[{self.first_id + 50}] {self.shown or '0'} (input)", *keys])

    def tap(self, id):
        index = id - self.first_id
        if not self.open or not 0 <= index < len(self.KEYS):
            raise LookupError(f"Element {id} is not on the current screen.")
        key = self.KEYS[index]
        if key == "=":
            self.shown = str(eval(self.shown.translate(str.maketrans("÷×−", "/*-"))))  # only ever our own KEYS
        else:
            self.shown = "" if key == "AC" else self.shown + key
        return f"Tapped {key}"


class FakePhone(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, cert, port=0, **settings):
        pem, self.fingerprint = cert
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.load_cert_chain(pem)
        self.tokens, self.code, self.wrong_proofs = {TOKEN}, CODE, 0
        self.claims = self.fingerprint  # the certificate it says it has, for playing the man in the middle
        self.idle, self.delay, self.drop = 30, 0, None  # drop: method to hang up on, after reading it
        self.connections, self.requests, self.calls = 0, [], []
        self.calc = Calculator()
        self.__dict__.update(settings)
        super().__init__(("127.0.0.1", port), Handler)

    port = property(lambda self: self.server_address[1])

    def handle_error(self, *_):
        pass  # clients that hang up during the handshake

    def pair(self, body):
        if not self.code:
            return 403, {"error": "Open the pairing screen on the phone first."}
        if not hmac.compare_digest(body["proof"], sign(self.code, "client", self.claims, body["nonce"])):
            self.wrong_proofs += 1
            if self.wrong_proofs == 5:
                self.code = None
            return 403, {"error": "Wrong code."}
        token = hashlib.sha256(body["nonce"].encode()).hexdigest()
        proof = sign(self.code, "server", self.claims, body["nonce"], token)
        self.tokens, self.code = {token}, None
        return 200, {"token": token, "proof": proof, "device": "Pixel 7 é"}

    def rpc(self, method, params):
        """Returns {"result": ...} or {"error": ...}."""
        if method == "initialize":
            asked = params.get("protocolVersion")
            return {"result": {"protocolVersion": asked if asked in VERSIONS else VERSIONS[0],
                               "capabilities": {"tools": {}}, "serverInfo": {"name": "phone", "version": "1.0"},
                               "instructions": "Control the fake phone."}}
        if method == "tools/list":
            return {"result": {"tools": TOOLS}}
        if method == "ping":
            return {"result": {}}
        if method != "tools/call":
            return {"error": {"code": -32601, "message": "Method not found"}}
        name, args = params["name"], params.get("arguments") or {}
        if name not in [t["name"] for t in TOOLS]:
            return {"error": {"code": -32602, "message": f"Unknown tool: {name}"}}
        error = False
        try:
            done = ""
            if name == "open_app":
                self.calc.open, done = "calc" in args["name"].lower(), f"Opened {args['name']}"
            elif name in ("tap", "tap_sensitive"):
                done = self.calc.tap(args["id"])
            text = "Phone released" if name == "release" else f"{done}\n\n{self.calc.screen()}".strip()
        except LookupError as e:
            text, error = str(e), True
        shot = [{"type": "image", "mimeType": "image/jpeg", "data": "anBlZw=="}] if args.get("screenshot") else []
        return {"result": {"content": [{"type": "text", "text": text}, *shot], "isError": error}}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        self.timeout = self.server.idle
        self.request.settimeout(5)
        self.request = self.server.tls.wrap_socket(self.request, server_side=True)
        self.server.connections += 1
        super().setup()

    def finish(self):
        with contextlib.suppress(OSError):
            super().finish()
        self.request.close()

    def log_message(self, *_):
        pass

    def answer(self, status, body=None):
        data = b"" if body is None else json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.answer(405)

    do_DELETE = do_GET

    def do_POST(self):
        phone = self.server
        size = int(self.headers["Content-Length"])
        raw = self.rfile.read(size)
        if size > 1_000_000:
            return self.answer(413)
        phone.requests.append((self.path, self.headers["Authorization"], raw))
        body = json.loads(raw)
        if self.headers["Origin"]:
            return self.answer(403)
        if self.path == "/pair":
            return self.answer(*phone.pair(body))
        if (self.headers["Authorization"] or "").removeprefix("Bearer ") not in phone.tokens:
            return self.answer(401)
        if "id" not in body:
            return self.answer(202)
        if body["method"] == "tools/call":
            phone.calls.append(body["params"]["name"])
            time.sleep(phone.delay)
        if body["method"] == phone.drop:
            phone.drop = None
            self.close_connection = True
            return
        self.answer(200, {"jsonrpc": "2.0", "id": body["id"], **phone.rpc(body["method"], body.get("params") or {})})
