-- 중계 서버 한 대. 잔액은 어디에도 저장하지 않는다.
create table if not exists payment (
  pid text primary key, home text not null, customer text not null, amount bigint not null, sig text,
  promised bigint not null default 0,   -- 이 번호보다 작은 순번의 말은 듣지 않겠다고 약속했다
  acc_ballot bigint not null default 0, -- 마지막으로 적어 둔 결과와 그 순번. 과반이 같은 순번에 적으면 확정이다
  status text, authorizer text, reason text, cancels text,
  decided boolean not null default false,
  touched_ms bigint not null, created_ms bigint not null, decided_ms bigint
);
create index if not exists payment_open on payment(touched_ms) where not decided;
create table if not exists bank_status (
  bank text primary key, state text not null, misses int not null default 0, since_ms bigint not null
);
create table if not exists cancel_out (
  bank text not null, home text not null, pid text not null, after_ms bigint not null, done boolean not null default false,
  primary key (pid, bank)
);
create index if not exists cancel_open on cancel_out(bank) where not done;
create table if not exists status_log (id bigserial primary key, bank text, state text, at_ms bigint);
