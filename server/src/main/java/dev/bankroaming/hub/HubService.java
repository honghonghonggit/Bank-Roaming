package dev.bankroaming.hub;

import dev.bankroaming.bank.BankService;
import dev.bankroaming.core.Db;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.hub.HubMsg.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 중계 서버 한 대가 DB에 남기는 것. 잔액은 모른다.
 * BankService처럼 메서드 하나가 트랜잭션 하나이고 통신은 하지 않는다. 호출 순서는 HubFlow에 있다.
 *
 * 결제 하나의 최종 결과는 중계 서버 과반이 같은 순번에 같은 결과를 적었을 때 확정된다(결제마다 따로 하는 Paxos).
 * 여기 있는 prepare와 accept는 "적는 쪽"의 규칙이다. 답을 보내기 전에 반드시 커밋한다.
 * 약속을 잊고 다시 켜지면 두 결과가 모두 과반을 얻을 수 있기 때문이다.
 */
public class HubService {
    /** UP 정상, DOWN 대행 중, CATCHUP 대행하면서 밀린 결과 반영 중, CUTOVER 마지막 반영을 위해 잠깐 멈춤 */
    public enum BankState { UP, DOWN, CATCHUP, CUTOVER }

    static final int MISSES_TO_DOWN = 3;
    static final long CUTOVER_BACKLOG = 20;
    /** 이만큼 조용하면 맡은 서버가 죽었다고 보고 이어받는다. 틀려도 느려질 뿐, 결과가 갈라지지는 않는다. */
    static final long LEASE_MS = 2400;
    /** 취소는 결과를 정한 서버가 먼저 보내고, 나머지는 그 서버가 죽었을 때를 대비해 늦게 보낸다. */
    static final long BACKUP_CANCEL_MS = 3000;

    private final Db db;
    private final LongSupplier clock;
    private final List<String> banks;
    private volatile boolean roaming = true, gate = true;
    private final long gateLimitMs;
    /** bank_status와 같은 내용. 결제마다 DB에서 읽지 않으려고 들고 있다. 바꾸는 곳은 heartbeat뿐이다. */
    private final Map<String, BankState> states = new ConcurrentHashMap<>();

    public HubService(Db db, List<String> banks, LongSupplier clock, long gateLimitMs) {
        this.db = db;
        this.banks = banks;
        this.clock = clock;
        this.gateLimitMs = gateLimitMs;
        for (var b : banks) initStatus(b);
    }

    private void initStatus(String b) {
        db.sql.sql("insert into bank_status values (?, 'UP', 0, ?) on conflict do nothing").params(b, clock.getAsLong()).update();
        states.put(b, BankState.valueOf(db.sql.sql("select state from bank_status where bank=?").param(b).query(String.class).single()));
    }

    public Db db() { return db; }
    public List<String> banks() { return banks; }
    public boolean roaming() { return roaming; }

    private volatile int standinCount = 2;
    public void useStandins(int n) { standinCount = n; }
    /** 은행마다 대신할 은행이 순서대로 정해져 있다. 은행들도 같은 규칙으로 한도를 나눠 준다. */
    public List<String> standinsOf(String bank) { return BankService.standinsOf(banks, bank, standinCount); }

    public BankState state(String bank) {
        return states.get(bank);
    }

    // ───────────── 결과 적기 ─────────────

    private record Row(Order order, long promised, long accBallot, Value value, boolean decided, long touched) {}

    private Row lock(Order o) {
        long now = clock.getAsLong();
        db.sql.sql("""
            insert into payment(pid, home, customer, amount, sig, touched_ms, created_ms) values (?,?,?,?,?,?,?)
            on conflict do nothing""").params(o.pid(), o.home(), o.customer(), o.amount(), o.sig(), now, now).update();
        return db.sql.sql("select * from payment where pid=? for update").param(o.pid()).query((r, n) -> new Row(
                new Order(r.getString("pid"), r.getString("home"), r.getString("customer"), r.getLong("amount"), r.getString("sig")),
                r.getLong("promised"), r.getLong("acc_ballot"),
                r.getString("status") == null ? null : new Value(r.getString("status"), r.getString("authorizer"), r.getString("reason"), r.getString("cancels")),
                r.getBoolean("decided"), r.getLong("touched_ms"))).single();
    }

    private static boolean same(Order a, Order b) {
        return a.home().equals(b.home()) && a.customer().equals(b.customer()) && a.amount() == b.amount();
    }

    public Promise prepare(Prepare q) {
        return db.tx(() -> {
            var r = lock(q.order());
            // 같은 번호에 내용이 다르면 앞 결제의 결과를 알려 주지 않는다.
            if (!same(r.order, q.order())) return new Promise(false, false, true, 0, r.promised, 0, null, null);
            if (r.decided) return new Promise(false, false, false, r.promised, r.promised, r.accBallot, null, r.value);
            if (q.ballot() <= r.promised) return new Promise(false, false, false, r.promised, r.promised, 0, null, null);
            // 같은 서버가 다시 맡는 것은 막지 않는다. 한 서버는 같은 결제를 한 번에 하나만 처리하므로 자기끼리 겹치지 않는다.
            if (!q.force() && r.promised > 0 && r.promised % 16 != q.ballot() % 16 && clock.getAsLong() - r.touched < LEASE_MS)
                return new Promise(false, true, false, r.promised, r.promised, 0, null, null);
            // 결과를 적다가 밀려나 다시 하는 것(force)은 "처리 중"으로 치지 않는다. 치면 느린 서버 하나가 결제를 계속 붙잡는다.
            db.sql.sql("update payment set promised=?, touched_ms=? where pid=?").params(q.ballot(), q.force() ? r.touched : clock.getAsLong(), q.order().pid()).update();
            return new Promise(true, false, false, r.promised, q.ballot(), r.accBallot, r.value, null);
        });
    }

    /**
     * 맡기에 실패했으면 "처리 중" 표시를 바로 내린다. 남겨 두면 가게가 번갈아 다시 보낼 때 두 서버가 서로의 표시에 막혀 끝나지 않는다.
     * 약속한 순번은 그대로 두므로 안전에는 영향이 없다.
     */
    public void release(String pid, long ballot) {
        db.sql.sql("update payment set touched_ms = least(touched_ms, ?) where pid=? and promised=? and not decided").params(clock.getAsLong() - LEASE_MS, pid, ballot).update();
    }

    /** 이 서버가 다음에 쓸 순번의 바닥. 자기가 약속한 것보다 커야 한다. */
    public long promised(String pid) {
        return db.sql.sql("select promised from payment where pid=?").param(pid).query(Long.class).optional().orElse(0L);
    }

    public Accepted accept(Accept q) {
        return db.tx(() -> {
            var r = lock(q.order());
            if (!same(r.order, q.order())) return new Accepted(false, r.promised);
            // 이미 확정된 결제는 어떤 순번으로 와도 결과가 같으므로 그대로 받아 준다.
            if (r.decided) return new Accepted(q.value().status().equals(r.value.status()) && Objects.equals(q.value().authorizer(), r.value.authorizer()), r.promised);
            if (q.ballot() < r.promised) return new Accepted(false, r.promised);
            var v = q.value();
            db.sql.sql("update payment set promised=?, acc_ballot=?, status=?, authorizer=?, reason=?, cancels=?, touched_ms=? where pid=?")
                    .params(q.ballot(), q.ballot(), v.status(), v.authorizer(), v.reason(), v.cancels(), clock.getAsLong(), q.order().pid()).update();
            return new Accepted(true, q.ballot());
        });
    }

    /** 과반이 적은 결과를 확정으로 남기고, 보내야 할 취소를 같은 트랜잭션에 적는다. mine은 이 서버가 정한 결제인지. */
    public void decide(Decided d, boolean mine) {
        db.run(() -> {
            var r = lock(d.order());
            if (r.decided || !same(r.order, d.order())) return;
            var v = d.value();
            long now = clock.getAsLong();
            db.sql.sql("update payment set decided=true, status=?, authorizer=?, reason=?, cancels=?, decided_ms=?, touched_ms=? where pid=?")
                    .params(v.status(), v.authorizer(), v.reason(), v.cancels(), now, now, d.order().pid()).update();
            for (var b : v.cancels() == null || v.cancels().isEmpty() ? new String[0] : v.cancels().split(","))
                db.sql.sql("insert into cancel_out(bank, home, pid, after_ms) values (?,?,?,?) on conflict do nothing")
                        .params(b, d.order().home(), d.order().pid(), mine ? now : now + BACKUP_CANCEL_MS).update();
        });
    }

    /** 오래 멈춰 있는 결제. 맡은 서버가 죽었고 가게도 다시 보내지 않은 것이다. */
    public List<Order> abandoned(long idleMs) {
        return db.sql.sql("select pid, home, customer, amount, sig from payment where not decided and touched_ms < ? order by touched_ms limit 50")
                .param(clock.getAsLong() - idleMs)
                .query((r, n) -> new Order(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5))).list();
    }

    // ───────────── 취소 보내기 ─────────────

    public record CancelJob(String bank, String home, String pid) {}

    public List<CancelJob> openCancels(String bank) {
        return db.sql.sql("select bank, home, pid from cancel_out where bank=? and not done and after_ms <= ? order by after_ms, pid limit 100")
                .params(bank, clock.getAsLong()).query((r, n) -> new CancelJob(r.getString(1), r.getString(2), r.getString(3))).list();
    }

    public void cancelDone(CancelDone c) { db.sql.sql("update cancel_out set done=true where pid=? and bank=?").params(c.pid(), c.bank()).update(); }

    // ───────────── 은행 상태 판단 ─────────────

    /**
     * 주기적인 상태 확인 결과를 반영한다. 은행 상태는 중계 서버마다 따로 판단한다.
     * 서로 다르게 봐도 결제 결과는 하나로 정해지고, 어느 은행에 먼저 물어보는지만 달라진다.
     *
     * @param behind 아직 원 은행에 반영되지 않은 대행 수(진행 중인 것 포함). 알아내지 못했으면 null
     */
    public BankState heartbeat(String bank, boolean alive, Long behind) {
        var after = db.tx(() -> {
            var row = db.sql.sql("select state, misses, since_ms from bank_status where bank=? for update").param(bank)
                    .query((r, n) -> new Object[]{BankState.valueOf(r.getString(1)), r.getInt(2), r.getLong(3)}).single();
            var st = (BankState) row[0];
            int misses = alive ? 0 : (int) row[1] + 1;
            long waited = clock.getAsLong() - (long) row[2];
            var next = st;
            if (!alive) {
                if (misses >= MISSES_TO_DOWN || st == BankState.CATCHUP || st == BankState.CUTOVER) next = BankState.DOWN;
            } else if (st == BankState.DOWN) {
                next = gate && roaming ? BankState.CATCHUP : BankState.UP;
            } else if (st == BankState.CATCHUP) {
                if (behind != null && behind <= CUTOVER_BACKLOG) next = BankState.CUTOVER;
                // 대행 은행까지 멈춰 있으면 끝없이 기다리게 된다. 정해 둔 시간이 지나면 그냥 연다.
                else if (waited > gateLimitMs) next = BankState.UP;
            } else if (st == BankState.CUTOVER) {
                long cancels = db.num("select count(*) from cancel_out where home=? and not done", bank);
                if ((behind != null && behind == 0 && cancels == 0) || waited > gateLimitMs) next = BankState.UP;
            }
            if (next != st) {
                db.sql.sql("update bank_status set state=?, misses=?, since_ms=? where bank=?").params(next.name(), misses, clock.getAsLong(), bank).update();
                db.sql.sql("insert into status_log(bank, state, at_ms) values (?,?,?)").params(bank, next.name(), clock.getAsLong()).update();
            } else if (misses != (int) row[1]) {
                db.sql.sql("update bank_status set misses=? where bank=?").params(misses, bank).update();
            }
            return next;
        });
        states.put(bank, after);
        return after;
    }

    public void useMode(boolean roaming, boolean gate) { this.roaming = roaming; this.gate = gate; }

    public void reset(boolean roaming, boolean gate) {
        useMode(roaming, gate);
        db.run(() -> {
            db.sql.sql("truncate payment, bank_status, cancel_out, status_log restart identity").update();
            banks.forEach(this::initStatus);
        });
    }
}
