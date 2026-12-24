# 은행 재난 로밍 작업 규칙

작업 전에 docs/DESIGN.md를 먼저 읽는다. 설계가 바뀌면 해당 절을 고친다.

- 한국어로 답한다. 요청한 범위만 하고 수정은 최소로 한다.
- main에서 바로 작업하고 커밋한다. 커밋에 Claude를 공동 작성자로 남기지 않는다. 레포에 실명을 넣지 않는다.
- 모두 합성 데이터다. "세계 최초"라고 쓰지 않는다.
- 수치는 scripts/make-results-doc.py가 results/에서 만든다. docs/RESULTS.md와 README의 결과 부분은 손으로 고치지 않는다.
- 비교 실험은 모든 방식에 같은 시드를 쓴다.
- BankService와 HubService의 메서드는 트랜잭션 하나로 끝내고 통신을 넣지 않는다.
- BankServer의 호출 순서를 바꾸면 sim/World.java도 같이 바꾼다. 중계 서버의 순서는 HubFlow 한 곳에만 있다.
- 핵심 규칙이 바뀌면 docs/CODE_GUIDE.md도 고친다.
