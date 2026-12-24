"""시연 화면. 은행 서버를 실제로 끄고 켜면서 결제가 이어지는 것을 보여 준다.

사용법: python lab/demo.py  → 브라우저에서 http://localhost:9000
"""
import json, os, random, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from concurrent.futures import ThreadPoolExecutor
from cluster import BANKS, HUBS, ROOT, Cluster, http, order
from cluster import pay as send

CUSTOMERS = {b: {f"{b}{i:03d}": 300_000 for i in range(6)} for b in BANKS}
POLICIES = {"RESERVED": (30, 0), "SNAPSHOT": (0, 0), "HYBRID": (15, 50_000), "ESCROW": (50, 100_000), "NONE": (0, 0)}
FONTS = {f"/fonts/{f.name}": f for f in (ROOT / "web" / "fonts").glob("*.woff2")}
cluster = Cluster("demo")
state = {"auto": False, "policy": "ESCROW", "power": {b: "on" for b in BANKS}, "cut": {b: False for b in BANKS}}
last = {b: {"accounts": [], "entries": [], "due": [], "unsent": 0} for b in BANKS}
tally = {"tried": 0, "ok": 0, "standin": 0}
lock = threading.Lock()
pool = ThreadPoolExecutor(16)


def pay(bank, customer, amount):
    o = order("m" + uuid.uuid4().hex[:10], bank, customer, amount)      # 고객 휴대폰이 서명하는 자리
    during = state["power"][bank] != "on" or state["cut"][bank]
    r = send(o, random.randrange(3), 10) or {"status": "DECLINED", "reason": "NO_ANSWER", "authorizer": None}
    if during:
        with lock:
            tally["tried"] += 1
            tally["ok"] += r["status"] == "APPROVED"
    return dict(r, **o)


def auto():
    while True:
        time.sleep(0.45)
        if state["auto"]:
            b = random.choice(BANKS)
            pool.submit(pay, b, random.choice(list(CUSTOMERS[b])), random.randrange(20, 160) * 100)


def reset(policy):
    pct, cap = POLICIES[policy]
    state["policy"] = policy
    cluster.reset(policy, pct, cap, CUSTOMERS)
    tally.update(tried=0, ok=0, standin=0)


def power_on(b):
    cluster.start(b)
    cluster.wait([b])
    http(b, "/dev/policy", dict(zip(("policy", "quotaPct", "cap"), (state["policy"], *POLICIES[state["policy"]])), customers={}, keys={}))
    state["power"][b] = "on"


def snapshot():
    def one(b):
        v = http(b, "/view", timeout=0.8) if state["power"][b] == "on" else None
        if v:
            last[b] = v
        return dict(last[b], power=state["power"][b], cut=state["cut"][b])
    views = dict(zip(BANKS, pool.map(one, BANKS)))
    due = lambda b, key: sum(d["amount"] for d in views[b]["due"] if d["account"] == key)
    # 대행 은행이 받을 돈과 원 은행이 줄 돈의 차이. 원 은행이 꺼져 있는 동안 벌어지고 복구되면 0이 된다
    gaps = {b: -due(BANKS[(i + 1) % 3], f"DUE_FROM:{b}") - due(b, f"DUE_TO:{BANKS[(i + 1) % 3]}") for i, b in enumerate(BANKS)}
    return {"hub": next((v for v in (http(h, "/view", timeout=0.8) for h in HUBS) if v), None), "banks": views, "gaps": gaps, "auto": state["auto"], "policy": state["policy"], "tally": tally}


def act(path, q):
    b = q.get("bank")
    if b is not None and b not in BANKS:
        return {"error": "bank"}
    if path == "/api/pay":
        return pay(b, q["customer"], int(q["amount"]))
    if path == "/api/direct":
        return http(b, "/direct/pay", order("d" + uuid.uuid4().hex[:10], b, q["customer"], q["amount"])) or {"status": "DECLINED", "reason": "NO_ANSWER"}
    if path == "/api/kill":
        state["power"][b] = "off"
        cluster.kill(b)
        state["cut"][b] = False
    elif path == "/api/start" and state["power"][b] == "off":
        state["power"][b] = "booting"
        pool.submit(power_on, b)
    elif path == "/api/cut":
        cluster.block(b, [*HUBS, *[x for x in BANKS if x != b]] if q["on"] else [])
        state["cut"][b] = bool(q["on"])
    elif path == "/api/auto":
        state["auto"] = bool(q["on"])
    elif path == "/api/reset" and q["policy"] in POLICIES and all(v == "on" for v in state["power"].values()):
        state["cut"] = {x: False for x in BANKS}
        reset(q["policy"])
    return {"ok": True}


class Handler(BaseHTTPRequestHandler):
    def send(self, body, kind="application/json"):
        self.send_response(200)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/api/state":
            self.send(json.dumps(snapshot()).encode())
        elif self.path == "/":
            self.send((ROOT / "web" / "index.html").read_bytes(), "text/html")
        elif self.path in FONTS:
            self.send(FONTS[self.path].read_bytes(), "font/woff2")
        else:
            self.send_error(404)

    def do_POST(self):
        q = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        try:
            self.send(json.dumps(act(self.path, q)).encode())
        except (KeyError, ValueError):
            self.send_error(400)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    print("은행 서버를 켜는 중입니다(10~30초)")
    cluster.start_all()
    reset("ESCROW")
    threading.Thread(target=auto, daemon=True).start()
    host = os.environ.get("DEMO_HOST", "127.0.0.1")
    print("준비 끝. http://localhost:9000 을 여세요. 끝낼 때는 Ctrl+C")
    try:
        ThreadingHTTPServer((host, 9000), Handler).serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        cluster.stop_all()
