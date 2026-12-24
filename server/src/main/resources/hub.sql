-- 중계 서버. 잔액은 어디에도 저장하지 않는다.
create table if not exists payment (
  pid text primary key, home text not null, customer text not null, amount bigint not null,
  state text not null,            -- HOME, STANDIN, WAIT, APPROVED, DECLINED
  authorizer text, reason text,
  created_ms bigint not null, decided_ms bigint
);
create index if not exists payment_open on payment(home, state) where state in ('HOME','STANDIN','WAIT');
create table if not exists bank_status (
  bank text primary key, state text not null, misses int not null default 0, since_ms bigint not null
);
create table if not exists cancel_out (
  id bigserial primary key, bank text not null, home text not null, pid text not null, done boolean not null default false
);
create index if not exists cancel_open on cancel_out(bank) where not done;
create table if not exists status_log (id bigserial primary key, bank text, state text, at_ms bigint);
