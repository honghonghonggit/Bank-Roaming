"""results/*.csv로 docs/RESULTS.md를 만든다. --readme를 붙이면 README의 결과 부분도 바꾼다. 수치를 손으로 옮기지 않기 위한 것이다."""
import csv, pathlib, random, statistics, sys
from collections import OrderedDict

ROOT = pathlib.Path(__file__).resolve().parent.parent
NAME = {"NONE": "대행 없음", "FIXED": "고정 금액(잔액 안 봄)", "RESERVED": "예약 한도", "SNAPSHOT": "마지막 잔액", "HYBRID": "혼합", "ESCROW": "예약 개선판"}
FAULT = {"CRASH": "은행이 꺼짐", "CUT_HUB": "중계 서버와만 끊김", "ISOLATE": "다른 은행과도 끊김", "KILL": "은행이 꺼짐",
         "KILL_HUB": "중계 서버 H1이 꺼짐", "CUT_ONE_HUB": "중계 서버 H1이 모두와 끊김", "KILL_BOTH": "A은행과 중계 서버 H1이 함께 꺼짐", "KILL_AB": "A은행과 B은행이 함께 꺼짐"}


ALL = ("outage", "normal", "direct")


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


def overall(rows):
    """장애 중, 평소, 창구 출금을 모두 합친 승인율. 한쪽만 좋아 보이는 비교를 막는다."""
    return 100 * sum(s(rows, k + "Approved") for k in ALL) / sum(s(rows, k + "Affordable") for k in ALL)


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
gap, reorder, relink, v1 = load("sim-gap.csv"), load("sim-reorder.csv"), load("sim-relink.csv"), load("v1/sim-sweep.csv")
hub, double, harsh = load("sim-hub.csv"), load("sim-double.csv"), load("sim-harsh.csv")
forge = list(csv.DictReader(open(ROOT / "results" / "forge.csv", encoding="utf-8")))
seeds, aseeds = len(next(iter(main.values()))), len(next(iter(attack.values())))
# 안전장치를 끈 실험은 일부러 틀리게 한 것이라 합계에서 뺀다
clean = [v for g in (main, attack, gap, sweep, double, harsh) for v in g.values()] + [v for k, v in hub.items() if "/" not in k] + [v for g in (abl, reorder, relink) for k, v in g.items() if k.endswith("전부 켬")]
total_runs, total_bad = sum(map(len, clean)), sum(map(bad, clean))
total_pays = sum(s(v, "outagePays") + s(v, "normalPays") for v in clean)
loss = lambda rows: pct(rows, "attackLoss", "attackBalance")
big = lambda rows: won(max(float(x["maxOverdraft"]) for x in rows))
star = lambda p: f"**{NAME[p]}**" if p == "ESCROW" else NAME[p]
rate = lambda r, k: f"{pct(r, k + 'Approved', k + 'Affordable'):.1f}%"
tied = lambda r: f"{s(r, 'tiedPct') / len(r):.1f}%"

short = table(["대신 내주는 방식", "은행이 멈춘 동안 결제된 비율", "평소까지 합친 비율", "두 번 쓰기 공격에 잃은 돈", "평소에 묶이는 돈"], [
    [star(p), rate(r, "outage"), f"{overall(r):.1f}%", small(loss(attack[p])), tied(r)] for p, r in main.items()])

m = table(["승인 방식", "장애 중 (95% 구간)", "평소", "창구 출금", "모두 합쳐", "묶인 돈", "초과 지출 합계", "초과 지출 고객", "복구 뒤 전환(평균)", "돈이 틀린 실험"], [
    [star(p), f"{rate(r, 'outage')} ({ci(r, 'outageApproved', 'outageAffordable')})", rate(r, "normal"), rate(r, "direct"), f"{overall(r):.2f}%", tied(r), won(s(r, "overdraft")),
     f"{int(s(r, 'overdraftCustomers'))}명", f"{s(r, 'recoverMsSum') / max(1, s(r, 'recovers')) / 1000:.1f}초", f"{bad(r)}/{len(r)}"] for p, r in main.items()])

sub = lambda r, t: [x for x in r if x["attackType"] == t]
types = ["CRASH", "CUT_HUB", "ISOLATE"]
a = table(["승인 방식"] + [FAULT[t] for t in types] + ["전체", "고객 1명 최대 초과 지출", "돈이 틀린 실험"], [
    [star(p)] + [small(loss(sub(r, t))) for t in types] + [small(loss(r)), big(r), f"{bad(r)}/{len(r)}"] for p, r in attack.items()])
gaps = ["200", "500", "1000", "2000", "5000"]
g = table(["승인 방식"] + [f"{int(t) / 1000:g}초 전" for t in gaps] + ["고객 1명 최대 초과 지출"], [
    [star(p)] + [small(loss(sub(r, t))) for t in gaps] + [big(r)] for p, r in gap.items() if p != "NONE"])

kinds = lambda rows: ", ".join(sorted({k for x in rows for k in x["violationKinds"].split("|") if k})) or "-"
split = lambda k: [NAME[k.split("/")[0]], k.split("/")[1]]
b = table(["승인 방식", "끈 안전장치", "돈이 틀린 실험", "초과 지출 합계", "잡힌 오류 종류"], [split(k) + [f"{bad(r)}/{len(r)}", won(s(r, "overdraft")), kinds(r)] for k, r in abl.items()])
t2 = lambda g: table(["승인 방식", "안전장치", "공격 손실", "고객 1명 최대 초과 지출"], [split(k) + [small(loss(r)), big(r)] for k, r in g.items()])


def label(k):
    p = k.split("-")
    if p[0] == "RESERVED":
        return f"예약 한도 {p[1]}%"
    if p[0] == "ESCROW":
        return f"예약 개선판 {p[1]}%, " + (f"최대 {int(p[2]) // 10}만원" if p[2] != "0" else "상한 없음")
    if p[0] == "HYBRID":
        return f"혼합 {p[1]}% + {int(p[2]) // 10}만원"
    return f"고정 금액 {int(p[1]) // 10}만원" if p[0] == "FIXED" else NAME[p[0]]


w = table(["설정", "장애 중", "평소", "창구 출금", "모두 합쳐", "묶인 돈", "초과 지출 합계"], [
    [label(k), rate(r, "outage"), rate(r, "normal"), rate(r, "direct"), f"{overall(r):.2f}%", tied(r), won(s(r, "overdraft"))] for k, r in sweep.items()])

old = lambda k: f"{k.split('-')[1]}% + {int(k.split('-')[2]) // 10}만원" if k.startswith("LEASE") else f"{k.split('-')[1]}%"
v = table(["첫 버전의 방식", "장애 중", "모두 합쳐", "묶인 돈(표시값)", "초과 지출 합계"], [
    [("혼합 개선판 " if k.startswith("LEASE") else "예약 한도 ") + old(k), rate(r, "outage"), f"{overall(r):.2f}%", tied(r), won(s(r, "overdraft"))] for k, r in v1.items() if k in ("RESERVED-30", "RESERVED-50", "LEASE-10-50", "LEASE-20-50", "LEASE-30-50")])

f_t = table(["보낸 요청", "시도", "결과"], [[x["case"], x["tries"], (f"{x['through']}번 승인" if x["expect"] != "0" else f"{x['through']}번 통함")] for x in forge])
f_bad = sum(int(x["through"]) for x in forge if x["expect"] == "0")
f_n = sum(int(x["tries"]) for x in forge if x["expect"] == "0")

med = lambda rows, k: statistics.median([float(x[k]) for x in rows if x[k] not in ("", "-1")] or [0])
rr = []
for p in NAME:
    rows = real[p]
    for t in ["KILL", "CUT_HUB", "ISOLATE"]:
        x = [i for i in rows if i["fault"] == t]
        none = p == "NONE"
        rr.append([star(p), FAULT[t], f"{pct(x, 'outage_a_ok', 'outage_a'):.1f}%", "승인 없음" if none else f"{med(x, 'first_ok_ms'):.0f}ms", f"{med(x, 'normal_p50'):.0f} / {med(x, 'normal_p99'):.0f}ms",
                   "-" if none else f"{med(x, 'outage_p50'):.0f} / {med(x, 'outage_p99'):.0f}ms", f"{med(x, 'recover_ms') / 1000:.1f}초", f"{sum(bool(i['violations']) for i in x)}/{len(x)}"])
real_t = table(["승인 방식", "장애", "장애 중 A은행 승인율", "첫 승인까지", "평소 응답 중간값 / 상위 1%", "장애 중 응답", "복구 뒤 전환", "돈이 틀린 실험"], rr)
real_n = sum(len(x) for x in real.values())
real_bad = sum(bool(i["violations"]) for x in real.values() for i in x)
more = [i for i in real["ESCROW"] if i["fault"] in ("KILL_HUB", "CUT_ONE_HUB", "KILL_BOTH", "KILL_AB")]
more_t = table(["장애", "A은행 승인율", "C은행 승인율", "답을 못 받은 결제", "첫 승인까지", "장애 중 응답 중간값 / 상위 1%", "돈이 틀린 실험"], [
    [FAULT[t], f"{pct(x, 'outage_a_ok', 'outage_a'):.1f}%", f"{pct(x, 'outage_c_ok', 'outage_c'):.1f}%", f"{int(s(x, 'no_answer'))}/{int(s(x, 'payments')):,}건", f"{med(x, 'first_ok_ms'):.0f}ms",
     f"{med(x, 'outage_p50'):.0f} / {med(x, 'outage_p99'):.0f}ms", f"{sum(bool(i['violations']) for i in x)}/{len(x)}"]
    for t in ("KILL_HUB", "CUT_ONE_HUB", "KILL_BOTH", "KILL_AB") for x in [[i for i in more if i["fault"] == t]]])
hub_t = table(["구성", "은행 장애 중", "평소", "답을 못 받은 결제", "돈이 틀린 실험", "잡힌 오류 종류"], [
    [k, rate(r, "outage"), rate(r, "normal"), f"{int(s(r, 'unanswered')):,}/{int(s(r, 'outagePays') + s(r, 'normalPays')):,}건", f"{bad(r)}/{len(r)}", kinds(r)] for k, r in hub.items()])
dbl = lambda p, n: double[f"{p}/대행 {n}곳"]
two = [p for p in NAME if p != "NONE"]
double_t = table(["승인 방식", "대신할 은행 1곳", "대신할 은행 2곳", "차이", "묶인 돈 (1곳 / 2곳)", "초과 지출 합계 (1곳 / 2곳)", "돈이 틀린 실험"], [
    [star(p), rate(dbl(p, 1), "outage"), rate(dbl(p, 2), "outage"), diff_ci(dbl(p, 2), dbl(p, 1), "outageApproved", "outageAffordable"), f"{tied(dbl(p, 1))} / {tied(dbl(p, 2))}",
     f"{won(s(dbl(p, 1), 'overdraft'))} / {won(s(dbl(p, 2), 'overdraft'))}", f"{bad(dbl(p, 1)) + bad(dbl(p, 2))}/{len(dbl(p, 1)) + len(dbl(p, 2))}"] for p in two])
harsh_t = table(["승인 방식", "장애 중", "평소", "초과 지출 합계", "돈이 틀린 실험", "잡힌 오류 종류"], [
    [star(p), rate(r, "outage"), rate(r, "normal"), won(s(r, "overdraft")), f"{bad(r)}/{len(r)}", kinds(r)] for p, r in harsh.items()])
roam = lambda *f: [i for p in real if p != "NONE" for i in real[p] if i["fault"] in f]
D = lambda x, y: diff_ci(main[x], main[y], "outageApproved", "outageAffordable")

(ROOT / "docs" / "RESULTS.md").write_text(f"""# 실험 결과

이 문서는 `scripts/make-results-doc.py`가 `results/`의 파일로 만든다. 손으로 고치지 않는다. 판정 기준은 [DESIGN.md](DESIGN.md#7-실험)에 있다.

설정(떼어 두는 비율과 상한)은 중계 서버와 대행 은행이 하나씩이던 때 시드 1~60으로 정한 값을 그대로 썼다. 아래 시뮬레이션 결과(8절 제외)는 모두 개발할 때 쓰지 않은 시드(2001부터)로 냈다. 고른 설정에 유리한 시드만 보게 되는 일을 막기 위해서다. 따로 적지 않으면 중계 서버는 3대, 대신할 은행은 2곳이다.

## 1. 무작위 장애
시드 {seeds}개로 만든 결제와 장애를 {len(main)}가지 방식에 똑같이 넣었다. 승인율은 실제 잔액이 충분했던 결제만 센다.

{m}

- 떼어 두는 돈: 예약 한도 30%, 혼합 15%(한도 밖 승인은 고객당 5만원까지), 예약 개선판 50%(고객당 최대 10만원). 고정 금액은 5만원이다.
- "돈이 틀린 실험"은 복구 뒤 장부 검사에 하나라도 걸린 실험 수다. 초과 지출은 따로 센다. 단, 예약 계열에서 초과 지출이 나거나 혼합에서 고객당 상한을 넘으면 틀린 것으로 본다.
- 같은 시드끼리 비교한 장애 중 승인율 차이: 예약 개선판 - 예약 한도 {D('ESCROW', 'RESERVED')}, 예약 개선판 - 혼합 {D('ESCROW', 'HYBRID')}, 예약 개선판 - 마지막 잔액 {D('ESCROW', 'SNAPSHOT')}.
- 예약 계열은 떼어 둔 돈 때문에 평소와 창구 출금에서 손해를 본다. 대행 은행과 연락이 안 될 때 떼어 둔 돈을 돌려받지 못하기 때문이다.

## 2. 이중 사용 공격
장애를 아는 고객이 가게 결제와 창구 출금으로 같은 돈을 두 번 쓰려고 한 실험이다. 시드 {aseeds}개이고, 손실률은 공격한 고객의 잔액 합계 대비 마이너스가 된 금액이다. 마지막 두 열에는 공격하지 않은 일반 고객도 들어간다.

{a}

## 3. 은행이 꺼지기 직전에 돈을 뺐을 때
고객이 전액을 창구에서 뺀 직후 은행이 꺼지고, 그 고객이 대행 은행으로 같은 금액을 결제하려 한다. 열은 출금이 장애보다 얼마나 앞섰는지다.

{g}

잔액은 1초마다 전달된다. 전달되기 전에 은행이 꺼지면 대행 은행은 이미 빠진 돈을 있다고 믿는다. 예약 계열은 떼어 둔 돈을 창구에서 뺄 때 대행 은행의 한도를 먼저 줄이므로 이런 틈이 없다.

## 4. 안전장치를 하나씩 껐을 때
### 무작위 장애
방식마다 시드 {len(next(iter(abl.values())))}개다.

{b}

예약 계열은 처음부터 "반영 후 재개"와 "잔액 번호 확인"을 쓰지 않으므로 꺼도 같다. 나머지 방식에서도 무작위 장애만으로는 두 장치의 효과가 잘 드러나지 않아, 필요할 만한 상황을 따로 만들었다.

### 반영 후 재개: 은행은 켜졌는데 대행 은행과는 6초 더 끊겨 있을 때
장애 중에 전액을 결제한 고객이 은행이 켜지자마자 또 결제한다. 시드 {len(next(iter(relink.values())))}개다.

{t2(relink)}

장치를 켜도 마지막 잔액과 혼합에 손실이 남는 것은 대행 은행이 둘이기 때문이다. 첫 번째 대행 은행의 답이 늦어 두 번째 은행이 한 건을 승인하면, 첫 번째 은행은 그 돈이 쓰인 것을 모르고 한 번 더 승인한다. 예약 계열은 한도를 나눠 가지므로 그런 일이 없다.

### 잔액 번호 확인: 메시지 순서가 심하게 바뀔 때
고객이 여러 번에 나눠 전액을 뺀 뒤 은행이 꺼지고, 메시지의 30%가 최대 4초 늦는다. 시드 {len(next(iter(reorder.values())))}개다.

{t2(reorder)}

## 5. 설정을 바꿨을 때
시드 {len(next(iter(sweep.values())))}개다. 공격은 넣지 않았다. 잔액을 보고 승인하는 방식은 공격이 없으면 승인율이 더 높다는 점을 함께 봐야 한다.

{w}

## 6. 위조와 재전송
실제 서버에 보낸 뒤 고객 잔액이 맞는지까지 확인했다. 정상 결제도 함께 보내, 모두 거절해서 통과한 것이 아님을 확인했다.

{f_t}

## 7. 실제 서버
은행 3개와 중계 서버 3대를 각각 프로세스로 띄우고 초당 약 60건을 보내면서 A은행에 8초 동안 장애를 냈다. 칸마다 {len([i for i in real['ESCROW'] if i['fault'] == 'KILL'])}번 반복했고 시간은 반복의 중간값이다. 잔액을 넉넉히 줘서 승인율은 "이어지는가"만 본다. 서버와 DB, 부하 발생기가 모두 한 컴퓨터(CPU 4개)에서 돌아 응답 시간은 참고용이다. 결제마다 중계 서버 과반이 두 번 적어야 하고 프로세스와 DB도 늘어, 중계 서버가 하나이던 이전 버전보다 응답이 느리다.

{real_t}

예약 개선판으로 중계 서버와 두 번째 대행 은행도 시험했다. 가게는 답이 없으면 같은 결제 번호로 다음 중계 서버에 다시 보낸다.

{more_t}

## 8. 첫 버전의 개선판을 버린 이유
첫 버전의 "혼합 개선판"은 잔액을 알려 주고, 연락이 끊기면 두 은행이 서로의 몫을 남겨 두는 방식이었다. 아래는 그때의 결과다(시드 1~60).

{v}

- 묶인 돈이 절반이라고 소개했지만, 연락이 끊겼을 때 남겨 두는 돈은 세지 않은 값이었다. 평소까지 합친 승인율로 보면 예약 한도와 차이가 작았다.
- 초과 지출이 0원이 되지 않았고, 대행 은행에 잔액 전체를 알려 줘야 했다.
- 남은 초과 지출을 없애려고 "돈을 빼기 전에 대행 은행에 먼저 알린다"는 규칙을 더하면 결국 예약 한도와 같은 구조가 된다는 것을 설계하다가 알았다. 그래서 잔액 전달과 시간 규칙을 없애고, 예약 한도에 고객당 상한과 원 은행에 물어보기만 더했다. 지금은 대행 은행이 둘이 되면서 서로 한도를 빌리는 규칙도 들어갔다.

## 9. 중계 서버를 3대로 늘린 효과
시드 {len(next(iter(hub.values())))}개다. 은행 장애에 더해, 중계 서버마다 5~15초짜리 장애(꺼짐, 끊김, 느려짐)를 한 번씩 넣었다. 약 2분 동안 서버 한 대가 5~15초씩 멈추는 것은 실제보다 훨씬 잦은 장애이므로, 승인율은 실제 가용성이 아니라 구성끼리의 비교로만 봐야 한다. 서버가 3대면 장애도 세 번 나므로, 두 대가 겹쳐 멈추는 일이 생긴다.

{hub_t}

- "과반 확인 끔"은 서버 한 대가 혼자 결과를 정하게 한 것이고, "이어받을 때 취소 끔"은 죽은 서버의 결제를 이어받으면서 앞 서버가 불렀을 은행에 취소를 보내지 않게 한 것이다. 둘 다 돈이 틀려야 장치가 필요하다는 근거가 된다.
- 중계 서버 두 대가 동시에 멈추면 결제를 확정할 수 없다. 이때는 틀린 답을 주지 않고 답을 하지 않는다.

## 10. 은행 두 곳이 함께 멈췄을 때
은행 셋 중 둘이 겹쳐서 멈추는 상황이다. 둘 중 한 은행은 첫 번째 대행 은행까지 잃는다. 시드 {len(next(iter(double.values())))}개다. 떼어 두는 돈의 총액은 1곳일 때와 같고, 2곳이면 절반씩 나눠 맡긴 뒤 모자라면 서로 빌린다.

{double_t}

- 예약 한도와 예약 개선판이 아닌 방식은 은행마다 따로 승인해 주므로, 대신할 은행이 늘면 초과 지출도 늘 수 있다.

## 11. 메시지 유실과 중복을 심하게 했을 때
메시지 유실을 1%에서 5%로, 중복을 2%에서 30%로 올렸다. 시드 {len(next(iter(harsh.values())))}개다. 승인율을 보려는 것이 아니라 드물게 겹치는 순간의 오류를 찾으려는 실험이다.

{harsh_t}

개발 중 이 종류의 오류가 실제로 나왔다. 대행 은행이 같은 요청을 겹쳐 받으면 하나에는 "원 은행이 냈다"고 답하고 다른 하나는 스스로 승인했다. 중계 서버가 이 은행에 취소를 보내지 않아 두 장부가 어긋났고, 지금은 스스로 승인하지 않았다고 답한 대행 은행에도 취소 표시를 남긴다.
""", encoding="utf-8")

block = f"""![방식별로 은행이 멈춘 동안 결제된 비율과 공격에 잃은 돈](docs/images/results.svg)

<details>
<summary>표로 보기 (평소까지 합친 비율, 평소에 묶이는 돈 포함)</summary>

{short}

</details>

- **공격이 없다면 마지막 잔액이 가장 많이 결제해 줍니다.** 하지만 두 번 쓰기 공격을 받으면 공격한 고객 잔액의 {loss(attack['SNAPSHOT']):.0f}%를 잃습니다.
- **예약 방식 두 가지는 공격에 잃은 돈이 0원입니다.** 다른 은행에 고객 잔액을 알려 주지도 않습니다. 대신 평소에 돈이 묶입니다.
- **예약 개선판이 모든 면에서 낫지는 않습니다.** 예약 한도보다 은행이 멈춘 동안은 {pct(main['ESCROW'], 'outageApproved', 'outageAffordable') - pct(main['RESERVED'], 'outageApproved', 'outageAffordable'):+.1f}%p이지만, 떼어 둔 돈 때문에 창구 출금은 {pct(main['ESCROW'], 'directApproved', 'directAffordable') - pct(main['RESERVED'], 'directApproved', 'directAffordable'):+.1f}%p입니다.
- **은행 두 곳이 겹쳐 멈춰도 이어집니다.** 대신할 은행을 한 곳에서 두 곳으로 늘리니 예약 개선판의 결제 비율이 {rate(dbl('ESCROW', 1), 'outage')}에서 {rate(dbl('ESCROW', 2), 'outage')}로 올랐습니다. 평소에 묶이는 돈은 거의 같습니다.
- **중계 서버 한 대가 꺼져도 이어집니다.** 실제로 끄고 결제 {int(s([i for i in more if i['fault'] == 'KILL_HUB'], 'payments')):,}건을 보냈을 때 답을 못 받은 결제는 {int(s([i for i in more if i['fault'] == 'KILL_HUB'], 'no_answer'))}건이었습니다.
- **장부가 틀린 경우는 0번이어야 합니다.** 장애와 공격을 바꿔 가며 {total_runs:,}번, 결제 {int(total_pays):,}건을 가상으로 돌린 결과 {total_bad}번이었습니다. 서버를 실제로 끄고 끊은 {real_n}번에서도 {real_bad}번이었습니다.
- 은행 서버를 끈 뒤 다른 은행이 첫 결제를 해 주기까지 {med(roam('KILL'), 'first_ok_ms') / 1000:.2f}초, 연결만 끊었을 때는 {med(roam('CUT_HUB', 'ISOLATE'), 'first_ok_ms') / 1000:.2f}초 걸렸습니다(중간값).
- 가짜 결제와 훔친 요청을 {f_n}번 보냈고 통한 것은 {f_bad}번입니다.

결제된 비율은 잔액이 충분했던 결제만 센 값이고, 잃은 돈은 공격한 고객의 잔액 합계 대비 비율입니다."""
def chart():
    """README의 결과 그래프. 읽는 사람의 화면 설정에 따라 밝은 색과 어두운 색이 바뀐다."""
    order = sorted(main, key=lambda k: -pct(main[k], "outageApproved", "outageAffordable"))
    panels = [("은행이 멈춘 동안 결제된 비율", "높을수록 좋음", {k: pct(main[k], "outageApproved", "outageAffordable") for k in order}),
              ("두 번 쓰기 공격에 잃은 돈", "낮을수록 좋음. 공격한 고객의 잔액 합계 대비", {k: loss(attack[k]) for k in order})]
    left, full, y, out = 190, 460, 0, []
    for title, note, vals in panels:
        out.append(f'<text x="16" y="{y + 34}" class="t">{title}</text><text x="16" y="{y + 58}" class="n">{note}</text>')
        y += 74
        for k in order:
            v, w = vals[k], full * vals[k] / 100
            on = " on" if k == "ESCROW" else ""
            out.append(f'<text x="{left - 14}" y="{y + 20}" class="l{on}" text-anchor="end">{NAME[k].split("(")[0]}</text>')
            if w >= 1:
                r = min(4, w / 2)
                out.append(f'<path class="b{on}" d="M{left} {y + 3}h{w - r:.1f}a{r:.1f} {r:.1f} 0 0 1 {r:.1f} {r:.1f}v{22 - 2 * r:.1f}a{r:.1f} {r:.1f} 0 0 1 {-r:.1f} {r:.1f}h{-(w - r):.1f}z"/>')
            out.append(f'<text x="{left + w + 10:.1f}" y="{y + 20}" class="v{on}">{v:.1f}%</text>' if v else f'<text x="{left + 10}" y="{y + 20}" class="v{on}">0%</text>')
            y += 34
        out.append(f'<path class="ax" d="M{left} {y - 34 * len(order)}V{y - 6}"/>')
        y += 16
    (ROOT / "docs" / "images" / "results.svg").write_text(f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 740 {y}" role="img" aria-label="방식별 결제된 비율과 공격에 잃은 돈">
<style>
.bg{{fill:#fff}}text{{font-family:Pretendard,"Apple SD Gothic Neo","Malgun Gothic","Noto Sans KR","Noto Sans CJK KR",sans-serif;font-size:17px;fill:#465876}}
.t{{font-size:20px;font-weight:700;fill:#12203a}}.n{{font-size:15px}}.on{{font-weight:700;fill:#12203a}}
.b{{fill:#b4bdca}}.b.on{{fill:#257de0}}.ax{{stroke:#c9d0da;fill:none}}
@media(prefers-color-scheme:dark){{.bg{{fill:#0d1117}}text{{fill:#9fb0c6}}.t,.on{{fill:#f0f4fa}}.b{{fill:#566173}}.b.on{{fill:#338ced}}.ax{{stroke:#3a4452}}}}
</style>
<rect class="bg" width="740" height="{y}"/>
{chr(10).join(out)}
</svg>
""", encoding="utf-8")


top = f"""<table>
<tr>
<td align="center" width="25%"><b>{rate(main['ESCROW'], 'outage')}</b><br>은행이 멈춘 동안 결제된 비율</td>
<td align="center" width="25%"><b>{loss(attack['ESCROW']):.0f}원</b><br>두 번 쓰기 공격에 잃은 돈</td>
<td align="center" width="25%"><b>{total_bad + real_bad}번</b><br>결제 {int(total_pays) // 10000:,}만 건 중 장부 오류</td>
<td align="center" width="25%"><b>{med(roam('KILL'), 'first_ok_ms') / 1000:.2f}초</b><br>은행이 꺼진 뒤 대신 내기까지</td>
</tr>
</table>
"""
if "--readme" not in sys.argv:
    print("README는 그대로 두었다. 바꾸려면 --readme")
    sys.exit()
chart()
p = ROOT / "README.md"
t = p.read_text(encoding="utf-8")
for name, text in (("summary", top), ("results", block + "\n")):
    i, j = t.index(f"<!-- {name}:start"), t.index(f"<!-- {name}:end -->")
    t = t[:t.index("-->", i) + 4] + text + t[j:]
p.write_text(t, encoding="utf-8")
print(block)
