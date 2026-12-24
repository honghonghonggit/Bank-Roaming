"""results/*.csv로 docs/RESULTS.md와 README의 결과 부분을 만든다. 수치를 손으로 옮기지 않기 위한 것이다."""
import csv, pathlib, random, statistics
from collections import OrderedDict

ROOT = pathlib.Path(__file__).resolve().parent.parent
NAME = {"NONE": "대행 없음", "FIXED": "고정 금액(잔액 안 봄)", "RESERVED": "예약 한도", "SNAPSHOT": "마지막 잔액", "HYBRID": "혼합", "LEASE": "혼합 개선판"}
FAULT = {"CRASH": "은행이 꺼짐", "CUT_HUB": "중계 서버와만 끊김", "ISOLATE": "다른 은행과도 끊김", "KILL": "은행이 꺼짐"}


def load(name, key="label"):
    g = OrderedDict()
    for r in csv.DictReader(open(ROOT / "results" / name, encoding="utf-8")):
        g.setdefault(r[key], []).append(r)
    return g


def s(rows, k):
    return sum(float(r[k]) for r in rows)


def pct(rows, a, b):
    d = s(rows, b)
    return 100 * s(rows, a) / d if d else 0


def ci(rows, a, b, n=1000):
    """시드 단위로 다시 뽑은 95% 구간."""
    rnd, pairs = random.Random(1), [(float(r[a]), float(r[b])) for r in rows]
    v = []
    for _ in range(n):
        p = rnd.choices(pairs, k=len(pairs))
        v.append(100 * sum(x for x, _ in p) / max(1, sum(y for _, y in p)))
    v.sort()
    return f"{v[int(n * .025)]:.1f}~{v[int(n * .975)]:.1f}"


def diff_ci(x, y, a, b, n=1000):
    """같은 시드끼리 짝지은 승인율 차이(%p)와 95% 구간."""
    rnd, idx, v = random.Random(1), range(len(x)), []
    d = lambda ids: pct([x[i] for i in ids], a, b) - pct([y[i] for i in ids], a, b)
    for _ in range(n):
        v.append(d(rnd.choices(idx, k=len(x))))
    v.sort()
    return f"{d(idx):.1f}%p (95% 구간 {v[int(n * .025)]:.1f}~{v[int(n * .975)]:.1f})"


def small(x):
    """0이 아닌데 0.00%로 보이는 일을 막는다."""
    return "0.01% 미만" if 0 < x < 0.01 else f"{x:.2f}%" if x else "0%"


def won(n):
    return f"{round(n):,}원"


def table(head, rows):
    return "\n".join(["| " + " | ".join(head) + " |", "|" + "---|" * len(head)] + ["| " + " | ".join(map(str, r)) + " |" for r in rows])


def bad(rows):
    return sum(int(r["violationCount"]) > 0 for r in rows)


main, attack, abl, sweep, real = load("sim-main.csv"), load("sim-attack.csv"), load("sim-ablation.csv"), load("sim-sweep.csv"), load("real.csv", "policy")
seeds, aseeds = len(next(iter(main.values()))), len(next(iter(attack.values())))
total_runs = sum(len(v) for g in (main, attack, sweep) for v in g.values())
total_bad = sum(bad(v) for g in (main, attack, sweep) for v in g.values())
total_pays = sum(s(v, "outagePays") + s(v, "normalPays") for g in (main, attack, sweep) for v in g.values())
loss = lambda rows: pct(rows, "attackLoss", "attackBalance")

short = table(["승인 방식", "장애 중 결제 승인율", "평소 묶이는 돈", "이중 사용 공격 손실", "공격 실험에서 고객 1명 최대 초과 지출"], [
    [("**" + NAME[p] + "**") if p == "LEASE" else NAME[p], f"{pct(r, 'outageApproved', 'outageAffordable'):.1f}%", f"{s(r, 'tiedPct') / len(r):.1f}%",
     small(loss(attack[p])), won(max(float(x['maxOverdraft']) for x in attack[p]))] for p, r in main.items()])

m = table(["승인 방식", "장애 중 승인율 (95% 구간)", "평소 승인율", "창구 출금 성공률", "묶인 돈", "초과 지출 합계", "초과 지출 고객", "복구 뒤 전환(평균)", "돈이 틀린 실험"], [
    [NAME[p], f"{pct(r, 'outageApproved', 'outageAffordable'):.1f}% ({ci(r, 'outageApproved', 'outageAffordable')})", f"{pct(r, 'normalApproved', 'normalAffordable'):.1f}%",
     f"{pct(r, 'directApproved', 'directAffordable'):.1f}%", f"{s(r, 'tiedPct') / len(r):.1f}%", won(s(r, "overdraft")), f"{int(s(r, 'overdraftCustomers'))}명",
     f"{s(r, 'recoverMsSum') / max(1, s(r, 'recovers')) / 1000:.1f}초", f"{bad(r)}/{len(r)}"] for p, r in main.items()])

types = ["CRASH", "CUT_HUB", "ISOLATE"]
sub = lambda r, t: [x for x in r if x["attackType"] == t]
a = table(["승인 방식"] + [FAULT[t] for t in types] + ["전체", "고객 1명 최대(일반 고객 포함)", "돈이 틀린 실험"], [
    [NAME[p]] + [small(loss(sub(r, t))) for t in types] + [small(loss(r)), won(max(float(x["maxOverdraft"]) for x in r)), f"{bad(r)}/{len(r)}"] for p, r in attack.items()])

kinds = lambda rows: ", ".join(sorted({k for r in rows for k in r["violationKinds"].split("|") if k})) or "-"
b = table(["승인 방식", "끈 안전장치", "돈이 틀린 실험", "초과 지출 합계", "잡힌 오류 종류"], [
    [NAME[k.split("/")[0]], k.split("/")[1], f"{bad(r)}/{len(r)}", won(s(r, "overdraft")), kinds(r)] for k, r in abl.items()])


def label(k):
    p = k.split("-")
    if p[0] == "RESERVED":
        return f"예약 한도 {p[1]}%"
    if p[0] in ("HYBRID", "LEASE"):
        return f"{NAME[p[0]]} {p[1]}% + {int(p[2])}천원"
    return f"고정 금액 {p[1]}천원" if p[0] == "FIXED" else NAME[p[0]]


w = table(["설정", "장애 중 승인율", "평소 승인율", "묶인 돈", "초과 지출 합계"], [
    [label(k), f"{pct(r, 'outageApproved', 'outageAffordable'):.1f}%", f"{pct(r, 'normalApproved', 'normalAffordable'):.1f}%", f"{s(r, 'tiedPct') / len(r):.1f}%", won(s(r, "overdraft"))] for k, r in sweep.items()])

med = lambda rows, k: statistics.median([float(x[k]) for x in rows if x[k] not in ("", "-1")] or [0])
rr = []
for p in NAME:
    rows = real[p]
    for t in ["KILL", "CUT_HUB", "ISOLATE"]:
        x = [i for i in rows if i["fault"] == t]
        none = p == "NONE"
        rr.append([NAME[p], FAULT[t], f"{pct(x, 'outage_a_ok', 'outage_a'):.1f}%", "승인 없음" if none else f"{med(x, 'first_ok_ms'):.0f}ms", f"{med(x, 'normal_p50'):.0f} / {med(x, 'normal_p99'):.0f}ms",
                   "-" if none else f"{med(x, 'outage_p50'):.0f} / {med(x, 'outage_p99'):.0f}ms", f"{med(x, 'recover_ms') / 1000:.1f}초", f"{sum(bool(i['violations']) for i in x)}/{len(x)}"])
real_t = table(["승인 방식", "장애", "장애 중 A은행 승인율", "첫 승인까지", "평소 응답 중간값 / 상위 1%", "장애 중 응답", "복구 뒤 전환", "돈이 틀린 실험"], rr)
real_n = sum(len(v) for v in real.values())
real_bad = sum(bool(i["violations"]) for v in real.values() for i in v)
roam = lambda *f: [i for p in real if p != "NONE" for i in real[p] if i["fault"] in f]

(ROOT / "docs" / "RESULTS.md").write_text(f"""# 실험 결과

이 문서는 `scripts/make-results-doc.py`가 `results/`의 파일로 만든다. 손으로 고치지 않는다. 판정 기준은 [DESIGN.md](DESIGN.md#7-실험)에 있다.

## 1. 무작위 장애
시드 {seeds}개로 만든 결제와 장애를 {len(main)}가지 방식에 똑같이 넣었다. 승인율은 실제 잔액이 충분했던 결제만 센다.

{m}

- 혼합 개선판과 혼합은 평소 잔액의 15%를 떼어 두고 한도 밖 승인은 고객당 5만원까지, 예약 한도는 30%, 고정 금액은 5만원이다.
- "돈이 틀린 실험"은 복구 뒤 장부 검사에 하나라도 걸린 실험 수다. 초과 지출은 따로 센다. 단, 예약 한도에서 초과 지출이 나거나 혼합 계열에서 고객당 상한을 넘으면 틀린 것으로 본다.
- 같은 시드끼리 비교하면 장애 중 승인율은 혼합 개선판이 예약 한도보다 {diff_ci(main['LEASE'], main['RESERVED'], 'outageApproved', 'outageAffordable')} 높고, 마지막 잔액보다 {diff_ci(main['SNAPSHOT'], main['LEASE'], 'outageApproved', 'outageAffordable')} 낮다.

## 2. 이중 사용 공격
장애를 아는 고객이 가게 결제와 창구 출금으로 같은 돈을 두 번 쓰려고 한 실험이다. 시드 {aseeds}개이고, 손실률은 공격한 고객의 잔액 합계 대비 마이너스가 된 금액이다.

{a}

- 상한은 원 은행이 아직 모르는 금액에만 걸린다. 고정 금액은 잔액을 보지 않으므로 결과가 반영될 때마다 다시 승인해서, 한 고객의 손실이 5만원을 넘을 수 있다.
- 혼합 개선판은 공격한 고객에게서 난 손실이 {won(s(attack["LEASE"], "attackLoss"))}이다. 그래도 공격하지 않은 일반 고객 {int(s(attack["LEASE"], "overdraftCustomers"))}명에게서 합계 {won(s(attack["LEASE"], "overdraft"))}의 초과 지출이 났다. 잔액을 전달받은 뒤 연락이 끊기기 전에 나간 돈은 대행 은행이 모르기 때문이다.

## 3. 안전장치를 하나씩 껐을 때
검사기가 실제로 오류를 잡는지, 각 장치가 필요한지 본다. 방식마다 시드 {len(next(iter(abl.values())))}개다.

{b}

## 4. 한도와 상한을 바꿨을 때
시드 {len(next(iter(sweep.values())))}개다. 공격은 넣지 않았다.

{w}

## 5. 실제 서버
은행 3개와 중계 서버를 각각 프로세스로 띄우고 초당 약 60건을 보내면서 A은행에 8초 동안 장애를 냈다. 칸마다 {len([i for i in real['LEASE'] if i['fault'] == 'KILL'])}번 반복했고 시간은 반복의 중간값이다. 잔액을 넉넉히 줘서 승인율은 "이어지는가"만 본다. 서버와 DB, 부하 발생기가 모두 한 컴퓨터(CPU 4개)에서 돌아 응답 시간은 참고용이다.

{real_t}
""", encoding="utf-8")

block = f"""{short}

- **무작위 장애 {seeds}가지**를 모든 방식에 똑같이 넣었습니다. 설정을 바꾼 실험과 공격 실험까지 합쳐 {total_runs:,}번, 결제 {int(total_pays):,}건을 돌렸고 복구 뒤 장부가 틀린 경우는 {total_bad}번입니다.
- **실제 서버 실험 {real_n}번**에서 장부가 틀린 경우는 {real_bad}번입니다. 대행하는 방식에서 장애 뒤 첫 승인까지는 중간값으로 A은행을 강제로 껐을 때 {med(roam('KILL'), 'first_ok_ms'):.0f}ms, 연결만 끊었을 때 {med(roam('CUT_HUB', 'ISOLATE'), 'first_ok_ms'):.0f}ms였습니다. 끊긴 쪽은 답을 0.8초 기다린 뒤 넘기기 때문에 더 걸립니다.
- 승인율은 잔액이 충분했던 결제만 센 값이고, 공격 손실은 공격한 고객의 잔액 합계 대비 비율입니다. 마지막 열에는 공격하지 않은 일반 고객도 들어갑니다. 혼합 개선판도 일반 고객에게서는 소액의 초과 지출이 남습니다."""
p = ROOT / "README.md"
t = p.read_text(encoding="utf-8")
i, j = t.index("<!-- results:start"), t.index("<!-- results:end -->")
p.write_text(t[:t.index("-->", i) + 4] + block + "\n" + t[j:], encoding="utf-8")
print(block)
