"""은행 3곳과 중계 서버를 실제 프로세스로 띄우고 끄는 도구."""
import base64, functools, hashlib, json, os, pathlib, subprocess, time, urllib.error, urllib.request
from concurrent.futures import ThreadPoolExecutor
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec

ROOT = pathlib.Path(__file__).resolve().parent.parent
JAR = ROOT / "server" / "target" / "bank-roaming.jar"
KEYS = ROOT / ".run" / "keys"
BANKS = ["A", "B", "C"]
PORT = {"A": 8101, "B": 8102, "C": 8103, "HUB": 8100}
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


class Cluster:
    def __init__(self, db_prefix="roaming"):
        self.prefix = db_prefix
        self.procs = {}
        self.logs = ROOT / ".run"
        self.logs.mkdir(exist_ok=True)

    def start(self, node):
        if node in self.procs and self.procs[node].poll() is None:
            return
        env = dict(os.environ, PORT=str(PORT[node]), BANK_ID=node, DB_NAME=f"{self.prefix}_{node.lower()}", ROAMING_DEV="true", KEY_DIR=str(KEYS))
        log = open(self.logs / f"{node}.log", "a")
        self.procs[node] = subprocess.Popen(
            ["java", "-Xmx256m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-jar", str(JAR), "--role=" + ("hub" if node == "HUB" else "bank")],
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

    def block(self, bank, peers):
        http(bank, "/dev/block", peers)

    def reset(self, policy, pct, cap, customers):
        http("HUB", "/dev/reset", {"roaming": policy != "NONE", "gate": policy in ("FIXED", "SNAPSHOT", "HYBRID")})
        keys = {b: {c: public(customer_key(c)) for c in customers[b]} for b in BANKS}
        with ThreadPoolExecutor(3) as ex:
            list(ex.map(lambda b: http(b, "/dev/reset", {"policy": policy, "quotaPct": pct, "cap": cap, "customers": customers[b], "keys": keys[b]}, 20), BANKS))
