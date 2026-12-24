"""은행 3곳과 중계 서버를 실제 프로세스로 띄우고 끄는 도구. 표준 라이브러리만 쓴다."""
import json, os, pathlib, subprocess, time, urllib.error, urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
JAR = ROOT / "server" / "target" / "bank-roaming.jar"
BANKS = ["A", "B", "C"]
PORT = {"A": 8101, "B": 8102, "C": 8103, "HUB": 8100}
# 로컬 서버만 부르므로 시스템 프록시를 쓰지 않는다
_open = urllib.request.build_opener(urllib.request.ProxyHandler({})).open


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
        env = dict(os.environ, PORT=str(PORT[node]), BANK_ID=node, DB_NAME=f"{self.prefix}_{node.lower()}", ROAMING_DEV="true")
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
        path, body = ("/view", None) if node == "HUB" else ("/hub/ping", {})
        return http(node, path, body, 1) is not None

    def wait(self, nodes, limit=60):
        end = time.time() + limit
        while time.time() < end:
            if all(self.ready(n) for n in nodes):
                return
            time.sleep(0.1)
        raise RuntimeError(f"{nodes} 서버가 켜지지 않음. {self.logs} 로그 확인")

    def start_all(self):
        for n in PORT:
            self.start(n)
        self.wait(PORT)

    def stop_all(self):
        for n in PORT:
            self.kill(n)

    def block(self, bank, peers):
        http(bank, "/dev/block", peers)

    def reset(self, policy, pct, cap, customers):
        http("HUB", "/dev/reset", policy != "NONE")
        with ThreadPoolExecutor(3) as ex:
            list(ex.map(lambda b: http(b, "/dev/reset", {"policy": policy, "quotaPct": pct, "cap": cap, "customers": customers[b]}, 20), BANKS))
