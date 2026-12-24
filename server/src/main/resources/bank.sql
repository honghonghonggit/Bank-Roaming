-- 은행 한 곳의 장부. 금액은 모두 원 단위 정수다.
create table if not exists account (
  id text primary key,
  balance bigint not null,
  held bigint not null default 0 check (held >= 0),   -- 대행 은행에 떼어 준 한도. 고객은 balance - held 만 쓸 수 있다
  version bigint not null default 1,                  -- 바뀔 때마다 1 증가. 늦게 도착한 옛 잔액을 가려낸다
  pubkey text,                                        -- 고객 서명을 확인할 공개키
  min_balance bigint not null                         -- 가장 낮았던 잔액. 초과 지출 측정용
);
create table if not exists entry (                    -- 복식부기 분개. 한 pid 안에서 합이 0이어야 한다
  id bigserial primary key,
  pid text not null, kind text not null, account text not null, amount bigint not null
);
create table if not exists payment (                  -- 우리 고객의 결제. 우리가 뺐든 대행됐든 한 줄
  pid text primary key, customer text, amount bigint, via text,
  paid_to text,                                       -- 고객 돈이 지금 가 있는 계정. 비어 있으면 고객에게 있다
  self boolean not null default false,                -- 우리가 직접 뺀 적이 있다
  dead boolean not null default false,                -- 중계 서버가 거절로 확정했다
  state text not null                                 -- NEW, DEBITED, DECLINED, STANDIN, CANCELLED
);
create table if not exists claim (                    -- 다른 은행이 "내가 대신 냈다"고 알려 온 것
  pid text, bank text, state text not null, seq bigserial, primary key (pid, bank)
);
create table if not exists reclaim (                  -- 떼어 준 한도를 돌려받는 요청
  rid text, bank text, customer text not null, want bigint not null, got bigint, primary key (rid, bank)
);
create table if not exists share (                    -- 대행 은행마다 어디까지 알렸는지
  customer text, bank text, key_sent boolean not null default false, snap_sent bigint not null default 0, primary key (customer, bank)
);
create table if not exists grant_out (                -- 떼어 준 한도를 알리는 요청
  id bigserial primary key, bank text not null, customer text not null, amount bigint not null, acked boolean not null default false
);
create table if not exists dispute (                  -- 고객 서명이 맞지 않아 반영을 거부한 대행 결과
  id bigserial primary key, pid text not null, bank text not null, customer text, amount bigint
);
-- 아래는 다른 은행 고객을 대신해 줄 때 쓰는 표
create table if not exists right_in (
  home text, customer text, pubkey text,
  remaining bigint not null default 0,                -- 받은 한도 중 남은 금액
  snap_free bigint not null default 0, snap_version bigint not null default 0,
  pending_credit bigint not null default 0 check (pending_credit >= 0), -- 한도 밖에서 승인했고 원 은행이 아직 반영 안 한 금액
  primary key (home, customer)
);
create table if not exists standin (
  pid text primary key, home text, customer text, amount bigint,
  quota bigint not null default 0, credit bigint not null default 0, credit_open boolean not null default false,
  sig text,                                           -- 고객 서명. 원 은행에 증거로 넘긴다
  state text not null                                 -- NEW, APPROVED, DECLINED, CANCELLED
);
create table if not exists borrow (                   -- 한도가 모자라 다른 대행 은행에서 빌리는 요청
  pid text primary key, lender text not null, home text not null, customer text not null, amount bigint not null, sig text, want bigint not null, got bigint
);
create table if not exists advice (                   -- 원 은행에 알려야 할 대행 결과(아웃박스)
  seq bigserial primary key, home text not null, pid text not null, kind text not null, acked boolean not null default false
);
create index if not exists advice_open on advice(home, seq) where not acked;
create table if not exists grant_in (home text, id bigint, primary key (home, id));
create table if not exists reclaim_in (home text, rid text, got bigint not null, primary key (home, rid));
