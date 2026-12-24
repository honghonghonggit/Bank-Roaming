package dev.bankroaming.bank;

import dev.bankroaming.core.Db;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 은행 한 곳의 장부 규칙. 메서드 하나가 트랜잭션 하나이고 네트워크 호출은 하지 않는다.
 * 그래서 서버가 어느 순간에 죽어도 "메서드 실행 전" 아니면 "커밋 후" 둘 중 하나가 된다.
 *
 * 잠금 순서는 항상 결제(payment, standin) 다음 계좌(account, right_in)다.
 */
public class BankService {
    public final String id;
    private final Db db;
    private final LongSupplier clock;
    private volatile Policy policy;

    public BankService(String id, Db db, Policy policy, LongSupplier clock) {
        this.clock = clock;
        this.id = id;
        this.db = db;
        this.policy = policy;
    }

    public Policy policy() { return policy; }
    public void usePolicy(Policy p) { policy = p; }
    public Db db() { return db; }

    // ───────────── 연락 확인 (LEASE 방식) ─────────────
    //
    // 원 은행은 대행 은행에 주기적으로 "나 살아 있고, 안 알려 준 결과 있어?"라고 묻는다.
    //  - 원 은행: 마지막으로 "없다"는 답을 받은 질문을 보낸 뒤 LEASE_MS가 지나면, 대행 은행이 승인을 시작했을 수
    //    있다고 보고 대행 은행이 쓸 수 있는 몫을 남겨 둔다.
    //  - 대행 은행: 마지막 질문을 받은 뒤 LEASE_MS가 지나야 한도 밖 승인을 시작한다.
    // 질문은 받은 시각보다 먼저 보냈으므로 원 은행이 항상 먼저 조심하기 시작한다. 두 서버의 시각이 같을 필요는
    // 없고, 시간이 흐르는 빠르기만 비슷하면 된다. 값은 메모리에만 둬서 재시작하면 자동으로 "모름"이 된다.

    public static final long LEASE_MS = 1000;
    private volatile long confirmedAt = Long.MIN_VALUE / 2;
    private volatile long startedAt = Long.MIN_VALUE / 2;
    private final Map<String, Long> heardAt = new ConcurrentHashMap<>();

    /** 서버가 다시 켜졌을 때. 꺼지기 직전에 질문을 받았을 수 있으므로 방금 받은 것으로 친다. */
    public void started() {
        confirmedAt = Long.MIN_VALUE / 2;
        heardAt.clear();
        startedAt = clock.getAsLong();
    }

    /** 대행 은행 쪽: 원 은행의 질문에 답한다. */
    public long answerSync(String home) {
        heardAt.put(home, clock.getAsLong());
        return pendingAdvices(home);
    }

    /** 원 은행 쪽: 답을 받았다. */
    public void syncAnswered(long sentAt, long pending) { if (pending == 0) confirmedAt = Math.max(confirmedAt, sentAt); }

    private boolean unsure() { return policy.usesLease() && clock.getAsLong() - confirmedAt >= LEASE_MS; }

    private boolean homeRecentlyAlive(String home) {
        return clock.getAsLong() - heardAt.getOrDefault(home, startedAt) <= LEASE_MS;
    }

    // ───────────── 우리 고객의 결제 ─────────────

    /** 중계 서버를 거쳐 온 결제. */
    public Reply debit(Order o, boolean lastTry) { return withdraw(o, "HUB", "CLEARING", lastTry); }

    /** 지점, ATM처럼 중계 서버를 거치지 않는 출금. 중계 서버와 끊겨도 계속된다. */
    public Reply direct(Order o, boolean lastTry) { return withdraw(o, "DIRECT", "CASH", lastTry); }

    private Reply withdraw(Order o, String via, String to, boolean lastTry) {
        return db.tx(() -> {
            var p = lockPayment(o.pid());
            switch (p.state) {
                case "DEBITED": return Reply.ok();
                case "DECLINED": return Reply.no("INSUFFICIENT");
                // 취소가 원래 요청보다 먼저 도착했을 수 있다. 표시를 남겨 뒀으므로 늦게 온 출금은 거절한다.
                case "CANCELLED": return Reply.no("CANCELLED");
                // 대행 은행이 이미 처리했다. 여기서 또 빼면 고객 돈이 두 번 나간다.
                case "STANDIN": return new Reply("STANDIN", null);
                default:
            }
            var a = lockAccount(o.customer());
            if (a == null) {
                savePayment(o.pid(), o.customer(), o.amount(), 0, via, "DECLINED");
                return Reply.no("NO_ACCOUNT");
            }
            long keep = unsure() ? Math.min(policy.cap(), Math.max(0, a.exposed / 2)) : 0;
            if (a.balance - a.held - keep >= o.amount()) {
                change(o.customer(), -o.amount(), 0);
                post(o.pid(), via, o.customer(), to, o.amount());
                savePayment(o.pid(), o.customer(), o.amount(), 0, via, "DEBITED");
                return Reply.ok();
            }
            if (a.balance >= o.amount() && a.balance - a.held < o.amount() && !lastTry) {
                // 돈은 있는데 일부가 대행 한도로 묶여 있다. 모자란 만큼 돌려받는 요청을 남긴다.
                long want = o.amount() - (a.balance - a.held);
                db.sql.sql("insert into reclaim(rid, customer, want) values (?,?,?) on conflict do nothing")
                        .params(o.pid(), o.customer(), want).update();
                return new Reply("NEED_RECLAIM", null);
            }
            savePayment(o.pid(), o.customer(), o.amount(), 0, via, "DECLINED");
            return Reply.no(a.balance < o.amount() ? "INSUFFICIENT" : a.balance - a.held >= o.amount() ? "UNSURE" : "TIED");
        });
    }

    public void deposit(String pid, String customer, long amount) {
        db.run(() -> {
            if (!lockPayment(pid).state.equals("NEW")) return;
            lockAccount(customer);
            change(customer, amount, 0);
            post(pid, "DEPOSIT", "CASH", customer, amount);
            savePayment(pid, customer, amount, 0, "DEPOSIT", "DEPOSITED");
        });
    }

    /** 중계 서버가 거절로 확정한 결제를 취소한다. 결제가 아직 도착하지 않았어도 표시를 남긴다. */
    public void cancelDebit(String pid) {
        db.run(() -> cancelLocked(lockPayment(pid), pid, null));
    }

    private void cancelLocked(PaymentRow p, String pid, String standinBank) {
        switch (p.state) {
            case "DEBITED" -> {
                lockAccount(p.customer);
                change(p.customer, p.amount, 0);
                post(pid, "CANCEL", "CLEARING", p.customer, p.amount);
                setState(pid, "CANCELLED");
            }
            case "STANDIN" -> {
                // 대행 은행은 쓴 한도를 되살리므로 우리도 같은 금액을 다시 묶어 둔다.
                lockAccount(p.customer);
                change(p.customer, p.amount, p.quota);
                post(pid, "CANCEL", "DUE_TO:" + p.via, p.customer, p.amount);
                setState(pid, "CANCELLED");
            }
            case "NEW", "DECLINED" -> {
                if (policy.safety().tombstone()) setState(pid, "CANCELLED");
                else db.sql.sql("delete from payment where pid=? and state='NEW'").param(pid).update();
            }
            default -> { }
        }
    }

    // ───────────── 복구 뒤 대행 결과 반영 ─────────────

    /** 대행 은행이 보낸 결과를 우리 장부에 옮긴다. 순서가 바뀌거나 여러 번 와도 결과가 같다. */
    public List<AdviceAck> applyAdvices(AdviceBatch batch) {
        var acks = new ArrayList<AdviceAck>();
        for (var ad : batch.items()) acks.add(db.tx(() -> applyOne(batch.from(), ad)));
        return acks;
    }

    private AdviceAck applyOne(String from, Advice ad) {
        var p = lockPayment(ad.pid());
        if (ad.kind().equals("CANCEL")) {
            cancelLocked(p, ad.pid(), from);
        } else {
            switch (p.state) {
                case "STANDIN", "CANCELLED" -> { }
                case "DEBITED" -> {
                    // 응답만 늦었을 뿐 우리도 이미 돈을 뺐다. 고객에게서 또 빼지 않고 줄 곳만 대행 은행으로 바꾼다.
                    lockAccount(ad.customer());
                    boolean match = policy.safety().matchOriginal();
                    change(ad.customer(), match ? 0 : -ad.amount(), -ad.quota());
                    post(ad.pid(), "MATCH", match ? "CLEARING" : ad.customer(), "DUE_TO:" + from, ad.amount());
                    savePayment(ad.pid(), ad.customer(), ad.amount(), ad.quota(), from, "STANDIN");
                }
                default -> {
                    // 잔액이 모자라도 반영한다. 가게에는 이미 지급됐으므로 마이너스 잔액이 실제 손실이다.
                    lockAccount(ad.customer());
                    change(ad.customer(), -ad.amount(), -ad.quota());
                    post(ad.pid(), "STANDIN", ad.customer(), "DUE_TO:" + from, ad.amount());
                    savePayment(ad.pid(), ad.customer(), ad.amount(), ad.quota(), from, "STANDIN");
                }
            }
        }
        var a = lockAccount(ad.customer());
        return new AdviceAck(ad.seq(), ad.customer(), a.balance - a.held, a.version);
    }

    // ───────────── 평소에 대행 은행에 맡겨 두는 정보 ─────────────

    /**
     * 떼어 둔 한도를 목표치까지 채운다. 반드시 우리 쪽에서 먼저 묶고 나서 알린다.
     * 반대로 하면 알린 직후 우리가 죽었을 때 같은 돈을 양쪽에서 쓸 수 있다.
     */
    public void refill() {
        if (!policy.usesQuota()) return;
        db.sql.sql("""
            with t as (
              select id, balance * ? / 100 - held as need from account
              where balance > 0 and balance * ? / 100 - held >= greatest(1000, balance * ? / 1000)
              order by id for update),
            u as (update account a set held = held + t.need, version = version + 1 from t where a.id = t.id)
            insert into grant_out(customer, amount) select id, need from t
            """).params(policy.quotaPct(), policy.quotaPct(), policy.quotaPct()).update();
    }

    public GrantBatch openGrants() {
        return new GrantBatch(id, db.sql.sql("select id, customer, amount from grant_out where not acked order by customer, id limit 500")
                .query((r, n) -> new Grant(r.getLong(1), r.getString(2), r.getLong(3))).list());
    }

    public void ackGrants(List<Long> ids) {
        if (!ids.isEmpty()) db.sql.sql("update grant_out set acked = true where id in (:ids)").param("ids", ids).update();
    }

    public SnapshotBatch openSnapshots() {
        if (!policy.usesSnapshot()) return new SnapshotBatch(id, List.of());
        return new SnapshotBatch(id, db.sql.sql("""
                update account set exposed = balance - held where version > snap_sent
                returning id, exposed, version""")
                .query((r, n) -> new Snapshot(r.getString(1), r.getLong(2), r.getLong(3))).list());
    }

    public void ackSnapshots(List<Snapshot> sent) {
        db.run(() -> sent.forEach(s -> db.sql.sql("update account set snap_sent = greatest(snap_sent, ?) where id = ?")
                .params(s.version(), s.customer()).update()));
    }

    public List<Reclaim> openReclaims() {
        return db.sql.sql("select rid, customer, want from reclaim where got is null order by rid limit 200")
                .query((r, n) -> new Reclaim(id, r.getString(1), r.getString(2), r.getLong(3))).list();
    }

    public Reclaim reclaimOf(String rid) {
        return db.sql.sql("select rid, customer, want from reclaim where rid = ?").param(rid)
                .query((r, n) -> new Reclaim(id, r.getString(1), r.getString(2), r.getLong(3))).single();
    }

    /** 대행 은행이 한도를 줄였다고 확인한 금액만 푼다. 같은 응답이 두 번 와도 한 번만 푼다. */
    public void applyReclaim(Reclaim q, long got) {
        db.run(() -> {
            lockAccount(q.customer());
            int first = db.sql.sql("update reclaim set got = ? where rid = ? and got is null").params(got, q.rid()).update();
            if (first == 1) change(q.customer(), 0, -got);
        });
    }

    // ───────────── 다른 은행 고객을 대신해 주는 쪽 ─────────────

    public Reply authorizeStandin(Order o, boolean lastTry) {
        return db.tx(() -> {
            db.sql.sql("insert into standin(pid, state) values (?, 'NEW') on conflict do nothing").param(o.pid()).update();
            String state = db.sql.sql("select state from standin where pid = ? for update").param(o.pid()).query(String.class).single();
            switch (state) {
                case "APPROVED": return Reply.ok();
                case "DECLINED", "CANCELLED": return Reply.no(state);
                default:
            }
            db.sql.sql("insert into right_in(home, customer) values (?,?) on conflict do nothing").params(o.home(), o.customer()).update();
            var r = db.sql.sql("select remaining, snap_free, pending_credit from right_in where home=? and customer=? for update")
                    .params(o.home(), o.customer())
                    .query((x, n) -> new long[]{x.getLong(1), x.getLong(2), x.getLong(3)}).single();
            long quota = policy.usesQuota() ? Math.min(r[0], o.amount()) : 0;
            long credit = o.amount() - quota;
            if (credit > 0 && policy.usesLease() && homeRecentlyAlive(o.home())) {
                // 원 은행이 살아 있을 수 있다. 추측하지 말고 물어본다. 물어봐도 답이 없으면 아직은 승인하지 않는다.
                if (!lastTry) return new Reply("NEED_HOME", null);
                return declineStandin(o, "HOME_MAYBE_ALIVE");
            }
            // 한도 밖 승인은 아직 원 은행에 반영되지 않은 금액(pending_credit)까지 합쳐서 센다.
            long allowed = switch (policy.kind()) {
                case NONE, RESERVED -> 0;
                case FIXED -> policy.cap() - r[2];
                case SNAPSHOT -> r[1] - r[2];
                case HYBRID -> Math.min(policy.cap(), r[1]) - r[2];
                // 나머지 절반은 연락이 끊긴 원 은행이 직접 출금에 쓴다.
                case LEASE -> Math.min(policy.cap(), r[1] / 2) - r[2];
            };
            if (credit > 0 && credit > allowed) return declineStandin(o, "STANDIN_LIMIT");
            db.sql.sql("update right_in set remaining = remaining - ?, pending_credit = pending_credit + ? where home=? and customer=?")
                    .params(quota, credit, o.home(), o.customer()).update();
            db.sql.sql("update standin set home=?, customer=?, amount=?, quota=?, credit=?, credit_open=true, state='APPROVED' where pid=?")
                    .params(o.home(), o.customer(), o.amount(), quota, credit, o.pid()).update();
            post(o.pid(), "STANDIN", "DUE_FROM:" + o.home(), "CLEARING", o.amount());
            // 승인과 "알려야 할 목록"을 한 트랜잭션에 넣는다. 승인 직후 죽어도 알림이 사라지지 않는다.
            advise(o.home(), o.pid(), "APPROVE");
            return Reply.ok();
        });
    }

    private Reply declineStandin(Order o, String why) {
        db.sql.sql("update standin set home=?, customer=?, amount=?, state='DECLINED' where pid=?")
                .params(o.home(), o.customer(), o.amount(), o.pid()).update();
        return Reply.no(why);
    }

    public void cancelStandin(String pid, String home) {
        db.run(() -> {
            db.sql.sql("insert into standin(pid, home, state) values (?, ?, 'NEW') on conflict do nothing").params(pid, home).update();
            var s = db.sql.sql("select state, customer, amount, quota, credit, credit_open from standin where pid=? for update").param(pid)
                    .query((r, n) -> new StandinRow(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getBoolean(6))).single();
            if (s.state.equals("CANCELLED")) return;
            if (s.state.equals("APPROVED")) {
                db.sql.sql("update right_in set remaining = remaining + ?, pending_credit = pending_credit - ? where home=? and customer=?")
                        .params(s.quota, s.open ? s.credit : 0, home, s.customer).update();
                post(pid, "CANCEL", "CLEARING", "DUE_FROM:" + home, s.amount);
                advise(home, pid, "CANCEL");
            } else if (!policy.safety().tombstone()) {
                db.sql.sql("delete from standin where pid=? and state='NEW'").param(pid).update();
                return;
            }
            db.sql.sql("update standin set state='CANCELLED', credit_open=false where pid=?").param(pid).update();
        });
    }

    private record StandinRow(String state, String customer, long amount, long quota, long credit, boolean open) {}

    private void advise(String home, String pid, String kind) {
        db.sql.sql("insert into advice(home, pid, kind) values (?,?,?)").params(home, pid, kind).update();
    }

    public AdviceBatch openAdvices(String home) {
        return new AdviceBatch(id, db.sql.sql("""
                select a.seq, a.pid, a.kind, s.customer, s.amount, s.quota from advice a join standin s using (pid)
                where a.home = ? and not a.acked order by a.seq limit 200""").param(home)
                .query((r, n) -> new Advice(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6))).list());
    }

    public long pendingAdvices(String home) {
        return db.num("select count(*) from advice where home = ? and not acked", home);
    }

    /**
     * 반영 확인. "아직 반영 안 됨" 금액을 줄이는 것과 새 잔액을 받는 것을 반드시 같이 한다.
     * 따로 하면 그 사이에 옛 잔액만 보고 같은 돈을 한 번 더 승인할 수 있다.
     */
    public void ackAdvices(String home, List<AdviceAck> acks) {
        for (var k : acks) db.run(() -> {
            String pid = db.sql.sql("select pid from advice where seq = ?").param(k.seq()).query(String.class).single();
            var s = db.sql.sql("select credit, credit_open from standin where pid = ? for update").param(pid)
                    .query((r, n) -> r.getBoolean(2) ? r.getLong(1) : -1L).single();
            if (db.sql.sql("update advice set acked = true where seq = ? and not acked").param(k.seq()).update() == 0) return;
            saveSnapshot(home, new Snapshot(k.customer(), k.free(), k.version()));
            if (s >= 0) {
                db.sql.sql("update right_in set pending_credit = pending_credit - ? where home=? and customer=?").params(s, home, k.customer()).update();
                db.sql.sql("update standin set credit_open = false where pid = ?").param(pid).update();
            }
        });
    }

    public void receiveGrants(GrantBatch b) {
        db.run(() -> b.items().forEach(g -> {
            if (db.sql.sql("insert into grant_in values (?,?) on conflict do nothing").params(b.home(), g.id()).update() == 0) return;
            db.sql.sql("""
                insert into right_in(home, customer, remaining) values (?,?,?)
                on conflict (home, customer) do update set remaining = right_in.remaining + excluded.remaining""")
                    .params(b.home(), g.customer(), g.amount()).update();
        }));
    }

    public void receiveSnapshots(SnapshotBatch b) {
        db.run(() -> b.items().forEach(s -> saveSnapshot(b.home(), s)));
    }

    private void saveSnapshot(String home, Snapshot s) {
        // 네트워크에서 순서가 바뀌어 옛 잔액이 나중에 올 수 있다. 번호가 더 큰 것만 받는다.
        String guard = policy.safety().snapshotVersion() ? " where right_in.snap_version < excluded.snap_version" : "";
        db.sql.sql("""
            insert into right_in(home, customer, snap_free, snap_version) values (?,?,?,?)
            on conflict (home, customer) do update set snap_free = excluded.snap_free, snap_version = excluded.snap_version""" + guard)
                .params(home, s.customer(), s.free(), s.version()).update();
    }

    /** 원 은행이 한도를 돌려 달라고 할 때. 우리 쪽을 먼저 줄이고 그 금액을 답한다. */
    public long reclaim(Reclaim q) {
        return db.tx(() -> {
            var r = db.sql.sql("select remaining from right_in where home=? and customer=? for update").params(q.home(), q.customer())
                    .query(Long.class).optional().orElse(0L);
            var done = db.sql.sql("select got from reclaim_in where home=? and rid=?").params(q.home(), q.rid()).query(Long.class).optional();
            if (done.isPresent()) return done.get();
            long got = Math.min(r, q.want());
            db.sql.sql("insert into reclaim_in values (?,?,?)").params(q.home(), q.rid(), got).update();
            db.sql.sql("update right_in set remaining = remaining - ? where home=? and customer=?").params(got, q.home(), q.customer()).update();
            return got;
        });
    }

    // ───────────── 공통 ─────────────

    private record PaymentRow(String state, String customer, long amount, long quota, String via) {}
    private record AccountRow(long balance, long held, long version, long exposed) {}

    private PaymentRow lockPayment(String pid) {
        db.sql.sql("insert into payment(pid, state) values (?, 'NEW') on conflict do nothing").param(pid).update();
        return db.sql.sql("select state, customer, amount, quota, via from payment where pid = ? for update").param(pid)
                .query((r, n) -> new PaymentRow(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getString(5))).single();
    }

    private AccountRow lockAccount(String customer) {
        return db.sql.sql("select balance, held, version, exposed from account where id = ? for update").param(customer)
                .query((r, n) -> new AccountRow(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4))).optional().orElse(null);
    }

    private void change(String customer, long dBalance, long dHeld) {
        db.sql.sql("""
            update account set balance = balance + ?, held = held + ?, version = version + 1,
              min_balance = least(min_balance, balance + ?) where id = ?""").params(dBalance, dHeld, dBalance, customer).update();
    }

    private void savePayment(String pid, String customer, long amount, long quota, String via, String state) {
        db.sql.sql("update payment set customer=?, amount=?, quota=?, via=?, state=? where pid=?")
                .params(customer, amount, quota, via, state, pid).update();
    }

    private void setState(String pid, String state) {
        db.sql.sql("update payment set state=? where pid=?").params(state, pid).update();
    }

    private void post(String pid, String kind, String from, String to, long amount) {
        db.sql.sql("insert into entry(pid, kind, account, amount) values (?,?,?,?), (?,?,?,?)")
                .params(pid, kind, from, -amount, pid, kind, to, amount).update();
    }

    /** 실험과 시연을 시작할 때 장부를 비우고 고객을 만든다. */
    public void reset(java.util.Map<String, Long> customers, Policy newPolicy) {
        policy = newPolicy;
        started();
        db.run(() -> {
            db.sql.sql("truncate account, entry, payment, reclaim, grant_out, right_in, standin, advice, grant_in, reclaim_in restart identity").update();
            customers.forEach((c, b) -> {
                db.sql.sql("insert into account(id, balance, min_balance) values (?,?,?)").params(c, b, b).update();
                post("open-" + c, "OPEN", "CASH", c, b);
            });
        });
    }
}
