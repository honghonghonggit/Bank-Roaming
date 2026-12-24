"""실제 서버 6개를 띄우고 결제를 흘리면서 A은행에 장애를 낸다. 시뮬레이터가 못 재는 전환 시간과 응답 시간을 잰다.

사용법: python lab/real.py [반복 횟수, 기본 5]
장애: KILL(프로세스 강제 종료), CUT_HUB(중계 서버와만 끊김), ISOLATE(다른 은행과도 끊김)
      KILL_HUB(중계 서버 한 대 강제 종료), KILL_BOTH(A은행과 중계 서버 한 대를 함께), CUT_ONE_HUB(중계 서버 한 대가 모두와 끊김),
      KILL_AB(A은행과 첫 번째 대행 은행을 함께)
"""
import csv, random, sys, threading, time
from cluster import BANKS, HUBS, ROOT, Cluster, http, order
from cluster import pay as send

POLICIES = [("NONE", 0, 0), ("FIXED", 0, 50_000), ("RESERVED", 30, 0), ("SNAPSHOT", 0, 0), ("HYBRID", 15, 50_000), ("ESCROW", 50, 100_000)]
FAULTS = ["KILL", "CUT_HUB", "ISOLATE"]
MORE_FAULTS = ["KILL_HUB", "KILL_BOTH", "CUT_ONE_HUB", "KILL_AB"]      # 승인 방식과 상관없는 장애라 예약 개선판으로만 잰다
RATE, WARM, OUTAGE, TAIL = 60, 4.0, 8.0, 3.0      # 초당 결제 수, 장애 전, 장애, 복구 뒤(초)


def q(xs, p):
    xs = sorted(xs)
    return round(xs[min(len(xs) - 1, int(len(xs) * p))], 1) if xs else ""


def check(accounts0):
    """서버들이 남긴 기록을 모아 돈이 맞는지 본다. 자바 쪽 검사기와 따로 만들었다."""
    # 서버마다 읽는 순간이 다르다. 한도를 다시 채우는 알림이 오가는 중에 읽으면 맞는 장부도 어긋나 보이므로,
    # 밀린 일이 없고 두 번 읽은 내용이 똑같을 때 검사한다. 20초 안에 멈추지 않으면 마지막에 읽은 것으로 검사한다.
    read, end = lambda: {n: http(n, "/dev/audit", timeout=20) for n in HUBS + BANKS}, time.time() + 20
    last, now = None, read()
    while time.time() < end and (now != last or any(a is None or a["open"] for a in now.values())):
        time.sleep(1.2)      # 한도를 채우는 주기(1초)보다 길게
        last, now = now, read()
    hubs, banks = [now[h] for h in HUBS], {b: now[b] for b in BANKS}
    bad = []
    fin = {}
    for h in hubs:
        for p in h["payments"]:
            if p["state"] == "OPEN":
                bad.append("OPEN")
            elif fin.setdefault(p["pid"], p) != p:
                bad.append("SPLIT_DECISION")
    for b in BANKS:
        d, others = banks[b], [x for x in BANKS if x != b]
        sums = {s["account"]: s["amount"] for s in d["sums"]}
        if d["disputes"]:
            bad.append("DISPUTE")
        if d["unbalanced"]:
            bad.append("UNBALANCED")
        if any(sums.get(a["id"], 0) != a["balance"] for a in d["accounts"]):
            bad.append("DRIFT")
        local = {p["pid"]: p["state"] for p in d["payments"]}
        approved = sum(p["amount"] for p in fin.values() if p["home"] == b and p["state"] == "APPROVED")
        if sum(accounts0[b].values()) - sum(a["balance"] for a in d["accounts"]) != approved:
            bad.append("CUSTOMER_TOTAL")
        for pid, p in fin.items():
            if p["home"] == b:
                want = {"DEBITED"} if p["authorizer"] == b else {"STANDIN"} if p["state"] == "APPROVED" else {None, "DECLINED", "CANCELLED"}
                if local.get(pid) not in want:
                    bad.append("STATE")
        if sums.get("CLEARING", 0) != sum(p["amount"] for p in fin.values() if p["authorizer"] == b):
            bad.append("CLEARING")
        for x in others:
            back = sum(s["amount"] for s in banks[x]["sums"] if s["account"] == f"DUE_FROM:{b}")
            if sums.get(f"DUE_TO:{x}", 0) + back != 0:
                bad.append("INTERBANK")
        if sum(a["held"] for a in d["accounts"]) != sum(r["amount"] for x in others for r in banks[x]["remaining"] if r["home"] == b):
            bad.append("QUOTA")
    return sorted(set(bad)), [e for h in hubs for e in h["log"]], fin


def trial(c, seed, policy, fault):
    r = random.Random(seed)
    # 이 실험은 전환 속도를 보는 것이라 잔액이 모자라 거절되는 일이 거의 없게 넉넉히 준다
    customers = {b: {f"{b}{i:03d}": 2_000_000 for i in range(100)} for b in BANKS}
    c.reset(*policy, customers)
    end = time.time() + 20
    while time.time() < end and any((http(b, "/dev/audit", timeout=10) or {"open": 1})["open"] for b in BANKS):
        time.sleep(0.3)
    time.sleep(1.5)
    rows, threads = [], []

    def pay(o, at, bank, first):
        time.sleep(max(0, t0 + at - time.time()))
        s = time.time()
        a = send(o, first)
        rows.append((at, bank, (time.time() - s) * 1000, a["status"] if a else "NONE", o["pid"]))

    total, n, at = WARM + OUTAGE + TAIL + (4 if fault.startswith("KILL") else 0), 0, 0.0
    while at < total:
        at += r.expovariate(RATE)
        b = r.choice(BANKS)
        threads.append(threading.Thread(target=pay, args=(order(f"r{n}", b, f"{b}{r.randrange(100):03d}", max(1000, round(9000 * r.lognormvariate(0, 0.8), -2))), at, b, r.randrange(3))))
        n += 1
    threading.stack_size(256 * 1024)
    t0 = time.time()      # 서명을 미리 다 만들어 둔 뒤에 시작한다
    for t in threads:
        t.start()
    time.sleep(max(0, t0 + WARM - time.time()))
    victims = {"KILL": ["A"], "KILL_HUB": ["H1"], "KILL_BOTH": ["A", "H1"], "KILL_AB": ["A", "B"]}.get(fault, [])
    for v in victims:
        c.kill(v)
    if fault == "CUT_ONE_HUB":
        c.block("H1", [*BANKS, "H2", "H3"])
    elif not victims:
        c.block("A", HUBS if fault == "CUT_HUB" else [*HUBS, "B", "C"])
    down = time.time() - t0
    time.sleep(max(0, t0 + down + OUTAGE - time.time()))
    for v in victims:
        c.start(v)
    c.wait(victims)
    if not victims:
        c.block("H1" if fault == "CUT_ONE_HUB" else "A", [])
    up, up_ms = time.time() - t0, time.time() * 1000
    for t in threads:
        t.join()
    settled, end = False, time.time() + 60
    while time.time() < end and not settled:
        audits = [http(b, "/dev/audit", timeout=10) for b in BANKS + HUBS]
        settled = all(a and a["open"] == 0 for a in audits)
        time.sleep(0.3)
    bad, log, fin = check(customers)
    if any(x[3] != "NONE" and fin[x[4]]["state"] != x[3] for x in rows if x[4] in fin):
        bad.append("ANSWER_MISMATCH")
    if not settled:
        bad.append("NOT_SETTLED")
    back = [e["at_ms"] for e in log if e["bank"] == "A" and e["state"] == "UP" and e["at_ms"] > up_ms - 1500]
    a_out = [x for x in rows if x[1] == "A" and down + 0.05 < x[0] < up]
    ok = [x for x in a_out if x[3] == "APPROVED"]
    first = [x for x in ok if x[0] < down + 2]
    normal = [x[2] for x in rows if x[0] < down - 0.5]
    others = [x for x in rows if x[1] == "C" and down < x[0] < up]
    return {
        "policy": policy[0], "fault": fault, "seed": seed, "payments": len(rows), "no_answer": sum(x[3] == "NONE" for x in rows),
        "outage_a": len(a_out), "outage_a_ok": len(ok), "outage_c": len(others), "outage_c_ok": sum(x[3] == "APPROVED" for x in others),
        # 장애 뒤 처음 들어온 A은행 고객 결제가 승인되기까지 걸린 시간
        "first_ok_ms": round(min(((x[0] - down) * 1000 + x[2] for x in first), default=-1)),
        "normal_p50": q(normal, .5), "normal_p99": q(normal, .99),
        "outage_p50": q([x[2] for x in ok], .5), "outage_p99": q([x[2] for x in ok], .99),
        "recover_ms": round(max(0, back[-1] - up_ms)) if back else 0, "violations": "|".join(bad),
    }


if __name__ == "__main__":
    reps = int(sys.argv[1]) if len(sys.argv) > 1 else 5
    c, out = Cluster("lab"), []
    try:
        c.start_all()
        trial(c, 1, POLICIES[-1], "KILL_HUB")      # 막 켠 자바는 느리다. 한 번 돌려 몸을 풀고 결과는 버린다
        # 시간이 지나며 서버가 빨라지는 영향이 한 방식에 몰리지 않게 반복마다 순서를 섞는다
        for rep in range(reps):
            jobs = [(p, f) for p in POLICIES for f in FAULTS] + [(POLICIES[-1], f) for f in MORE_FAULTS]
            random.Random(rep).shuffle(jobs)
            for p, f in jobs:
                row = trial(c, 1000 + rep, p, f)
                out.append(row)
                print(row, flush=True)
    finally:
        c.stop_all()
    path = ROOT / "results" / "real.csv"
    with open(path, "w", newline="") as fp:
        w = csv.DictWriter(fp, out[0].keys())
        w.writeheader()
        w.writerows(out)
