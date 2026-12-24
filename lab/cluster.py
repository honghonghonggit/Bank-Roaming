"""은행 3곳과 중계 서버 3대를 실제 프로세스로 띄우고 끄는 도구."""
import base64, functools, hashlib, json, os, pathlib, subprocess, time, urllib.error, urllib.request
from concurrent.futures import ThreadPoolExecutor
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec

ROOT = pathlib.Path(__file__).resolve().parent.parent
JAR = ROOT / "server" / "target" / "bank-roaming.jar"
KEYS = ROOT / ".run" / "keys"
BANKS = ["A", "B", "C"]
HUBS = ["H1", "H2", "H3"]
PORT = {"A": 8101, "B": 8102, "C": 8103, "H1": 8100, "H2": 8110, "H3": 8120}
# 로컬 서버만 부르므로 시스템 프록시를 쓰지 않는다
_open = urllib.request.build_opener(urllib.request.ProxyHandler({})).open


def sign(key, text):
    return base64.b64encode(key.sign(text.encode(), ec.ECDSA(hashes.SHA256()))).decode()


def public(key):
    return base64.b64encode(key.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)).decode()


@functools.cache
def customer_key(customer):
    """가상 고객의 휴대폰에 든 개인키 역할. 시험에서 다시 만들 수 있게 이름으로 정한다. 실제로 이렇게 만들면 안 된다."""
    return ec.derive_private_key(int.from_bytes(hashlib.sha256(("dev-" + customer).encode()).digest()) >> 1, ec.SECP256R1())


def order(pid, home, customer, amount):
    """고객이 서명한 결제."""
    amount = int(amount)
    return {"pid": pid, "home": home, "customer": customer, "amount": amount,
            "sig": sign(customer_key(customer), f"pay|{pid}|{home}|{customer}|{amount}")}


def server_keys():
    """은행과 중계 서버가 서로를 확인할 키. 레포에 올리지 않고 처음 띄울 때 만든다."""
    KEYS.mkdir(parents=True, exist_ok=True)
    for n in PORT:
        if not (KEYS / f"{n}.key").exists():
            k = ec.generate_private_key(ec.SECP256R1())
            (KEYS / f"{n}.pub").write_text(public(k))
            (KEYS / f"{n}.key").write_text(base64.b64encode(k.private_bytes(ser.Encoding.DER, ser.PrivateFormat.PKCS8, ser.NoEncryption())).decode())


def http(node, path, body=None, timeout=3.0):
    """정상 답이면 내용을, 아니면 None을 준다."""
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{PORT[node]}{path}", data, {"Content-Type": "application/json"})
    try:
        with _open(req, timeout=timeout) as r:
            return json.loads(r.read())
    except (OSError, urllib.error.URLError, ValueError):
        return None


def pay(o, first=0, limit=20.0, wait=8.0):
    """가게가 하는 일. 답이 없거나 결과를 모른다고 하면 같은 번호로 다음 중계 서버에 다시 보낸다. 끝내 모르면 None."""
    end, n = time.time() + limit, first
    while time.time() < end:
        a = http(HUBS[n % len(HUBS)], "/payments", o, wait)
        if a:
            return a
        n += 1
        if (n - first) % len(HUBS) == 0:
            time.sleep(0.3)
    return None


class Cluster:
    def __init__(self, db_prefix="roaming"):
        self.prefix = db_prefix
        self.procs = {}
        self.policy = "ESCROW,50,100000"
        self.logs = ROOT / ".run"
        self.logs.mkdir(exist_ok=True)

    def start(self, node):
        if node in self.procs and self.procs[node].poll() is None:
            return
        env = dict(os.environ, PORT=str(PORT[node]), BANK_ID=node, HUB_ID=node, DB_NAME=f"{self.prefix}_{node.lower()}", ROAMING_DEV="true", ROAMING_POLICY=self.policy, KEY_DIR=str(KEYS))
        log = open(self.logs / f"{node}.log", "a")
        self.procs[node] = subprocess.Popen(
            ["java", "-Xmx256m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-jar", str(JAR), "--role=" + ("hub" if node in HUBS else "bank")],
            env=env, stdout=log, stderr=log)

    def kill(self, node):
        """정리할 틈을 주지 않고 바로 끈다(kill -9)."""
        p = self.procs.get(node)
        if p and p.poll() is None:
            p.kill()
            p.wait()

    def ready(self, node):
        return http(node, "/view", None, 1) is not None

    def wait(self, nodes, limit=60):
        end = time.time() + limit
        while time.time() < end:
            if all(self.ready(n) for n in nodes):
                return
            time.sleep(0.1)
        raise RuntimeError(f"{nodes} 서버가 켜지지 않음. {self.logs} 로그 확인")

    def start_all(self):
        server_keys()
        for n in PORT:
            self.start(n)
        self.wait(PORT)

    def stop_all(self):
        for n in PORT:
            self.kill(n)

    def block(self, node, peers):
        http(node, "/dev/block", peers)

    def reset(self, policy, pct, cap, customers, rest=3):
        # 앞 실험의 결제나 한도 알림이 비운 DB에 섞여 들면 장부가 틀린 것처럼 보인다.
        # 한도 채우기를 멈추고 밀린 일이 끝나기를 기다린 뒤, 오가던 메시지가 모두 끝날 만큼 쉬고 한 번 더 비운다.
        for b in BANKS:
            http(b, "/dev/policy", {"policy": "NONE", "quotaPct": 0, "cap": 0, "customers": {}, "keys": {}})
        end = time.time() + 5
        while time.time() < end and any((http(b, "/dev/audit", timeout=10) or {"open": 1})["open"] for b in BANKS):
            time.sleep(0.2)
        if rest:
            self._clear("NONE", 0, 0, {b: {} for b in BANKS})
            time.sleep(rest)
        self.policy = f"{policy},{pct},{cap}"      # 껐다 켜도 같은 방식으로 뜬다
        self._clear(policy, pct, cap, customers)

    def _clear(self, policy, pct, cap, customers):
        for h in HUBS:
            http(h, "/dev/reset", {"roaming": policy != "NONE", "gate": policy in ("FIXED", "SNAPSHOT", "HYBRID")}, 20)
        keys = {b: {c: public(customer_key(c)) for c in customers[b]} for b in BANKS}
        with ThreadPoolExecutor(3) as ex:
            list(ex.map(lambda b: http(b, "/dev/reset", {"policy": policy, "quotaPct": pct, "cap": cap, "customers": customers[b], "keys": keys[b]}, 20), BANKS))
