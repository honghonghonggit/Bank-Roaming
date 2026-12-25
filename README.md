<div align="center">

# Bank-Roaming (은행 재난 로밍)

**내 은행이 멈춰도 다른 은행이 대신 결제해 주고,<br>돌아오면 은행끼리 장부를 1원까지 맞추는 시스템**

![Java 21](https://img.shields.io/badge/Java-21-12203a)
![Spring Boot 4.1](https://img.shields.io/badge/Spring_Boot-4.1-12203a)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-12203a)
![Python 3.11+](https://img.shields.io/badge/Python-3.11%2B-12203a)
[![MIT License](https://img.shields.io/badge/License-MIT-12203a)](LICENSE)

![A은행을 끄면 B은행이, B은행과 중계 서버 한 대까지 끄면 C은행이 커피값을 대신 내고, 다시 켜면 장부가 맞는 화면](docs/images/demo.gif)

실제로 은행 서버를 끄고 켜는 화면입니다. [시연 영상(53초)](docs/demo.mp4) · [직접 실행](#실행) · [설계](docs/DESIGN.md) · [코드 설명](docs/CODE_GUIDE.md) · [실험 결과](docs/RESULTS.md)

<!-- summary:start (scripts/make-results-doc.py가 채운다. 손으로 고치지 않는다) -->
<table>
<tr>
<td align="center" width="25%"><b>84.7%</b><br>은행이 멈춘 동안 결제된 비율</td>
<td align="center" width="25%"><b>0원</b><br>두 번 쓰기 공격에 잃은 돈</td>
<td align="center" width="25%"><b>0번</b><br>결제 321만 건 중 장부 오류</td>
<td align="center" width="25%"><b>0.12초</b><br>은행이 꺼진 뒤 대신 내기까지</td>
</tr>
</table>
<!-- summary:end -->

가상 은행과 합성 결제로 돌린 실험입니다. 조건은 [실험 결과](#실험-결과)에 있습니다.

</div>

## 어떤 문제인가

은행 서버가 멈추면 통장에 돈이 있어도 결제를 못 합니다. 국내 19개 은행의 모바일·인터넷뱅킹은 2022년 1월부터 2026년 8월까지 554번 멈췄습니다([토요경제, 금융감독원 자료](https://sateconomy.co.kr/news/view/1065576726259867)).

휴대폰은 통신사 망이 끊기면 다른 통신사 망을 빌려 씁니다. 은행도 그렇게 하면 될 것 같지만, 돈이라서 어려운 점이 네 가지 있습니다.

| 어려운 점 | 잘못하면 |
|---|---|
| 대신 내줄 은행은 내 **지금 잔액**을 모릅니다 | 없는 돈을 내줘서 은행이 손해를 봅니다 |
| 답이 없는 은행이 **꺼진 건지, 연결만 끊긴 건지** 모릅니다 | 창구에서 찾은 돈을 가게에서 또 쓸 수 있습니다 |
| 답이 없던 결제가 **사실은 처리됐을 수** 있습니다 | 통장에서 돈이 두 번 빠집니다 |
| 결제를 이어 주는 **중계 서버도** 멈출 수 있습니다 | 여러 대로 늘리면 서로 다른 답을 할 수 있습니다 |

## 어떻게 푸나

![평소에 한도를 나눠 주고, 은행이 멈추면 다른 은행이 대신 내고, 돌아오면 장부를 맞추는 세 단계](docs/images/how.svg)

1. **평소에 조금 떼어 둡니다.** A은행은 고객 돈의 일부를 묶고, 그만큼 대신 내줘도 된다는 한도를 B은행과 C은행에 나눠 줍니다. 두 은행은 잔액을 몰라도 한도만 보고 결제할 수 있고, 한쪽이 모자라면 서로 빌립니다.
2. **A은행이 답하지 않으면 B은행이, B은행도 멈추면 C은행이 냅니다.** 가게와 은행 사이의 중계 서버가 결제를 돌립니다.
3. **중계 서버 3대 중 2대가 같은 결과를 적어야 결제가 끝납니다.** 한 대가 멈춰도 결제가 이어지고, 결제 하나의 결과가 둘로 갈라지지 않습니다.
4. **A은행이 돌아오면 장부를 맞춥니다.** 다른 은행이 대신 낸 결제를 고객의 서명과 함께 보냅니다. A은행은 결제 번호를 맞춰 보고, 이미 뺀 돈은 또 빼지 않습니다.

## 얼마까지 대신 내줄까

많이 내주면 손해가 나고, 적게 내주면 결제가 막힙니다. 그래서 여러 방식을 만들어 비교했습니다.

| 방식 | 대신 낼 은행이 보는 것 |
|---|---|
| 고정 금액 | 아무것도 안 보고 은행마다 고객당 5만 원까지 |
| 예약 한도 | 미리 떼어 받은 한도까지 |
| 마지막 잔액 | 멈추기 직전에 전해 받은 잔액까지 |
| 혼합 | 한도를 먼저 쓰고, 모자라면 마지막 잔액을 보고 조금 더 |
| **예약 개선판** (채택) | 한도를 더 넉넉히 떼되 고객당 10만 원까지만. 모자라면 원래 은행에 직접 물어봄 |

마지막 잔액 방식은 편하지만, 연결이 끊긴 사이 창구에서 돈을 찾은 사람이 가게에서 같은 돈을 또 쓸 수 있습니다. 화면에서 직접 공격해 볼 수 있습니다.

![마지막 잔액 방식을 공격해 은행이 10만 원을 손해 본 화면](docs/images/attack.png)

## 실험 결과

똑같은 장애와 똑같은 공격을 모든 방식에 넣었습니다.

<!-- results:start (scripts/make-results-doc.py가 채운다. 손으로 고치지 않는다) -->
![방식별로 은행이 멈춘 동안 결제된 비율과 공격에 잃은 돈](docs/images/results.svg)

<details>
<summary>표로 보기 (평소까지 합친 비율, 평소에 묶이는 돈 포함)</summary>

| 대신 내주는 방식 | 은행이 멈춘 동안 결제된 비율 | 평소까지 합친 비율 | 두 번 쓰기 공격에 잃은 돈 | 평소에 묶이는 돈 |
|---|---|---|---|---|
| 대행 없음 | 0.5% | 88.4% | 0% | 0.0% |
| 고정 금액(잔액 안 봄) | 83.2% | 98.0% | 4.11% | 0.0% |
| 예약 한도 | 79.3% | 96.2% | 0% | 34.6% |
| 마지막 잔액 | 96.2% | 99.2% | 46.63% | 0.0% |
| 혼합 | 91.0% | 97.8% | 2.97% | 17.4% |
| **예약 개선판** | 84.7% | 96.4% | 0% | 27.7% |

</details>

- **공격이 없다면 마지막 잔액이 가장 많이 결제해 줍니다.** 하지만 두 번 쓰기 공격을 받으면 공격한 고객 잔액의 47%를 잃습니다.
- **예약 방식 두 가지는 공격에 잃은 돈이 0원입니다.** 다른 은행에 고객 잔액을 알려 주지도 않습니다. 대신 평소에 돈이 묶입니다.
- **예약 개선판이 모든 면에서 낫지는 않습니다.** 예약 한도보다 은행이 멈춘 동안은 +5.4%p이지만, 떼어 둔 돈 때문에 창구 출금은 -0.8%p입니다.
- **은행 두 곳이 겹쳐 멈춰도 이어집니다.** 대신할 은행을 한 곳에서 두 곳으로 늘리니 예약 개선판의 결제 비율이 52.4%에서 81.4%로 올랐습니다. 평소에 묶이는 돈은 거의 같습니다.
- **중계 서버 한 대가 꺼져도 이어집니다.** 실제로 끄고 결제 4,615건을 보냈을 때 답을 못 받은 결제는 0건이었습니다.
- **장부가 틀린 경우는 0번이어야 합니다.** 장애와 공격을 바꿔 가며 6,660번, 결제 3,219,601건을 가상으로 돌린 결과 0번이었습니다. 서버를 실제로 끄고 끊은 88번에서도 0번이었습니다.
- 은행 서버를 끈 뒤 다른 은행이 첫 결제를 해 주기까지 0.12초, 연결만 끊었을 때는 0.91초 걸렸습니다(중간값).
- 가짜 결제와 훔친 요청을 320번 보냈고 통한 것은 0번입니다.

결제된 비율은 잔액이 충분했던 결제만 센 값이고, 잃은 돈은 공격한 고객의 잔액 합계 대비 비율입니다.
<!-- results:end -->

측정 조건과 전체 표, 처음에 만들었다가 버린 방식은 [docs/RESULTS.md](docs/RESULTS.md)에 있습니다.

## 돈이 맞는지 어떻게 확인했나

- 실제 서버와 **같은 장부 코드**를 가상 시계 위에서 돌립니다. 은행이 꺼지고, 연결이 끊기고, 돌아오다가 또 멈추고, 중계 서버가 죽고, 메시지가 사라지거나 두 번 오는 일을 무작위로 섞습니다.
- 끝날 때마다 고객 잔액, 은행끼리 줄 돈과 받을 돈, 떼어 둔 한도를 1원까지 검사합니다.
- 검사가 제대로 잡아내는지도 봤습니다. 안전장치를 일부러 끄면 [돈이 두 번 빠지는 오류](docs/RESULTS.md#4-안전장치를-하나씩-껐을-때)나 [서버마다 결과가 갈라지는 오류](docs/RESULTS.md#9-중계-서버를-3대로-늘린-효과)가 잡힙니다.

### 실험으로 찾아 고친 문제

| 있었던 일 | 이유 | 고친 방법 |
|---|---|---|
| 두 은행의 장부가 어긋남 | 겹쳐 온 같은 요청에 대행 은행이 서로 다르게 답함 | 스스로 승인하지 않았다고 답한 은행에도 취소를 남김 |
| 중계 서버 한 대가 죽은 뒤 드물게 결제가 답을 못 받음 | 남은 두 대가 서로의 "처리 중" 표시에 막힘 | 맡지 못하면 표시를 바로 내리고 곧 다시 맡음 |
| 다시 켠 은행이 곧바로 또 멈춤 | 밀린 취소 수백 건이 한꺼번에 몰림 | 한 번에 보내는 취소와 받는 요청 수를 제한 |

## 코드에서 볼 곳

| 파일 | 하는 일 |
|---|---|
| [HubFlow.java](server/src/main/java/dev/bankroaming/hub/HubFlow.java) | 결제 한 건의 순서. 중계 서버 과반 합의(Paxos)와 대행 은행으로 넘기기 |
| [BankService.java](server/src/main/java/dev/bankroaming/bank/BankService.java) | 은행 장부. 두 번 빼지 않기, 한도 떼어 주고 돌려받기 |
| [Net.java](server/src/main/java/dev/bankroaming/core/Net.java) | 서버끼리 주고받는 요청과 응답의 서명 확인 |
| [World.java](server/src/main/java/dev/bankroaming/sim/World.java), [Checker.java](server/src/main/java/dev/bankroaming/sim/Checker.java) | 가상 시계와 네트워크, 1원까지 맞는지 검사 |

## 실행

PC에 설치 없이 GitHub Codespaces에서 볼 수 있습니다. `Code` 버튼, `Codespaces` 탭, `Create codespace on main` 순서로 열고, 준비가 끝나면 터미널에 붙여 넣은 뒤 `포트` 탭에서 9000번을 엽니다.

```
./scripts/demo.sh
```

<details>
<summary>내 컴퓨터에서 실행, 시험, 실험 다시 돌리기</summary>

Java 21, Maven, Python 3.11 이상, Docker가 필요합니다. PowerShell에서 실행하고 http://localhost:9000 을 엽니다.

```
git clone https://github.com/honghonghonggit/Bank-Roaming.git
cd Bank-Roaming
python -m pip install cryptography
docker compose up -d
mvn -f server/pom.xml package -DskipTests
python lab/demo.py
```

시험은 DB를 켠 상태에서 `mvn -f server/pom.xml test`로 돌립니다. 실험은 server 폴더에서 돌리고 CPU 4개에서 전부 약 3시간 걸립니다.

```
java -jar target/bank-roaming.jar sim mode=main seeds=2001..2400
java -jar target/bank-roaming.jar sim mode=attack seeds=2001..2090
java -jar target/bank-roaming.jar sim mode=gap seeds=2001..2060
java -jar target/bank-roaming.jar sim mode=reorder seeds=2001..2060
java -jar target/bank-roaming.jar sim mode=relink seeds=2001..2040
java -jar target/bank-roaming.jar sim mode=ablation seeds=2001..2040
java -jar target/bank-roaming.jar sim mode=sweep seeds=2001..2040
java -jar target/bank-roaming.jar sim mode=hub seeds=2001..2120
java -jar target/bank-roaming.jar sim mode=double seeds=2001..2100
java -jar target/bank-roaming.jar sim mode=main seeds=3001..3060 loss=0.05 dup=0.3 name=harsh
python ../lab/real.py 4
python ../lab/forge.py
python ../scripts/make-results-doc.py --readme
```

</details>

## 구성

| 위치 | 내용 |
|---|---|
| server/ | 은행과 중계 서버, 같은 코드를 쓰는 시뮬레이터 (Java 21, Spring Boot, PostgreSQL) |
| web/ | 시연 화면 |
| lab/ | 서버를 실제로 켜고 끄는 시연, 장애 실험, 위조 시험 (Python) |
| results/ | 실험 결과 원본. 문서의 수치는 모두 여기서 자동으로 만듦 |

설계 이유는 [docs/DESIGN.md](docs/DESIGN.md), 핵심 코드 설명은 [docs/CODE_GUIDE.md](docs/CODE_GUIDE.md)에 있습니다.

## 한계

- 은행과 결제는 모두 가상입니다. 비율의 크기보다 방식 사이의 차이를 봐야 합니다.
- 중계 서버 3대 중 2대가 함께 멈추면 결제도 멈춥니다. 틀린 답을 주지 않으려고 답하지 않습니다.
- 중계 서버끼리 확인하는 만큼 응답이 느려집니다. 실험은 컴퓨터 한 대에서 했습니다.
- 서버끼리 서명은 확인하지만 내용을 암호화하지는 않습니다.
- 손해가 났을 때 어느 은행이 책임질지는 기술로 정할 수 없는 문제입니다.

자세한 내용은 [설계 8절](docs/DESIGN.md#8-한계)에 있습니다.
