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
if ! sudo runuser -u postgres -- psql -Atc "select 1 from pg_roles where rolname='roaming'" | grep -q 1; then
  sudo runuser -u postgres -- psql -v ON_ERROR_STOP=1 -q < scripts/setup-db.sql
fi
[ -f server/target/bank-roaming.jar ] || { echo "빌드 중입니다(몇 분 걸릴 수 있음)"; mvn -B -q -f server/pom.xml package -DskipTests; }
[ "${1:-}" = setup ] || exec python3 lab/demo.py
