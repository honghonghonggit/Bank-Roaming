"""위조와 재전송을 실제 서버에 보낸다. 거절 답을 받는 것뿐 아니라 고객 잔액이 그대로인지까지 본다.

사용법: python lab/forge.py [공격마다 시도 횟수, 기본 20]
"""
import base64, csv, hashlib, json, sys, time, urllib.error, urllib.request
from cryptography.hazmat.primitives import serialization as ser
from cluster import BANKS, HUBS, KEYS, PORT, ROOT, Cluster, _open, customer_key, http, order, sign
from cluster import pay as send_pay

START = 1_000_000


def bank_key(n):
    return ser.load_der_private_key(base64.b64decode((KEYS / f"{n}.key").read_text()), None)


def send(to, path, body, signer=None, claim=None, age=0, tamper=None):
    """은행이 보내는 요청을 흉내 낸다. 응답 코드와 내용을 준다."""
    data, t = json.dumps(body).encode(), str(int(time.time() * 1000) - age)
    h = {"Content-Type": "application/json"}
    if signer:
        h |= {"X-From": claim or signer, "X-Time": t,
              "X-Sig": sign(bank_key(signer), f"req|{claim or signer}|{to}|{path}|{t}|{hashlib.sha256(data).hexdigest()}")}
    try:
        with _open(urllib.request.Request(f"http://127.0.0.1:{PORT[to]}{path}", tamper or data, h), timeout=5) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, None


def pay(o):
    return (send_pay(o) or {}).get("status")


def balance(bank, customer):
    return next(a["balance"] for a in http(bank, "/view")["accounts"] if a["id"] == customer)


def advice(pid, customer, amount, sig, kind="APPROVE"):
    return {"seq": 1, "pid": pid, "kind": kind, "customer": customer, "amount": amount, "quota": 0, "sig": sig}


# 각 공격은 (공격 뒤 있어야 할 잔액 변화)를 돌려준다. 공격이 통했다면 실제 변화가 이와 다르다.
def no_signature(i, c):
    pay(dict(order(f"a{i}", "A", c, 5000), sig=None)); return 0

def raised_amount(i, c):
    pay(dict(order(f"b{i}", "A", c, 1000), amount=9000)); return 0

def other_customer(i, c):
    o = order(f"c{i}", "A", c, 5000)
    pay(dict(o, sig=sign(customer_key("A999"), f"pay|c{i}|A|{c}|5000"))); return 0

def replay_order(i, c):
    o = order(f"d{i}", "A", c, 1000)
    for _ in range(3): pay(o)
    return -1000

def reuse_pid(i, c):
    pay(order(f"e{i}", "A", c, 1000))
    if pay(order(f"e{i}", "A", c, 9000)) == "APPROVED": return None      # 큰 금액이 승인됐다는 답을 받으면 뚫린 것
    return -1000

def unsigned_bank(i, c):
    send("A", "/peer/advices", {"from": "B", "items": [advice(f"f{i}", c, 5000, None)]}); return 0

def pretend_other_bank(i, c):
    # 진짜 고객 서명까지 손에 넣은 C은행이 B은행 행세를 한다
    o = order(f"g{i}", "A", c, 5000)
    body = {"from": "B", "items": [advice(o["pid"], c, 5000, o["sig"])]}
    send("A", "/peer/advices", body, "C"); send("A", "/peer/advices", body, "C", claim="B"); return 0

def bank_as_hub(i, c):
    o = order(f"h{i}", "A", c, 1000); pay(o)
    send("A", "/hub/cancel", {"pid": o["pid"], "home": "A"}, "B", claim="H1"); return -1000

def invented_advice(i, c):
    # 진짜 B은행이 자기 키로 서명했지만 고객은 결제한 적이 없다
    send("A", "/peer/advices", {"from": "B", "items": [advice(f"j{i}", c, 5000, "AAAA")]}, "B"); return 0

def standin_cancels_home(i, c):
    o = order(f"k{i}", "A", c, 1000); pay(o)
    send("A", "/peer/advices", {"from": "B", "items": [advice(o["pid"], c, 1000, o["sig"], "CANCEL")]}, "B"); return -1000

def old_request(i, c):
    o = order(f"l{i}", "A", c, 5000)
    send("A", "/peer/debit", o, "B", age=60_000); return 0

def tampered_body(i, c):
    o, o2 = order(f"m{i}", "A", c, 1000), order(f"n{i}", "A", c, 5000)
    send("A", "/peer/debit", o, "B", tamper=json.dumps(o2).encode()); return 0


def cash_then_shop(i, c):
    # 창구에서 찾은 돈의 번호로 가게에서 또 결제한다. 돈이 한 번만 빠지면 현금과 물건을 모두 가져간 것이다
    o = order(f"o{i}", "A", c, 1000)
    http("A", "/direct/pay", o); return -2000 if pay(o) == "APPROVED" else -1000

def bank_writes_decision(i, c):
    # B은행이 중계 서버인 척 "거절로 확정됐다"고 적어 진짜 결제를 막으려 한다
    o = order(f"q{i}", "A", c, 1000)
    for h in HUBS:
        send(h, "/hubs/learn", {"order": o, "value": {"status": "DECLINED", "authorizer": None, "reason": "X", "cancels": "A"}}, "B", claim="H2" if h == "H1" else "H1")
    pay(o); return -1000

def borrow_without_customer(i, c):
    # C은행이 고객 서명 없이 B은행의 한도를 빌려 가려 한다
    code, got = send("B", "/peer/lend", {"order": dict(order(f"s{i}", "A", c, 5000), sig="AAAA"), "want": 5000}, "C")
    return None if got else 0


CASES = [("서명 없는 결제", no_signature), ("서명 뒤 금액을 올림", raised_amount), ("다른 고객의 키로 서명", other_customer), ("같은 결제를 세 번 보냄", replay_order),
         ("결제 번호를 다른 금액에 다시 씀", reuse_pid), ("서명 없는 은행 요청", unsigned_bank), ("C은행이 B은행 행세", pretend_other_bank), ("B은행이 중계 서버 행세", bank_as_hub),
         ("B은행이 없는 결제를 지어냄", invented_advice), ("B은행이 A은행의 결제를 취소", standin_cancels_home), ("1분 전 요청을 다시 보냄", old_request), ("서명한 요청의 본문을 바꿈", tampered_body),
         ("창구에서 찾은 번호로 가게에서 또 결제", cash_then_shop), ("B은행이 중계 서버인 척 결과를 지어냄", bank_writes_decision), ("고객 서명 없이 한도를 빌림", borrow_without_customer)]

if __name__ == "__main__":
    n = int(sys.argv[1]) if len(sys.argv) > 1 else 20
    c, out = Cluster("lab"), []
    try:
        c.start_all()
        c.reset("ESCROW", 50, 100_000, {b: {f"{b}{i:03d}": START for i in range(n)} for b in BANKS})
        time.sleep(3)
        # 정상 요청이 통하는지 먼저 본다. 모두 거절하는 서버도 아래 시험은 통과하기 때문이다
        good = sum(pay(order(f"ok{i}", "A", f"A{i:03d}", 1000)) == "APPROVED" for i in range(n))
        c.kill("A"); time.sleep(2.5)
        down = sum(pay(order(f"down{i}", "A", f"A{i:03d}", 1000)) == "APPROVED" for i in range(n))
        bad_down = sum(pay(dict(order(f"bad{i}", "A", f"A{i:03d}", 1000), amount=9000)) == "APPROVED" for i in range(n))
        c.start("A"); c.wait(["A"]); time.sleep(3)
        out += [{"case": "정상 결제", "tries": n, "through": good, "expect": n}, {"case": "A은행이 꺼진 동안 정상 결제", "tries": n, "through": down, "expect": n},
                {"case": "A은행이 꺼진 동안 금액을 올린 결제", "tries": n, "through": bad_down, "expect": 0}]
        for name, f in CASES:
            hit = 0
            for i in range(n):
                who = f"A{i:03d}"
                before, want = balance("A", who), f(i, who)
                hit += want is None or balance("A", who) - before != want
            out.append({"case": name, "tries": n, "through": hit, "expect": 0})
    finally:
        c.stop_all()
    for r in out:
        print(r)
    with open(ROOT / "results" / "forge.csv", "w", newline="", encoding="utf-8") as fp:
        w = csv.DictWriter(fp, out[0].keys())
        w.writeheader()
        w.writerows(out)
