# Bank-Roaming (은행 재난 로밍)

**내 은행이 멈추면 다른 은행이 대신 결제하고, 복구되면 장부를 맞추는 시스템**입니다. 대행 은행이 고객의 잔액을 모르는 채 승인하는 방식을 여러 가지 만들어, 같은 장애와 같은 공격을 넣고 비교했습니다.

Java 21, Spring Boot 4.1, PostgreSQL, Python / 개인 프로젝트

> 교육·포트폴리오 목적이며 은행과 결제는 모두 가상입니다. 실제 은행이나 결제망과 무관합니다.

[설계](docs/DESIGN.md) · [핵심 코드 설명](docs/CODE_GUIDE.md) · [실험 결과](docs/RESULTS.md) · [직접 실행](#직접-실행해-보기)

![A은행을 끈 동안 B은행이 대신 결제하는 화면](docs/screen.png)

## 문제
은행 서버가 멈추면 잔액이 있어도 결제를 못 합니다. 다른 은행이 대신해 주려면 세 가지를 풀어야 합니다.
- 대행 은행은 고객의 지금 잔액을 모릅니다. 많이 승인하면 손실이 나고, 적게 승인하면 결제가 막힙니다.
- 답이 없는 은행이 꺼진 것인지, 연결만 끊긴 채 창구에서 돈을 내주고 있는지 알 수 없습니다.
- 답이 없던 결제가 사실은 처리됐을 수 있습니다. 다른 은행이 또 처리하면 돈이 두 번 나갑니다.

## 구조
```mermaid
flowchart LR
    S["가게"] --> H["중계 서버<br/>결제 결과를 한 번만 정함<br/>잔액은 모름"]
    H -- "평소" --> A["A은행<br/>자기 장부"]
    H -- "A은행이 멈추면" --> B["B은행<br/>대신 승인"]
    A -- "한도, 잔액, 연락 확인" --> B
    B -- "복구 뒤 대행 결과" --> A
    D["창구, ATM"] --> A
```
A은행은 B은행이, B은행은 C은행이, C은행은 A은행이 대신합니다.

## 승인 방식
| 방식 | 대행 은행의 판단 |
|---|---|
| 예약 한도 | 평소에 떼어 받은 한도 안에서만 승인 |
| 마지막 잔액 | 마지막으로 전해 받은 잔액까지 승인 |
| 혼합 | 떼어 받은 한도를 먼저 쓰고, 모자라면 마지막 잔액을 보고 고객당 상한까지 승인 |
| **혼합 개선판** | 혼합에 더해, 원 은행이 살아 있으면 직접 물어보고, 연락이 끊기면 두 은행이 서로의 몫을 남겨 둠 |

혼합 개선판은 앞의 방식들을 공격 실험에 넣어 뚫리는 것을 확인한 뒤 만들었습니다([설명](docs/DESIGN.md#6-혼합-개선판)).

## 결과
<!-- results:start (scripts/make-results-doc.py가 채운다. 손으로 고치지 않는다) -->
<!-- results:end -->

## 돈이 맞는지 확인한 방법
- 서버와 **같은 장부 코드**를 가상 시계와 가상 네트워크 위에서 돌리는 시뮬레이터를 만들었습니다. 은행 꺼짐, 연결 끊김, 복구 도중 다시 멈춤, 메시지 유실·중복·순서 바뀜을 무작위로 섞습니다.
- 장애가 끝나면 고객 잔액, 은행끼리 줄 돈과 받을 돈, 떼어 둔 한도가 1원까지 맞는지 검사합니다.
- 검사기를 믿을 수 있는지도 확인했습니다. 안전장치를 하나씩 끄면 이중 출금 같은 오류가 잡힙니다([결과](docs/RESULTS.md#3-안전장치를-하나씩-껐을-때)).

## 직접 실행해 보기
**GitHub Codespaces**: Codespace를 만든 뒤 터미널에서 실행하고, 포트 탭에서 9000번을 엽니다.
```
./scripts/demo.sh
```
**내 컴퓨터**: Java 21, Maven, Python 3, Docker가 필요합니다. 저장소 폴더에서 실행하고 http://localhost:9000 을 엽니다.
```
docker compose up -d
mvn -f server/pom.xml package -DskipTests
python lab/demo.py
```
**실험 다시 돌리기** (server 폴더에서)
```
java -jar target/bank-roaming.jar sim mode=main seeds=1..500
java -jar target/bank-roaming.jar sim mode=attack seeds=1..150
java -jar target/bank-roaming.jar sim mode=ablation seeds=1..60
java -jar target/bank-roaming.jar sim mode=sweep seeds=1..60
python ../lab/real.py 5
python ../scripts/make-results-doc.py
```

## 한계
가상 은행과 합성 결제라 승인율의 절댓값에는 의미가 없고 방식 사이의 차이만 볼 수 있습니다. 은행 사이 요청의 서명과 고객 본인 확인은 아직 없습니다. 손실을 어느 은행이 책임질지도 기술로 정할 수 없는 문제입니다. 자세한 내용은 [설계 8절](docs/DESIGN.md#8-한계)에 있습니다.
