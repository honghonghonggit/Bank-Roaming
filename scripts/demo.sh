#!/usr/bin/env bash
# GitHub Codespaces에서 준비와 실행을 한 번에 한다.
#   ./scripts/demo.sh          시연 화면 띄우기(Ctrl+C로 끝냄)
#   ./scripts/demo.sh setup    DB와 빌드 준비(Codespace를 만들 때 자동 실행)
set -euo pipefail
cd "$(dirname "$0")/.."

start_db() {
  sudo service postgresql start >/dev/null
  for _ in $(seq 30); do pg_isready -q -h localhost && return; sleep 1; done
  echo "PostgreSQL이 뜨지 않았습니다"; exit 1
}

start_db
db() { sudo runuser -u postgres -- psql -v ON_ERROR_STOP=1 -q "$@"; }
# 예전 버전으로 만든 DB는 표 구성이 달라 서버가 제대로 돌지 않는다. 들어 있는 것은 모두 합성 데이터라 지우고 다시 만든다.
current() {
  [ "$(db -Atc "select count(*) from pg_database where datname = 'demo_h3'")" = 1 ] || return 1
  [ "$(db -d demo_a -Atc "select to_regclass('account') is null or to_regclass('borrow') is not null")" = t ]
}
if ! current; then
  for d in roaming_sim {demo,lab}_{a,b,c,hub,h1,h2,h3}; do db -c "drop database if exists $d" 2>/dev/null; done
  db -c "drop role if exists roaming" 2>/dev/null
  db < scripts/setup-db.sql
fi
[ -f server/target/bank-roaming.jar ] || { echo "빌드 중입니다(몇 분 걸릴 수 있음)"; mvn -B -q -f server/pom.xml package -DskipTests; }
[ "${1:-}" = setup ] || exec python3 lab/demo.py
