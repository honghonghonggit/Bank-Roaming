package dev.bankroaming.hub;

import dev.bankroaming.core.Db;
import dev.bankroaming.core.Msg.*;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 결제를 어느 은행으로 보낼지와 최종 결과를 정한다. 잔액은 모른다.
 * BankService처럼 메서드 하나가 트랜잭션 하나이고, 실제 호출은 바깥(HubServer, 시뮬레이터)이 한다.
 *
 * 핵심 규칙: 결제 하나의 최종 결과는 여기서 한 번만 정한다. 답을 못 받은 은행에는 취소를 끝까지 보낸다.
 */
public class HubService {
    public enum Next { HOME, STANDIN, WAIT, DONE, BUSY }
    /** UP 정상, DOWN 대행 중, CATCHUP 대행하면서 밀린 결과 반영 중, CUTOVER 마지막 반영을 위해 잠깐 멈춤 */
    public enum BankState { UP, DOWN, CATCHUP, CUTOVER }
    public record Step(Next next, String status, String reason, String authorizer) {}

    static final int MISSES_TO_DOWN = 3;
    static final long CUTOVER_BACKLOG = 20;

    private final Db db;
    private final LongSupplier clock;
    private final List<String> banks;
    private volatile boolean roaming = true;
    private volatile boolean gate = true;
    private final long gateLimitMs;

    public HubService(Db db, List<String> banks, LongSupplier clock, long gateLimitMs) {
        this.db = db;
        this.banks = banks;
        this.clock = clock;
        this.gateLimitMs = gateLimitMs;
        for (var b : banks) initStatus(b);
    }

    private void initStatus(String b) {
        db.sql.sql("insert into bank_status values (?, 'UP', 0, ?) on conflict do nothing").params(b, clock.getAsLong()).update();
    }

    public Db db() { return db; }
    public List<String> banks() { return banks; }

    /** 은행마다 대행 은행이 정해져 있다(목록의 다음 은행). */
    public String standinOf(String bank) { return banks.get((banks.indexOf(bank) + 1) % banks.size()); }

    public BankState state(String bank) {
        return BankState.valueOf(db.sql.sql("select state from bank_status where bank=?").param(bank).query(String.class).single());
    }

    /** 결제 접수. 같은 pid가 다시 오면 새로 처리하지 않고 이미 정해진 결과를 준다. */
    public Step accept(Order o) {
        return db.tx(() -> {
            // 상태 행을 공유 잠금으로 읽는다. 전환 순간에 옛 상태를 보고 대행으로 새는 결제를 막는다.
            var st = lockShared(o.home());
            var next = route(st);
            int fresh = db.sql.sql("""
                insert into payment(pid, home, customer, amount, state, created_ms) values (?,?,?,?,?,?)
                on conflict do nothing""").params(o.pid(), o.home(), o.customer(), o.amount(), next.name(), clock.getAsLong()).update();
            if (fresh == 1) return new Step(next, null, null, null);
            // 같은 번호에 내용이 다르면 앞 결제의 결과를 알려 주지 않는다.
            if (db.num("select count(*) from payment where pid=? and home=? and customer=? and amount=?", o.pid(), o.home(), o.customer(), o.amount()) == 0)
                return new Step(Next.DONE, "DECLINED", "PID_REUSED", null);
            var cur = current(o.pid());
            return cur.next == Next.DONE ? cur : new Step(Next.BUSY, null, null, null);
        });
    }

    /** 전환을 기다리던 결제를 다시 보낸다. */
    public Step resume(Order o) {
        return db.tx(() -> {
            var next = route(lockShared(o.home()));
            if (next == Next.WAIT) return new Step(Next.WAIT, null, null, null);
            int n = db.sql.sql("update payment set state=? where pid=? and state='WAIT'").params(next.name(), o.pid()).update();
            return n == 1 ? new Step(next, null, null, null) : current(o.pid());
        });
    }

    private Next route(BankState st) {
        return switch (st) {
            case UP -> Next.HOME;
            case DOWN, CATCHUP -> roaming ? Next.STANDIN : Next.HOME;
            case CUTOVER -> Next.WAIT;
        };
    }

    /** 원 은행의 답. reply가 null이면 시간 안에 답을 못 받은 것이고, 돈이 빠졌는지 알 수 없다. */
    public Step homeResult(String pid, Reply reply) {
        return db.tx(() -> {
            var home = db.sql.sql("select home from payment where pid=? and state='HOME' for update").param(pid).query(String.class).optional();
            if (home.isEmpty()) return current(pid);
            if (reply != null && reply.status().equals("APPROVED")) return finish(pid, "APPROVED", home.get(), null);
            if (reply != null && reply.status().equals("DECLINED")) return finish(pid, "DECLINED", home.get(), reply.reason());
            var st = lockShared(home.get());
            if (!roaming || st == BankState.CUTOVER) {
                cancel(home.get(), home.get(), pid);
                return finish(pid, "DECLINED", null, "HOME_TIMEOUT");
            }
            db.sql.sql("update payment set state='STANDIN' where pid=?").param(pid).update();
            return new Step(Next.STANDIN, null, null, null);
        });
    }

    public Step standinResult(String pid, Reply reply) {
        return db.tx(() -> {
            var p = db.sql.sql("select home from payment where pid=? and state='STANDIN' for update").param(pid)
                    .query(String.class).optional();
            if (p.isEmpty()) return current(pid);
            String home = p.get();
            String standin = standinOf(home);
            // 원 은행이 이미 돈을 뺐을 수 있지만 취소하지 않는다. 대행 결과가 도착하면 같은 pid로 짝을 맞춘다.
            if (reply != null && reply.status().equals("APPROVED")) return finish(pid, "APPROVED", standin, null);
            if (reply != null && reply.status().equals("VIA_HOME")) return finish(pid, "APPROVED", home, null);
            // 원 은행은 우리 요청이나 대행 은행의 문의를 받고 돈을 빼 놓은 채 답만 못 했을 수 있다. 거절이면 항상 취소를 보낸다.
            cancel(home, home, pid);
            if (reply == null) cancel(standin, home, pid);
            return finish(pid, "DECLINED", null, reply == null ? "STANDIN_TIMEOUT" : reply.reason());
        });
    }

    /** 더 기다릴 수 없는 결제를 거절로 확정한다. */
    public Step giveUp(String pid) {
        return db.tx(() -> {
            int n = db.sql.sql("select count(*) from (select 1 from payment where pid=? and state='WAIT' for update) x").param(pid).query(Integer.class).single();
            return n == 0 ? current(pid) : finish(pid, "DECLINED", null, "CUTOVER_WAIT");
        });
    }

    /** 중계 서버가 죽었다 살아났을 때. 진행 중이던 결제는 결과를 모르므로 거절로 확정하고 양쪽에 취소를 보낸다. */
    public int recover() {
        return db.tx(() -> {
            var open = db.sql.sql("select pid, home from payment where state in ('HOME','STANDIN','WAIT') for update")
                    .query((r, n) -> new String[]{r.getString(1), r.getString(2)}).list();
            for (var p : open) {
                cancel(p[1], p[1], p[0]);
                cancel(standinOf(p[1]), p[1], p[0]);
                finish(p[0], "DECLINED", null, "HUB_RESTART");
            }
            return open.size();
        });
    }

    private Step finish(String pid, String status, String authorizer, String reason) {
        db.sql.sql("update payment set state=?, authorizer=?, reason=?, decided_ms=? where pid=?")
                .params(status, authorizer, reason, clock.getAsLong(), pid).update();
        return new Step(Next.DONE, status, reason, authorizer);
    }

    private Step current(String pid) {
        return db.sql.sql("select state, reason, authorizer from payment where pid=?").param(pid).query((r, n) -> {
            String s = r.getString(1);
            boolean done = s.equals("APPROVED") || s.equals("DECLINED");
            return new Step(done ? Next.DONE : Next.BUSY, done ? s : null, r.getString(2), r.getString(3));
        }).single();
    }

    // ───────────── 취소 보내기 ─────────────

    public record CancelJob(long id, String bank, String home, String pid) {}

    private void cancel(String bank, String home, String pid) {
        db.sql.sql("insert into cancel_out(bank, home, pid) values (?,?,?)").params(bank, home, pid).update();
    }

    public List<CancelJob> openCancels(String bank) {
        return db.sql.sql("select id, bank, home, pid from cancel_out where bank=? and not done order by id limit 100").param(bank)
                .query((r, n) -> new CancelJob(r.getLong(1), r.getString(2), r.getString(3), r.getString(4))).list();
    }

    public void cancelDone(long id) { db.sql.sql("update cancel_out set done=true where id=?").param(id).update(); }

    // ───────────── 은행 상태 판단 ─────────────

    /**
     * 주기적인 상태 확인 결과를 반영한다.
     *
     * @param standinPending 대행 은행에 남아 있는 "아직 안 알린 결과" 수. 물어보지 못했으면 null
     */
    public BankState heartbeat(String bank, boolean alive, Long standinPending) {
        return db.tx(() -> {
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
                if (standinPending != null && standinPending <= CUTOVER_BACKLOG) next = BankState.CUTOVER;
                // 대행 은행까지 멈춰 있으면 끝없이 기다리게 된다. 정해 둔 시간이 지나면 그냥 연다.
                else if (waited > gateLimitMs) next = BankState.UP;
            } else if (st == BankState.CUTOVER) {
                long inFlight = db.num("select count(*) from payment where home=? and state='STANDIN'", bank);
                long cancels = db.num("select count(*) from cancel_out where home=? and not done", bank);
                if ((standinPending != null && standinPending == 0 && inFlight == 0 && cancels == 0) || waited > gateLimitMs) next = BankState.UP;
            }
            if (next != st) {
                db.sql.sql("update bank_status set state=?, misses=?, since_ms=? where bank=?").params(next.name(), misses, clock.getAsLong(), bank).update();
                db.sql.sql("insert into status_log(bank, state, at_ms) values (?,?,?)").params(bank, next.name(), clock.getAsLong()).update();
            } else {
                db.sql.sql("update bank_status set misses=? where bank=?").params(misses, bank).update();
            }
            return next;
        });
    }

    private BankState lockShared(String bank) {
        return BankState.valueOf(db.sql.sql("select state from bank_status where bank=? for share").param(bank).query(String.class).single());
    }

    public void reset(boolean roaming, boolean gate) {
        this.roaming = roaming;
        this.gate = gate;
        db.run(() -> {
            db.sql.sql("truncate payment, bank_status, cancel_out, status_log restart identity").update();
            banks.forEach(this::initStatus);
        });
    }
}
