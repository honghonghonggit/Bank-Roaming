package dev.bankroaming.bank;

import dev.bankroaming.core.Db;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 은행 한 곳의 장부 규칙. 메서드 하나가 트랜잭션 하나이고 네트워크 호출은 하지 않는다.
 * 그래서 서버가 어느 순간에 죽어도 "메서드 실행 전" 아니면 "커밋 후" 둘 중 하나가 된다.
 *
 * 잠금 순서는 항상 결제(payment, standin) 다음 계좌(account, right_in)다.
 */
public class BankService {
    public final String id;
    private final Db db;
    private volatile Policy policy;
    private final List<String> banks;
    private volatile int standinCount = 2;

    public BankService(String id, List<String> banks, Db db, Policy policy) {
        this.id = id;
        this.banks = banks;
        this.db = db;
        this.policy = policy;
    }

    public Policy policy() { return policy; }
    public void usePolicy(Policy p) { policy = p; }
    public Db db() { return db; }
    public void useStandins(int n) { standinCount = n; }

    /** 이 은행 고객을 대신해 줄 은행들. 앞에 있는 은행이 먼저다. 중계 서버와 순서가 같아야 한다. */
    public List<String> standinsOf(String home) { return standinsOf(banks, home, standinCount); }
    public static List<String> standinsOf(List<String> banks, String home, int count) {
        int i = banks.indexOf(home);
        return java.util.stream.IntStream.rangeClosed(1, Math.min(count, banks.size() - 1)).mapToObj(k -> banks.get((i + k) % banks.size())).toList();
    }

    // ───────────── 우리 고객의 결제 ─────────────

    /** 중계 서버를 거쳐 온 결제. */
    public Reply debit(Order o, boolean lastTry) { return withdraw(o, "HUB", "CLEARING", lastTry); }

    /** 지점, ATM처럼 중계 서버를 거치지 않는 출금. 중계 서버와 끊겨도 계속된다. */
    public Reply direct(Order o, boolean lastTry) { return withdraw(o, "DIRECT", "CASH", lastTry); }

    private Reply withdraw(Order o, String via, String to, boolean lastTry) {
        // 상태를 남기기 전에 확인한다. 가짜 요청이 결제 번호를 먼저 차지해 진짜 결제를 막지 못하게 한다.
        if (!o.home().equals(id) || !o.signedBy(keyOf(o.customer()))) return Reply.no("BAD_SIGNATURE");
        String pid = keyFor(o, via);
        return db.tx(() -> {
            var p = lockPayment(pid);
            // 이미 승인된 번호에 금액만 바꿔 "승인됨"이라는 답을 받아 가지 못하게 한다.
            if (p.customer != null && (!p.customer.equals(o.customer()) || p.amount != o.amount())) return Reply.no("PID_REUSED");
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
            if (a.balance - a.held >= o.amount()) {
                change(o.customer(), -o.amount(), 0);
                post(pid, via, o.customer(), to, o.amount());
                savePayment(pid, o.customer(), o.amount(), via, to, true, "DEBITED");
                return Reply.ok();
            }
            if (a.balance >= o.amount() && !lastTry) {
                // 돈은 있는데 일부가 대행 한도로 묶여 있다. 모자란 만큼 돌려받는 요청을 남긴다.
                long want = o.amount() - (a.balance - a.held);
                // 어느 은행에 한도가 얼마나 남았는지 모르므로 모두에게 한꺼번에 부탁한다. 더 돌려받은 돈은 refill이 다시 떼어 준다.
                for (var b : standinsOf(id)) db.sql.sql("insert into reclaim(rid, bank, customer, want) values (?,?,?,?) on conflict do nothing")
                        .params(pid, b, o.customer(), want).update();
                return new Reply("NEED_RECLAIM", null);
            }
            savePayment(pid, o.customer(), o.amount(), via, null, false, "DECLINED");
            return Reply.no(a.balance < o.amount() ? "INSUFFICIENT" : "TIED");
        });
    }

    /**
     * 창구 출금은 결제와 번호 공간을 나눈다. 같이 쓰면 창구에서 찾은 돈의 번호로 가게에서 결제했을 때
     * "이미 뺐다"고 답하게 되어, 돈은 한 번 빠지고 현금과 물건을 모두 가져간다.
     */
    private static String keyFor(Order o, String via) { return via.equals("DIRECT") ? "direct:" + o.pid() : o.pid(); }

    public void deposit(String pid, String customer, long amount) {
        db.run(() -> {
            if (!lockPayment(pid).state.equals("NEW")) return;
            lockAccount(customer);
            change(customer, amount, 0);
            post(pid, "DEPOSIT", "CASH", customer, amount);
            savePayment(pid, customer, amount, "DEPOSIT", null, false, "DEPOSITED");
        });
    }

    /** 중계 서버가 거절로 확정한 결제를 취소한다. 결제가 아직 도착하지 않았어도 표시를 남긴다. */
    public void cancelDebit(String pid) {
        db.run(() -> {
            var p = lockPayment(pid);
            if (p.state.equals("NEW") && !policy.safety().tombstone()) { db.sql.sql("delete from payment where pid=?").param(pid).update(); return; }
            db.sql.sql("update payment set dead = true, state = 'CANCELLED' where pid=?").param(pid).update();
            settle(pid);
        });
    }

    /**
     * 결제 한 건의 돈이 지금 어디로 가 있어야 하는지 정하고, 장부가 다르면 옮긴다.
     * 우리가 뺀 사실, 대행 은행들의 승인과 취소, 중계 서버의 취소가 어떤 순서로 와도 마지막 모습이 같아야 한다.
     * 그래서 메시지마다 따로 처리하지 않고, 지금까지 알게 된 사실만 보고 다시 계산한다.
     *  - 중계 서버가 취소했으면 고객에게 돌려준다.
     *  - 살아 있는 대행이 있으면 그 은행에 줄 돈이다. 여러 곳이면 먼저 온 곳에 두고, 취소되면 다음 곳으로 옮긴다.
     *  - 대행이 없고 우리가 뺐으면 가게에 줄 돈이다.
     */
    private void settle(String pid) {
        var p = lockPayment(pid);
        String to = p.dead ? null : db.sql.sql("select 'DUE_TO:' || bank from claim where pid=? and state='OPEN' order by seq limit 1").param(pid)
                .query(String.class).optional().orElse(p.self ? "CLEARING" : null);
        String state = to == null ? "CANCELLED" : to.equals("CLEARING") ? "DEBITED" : "STANDIN";
        if (!Objects.equals(to, p.paidTo)) {
            // 우리도 이미 뺀 결제의 대행 결과가 오면 고객에게서 또 빼지 않고 줄 곳만 바꾼다.
            boolean match = p.paidTo != null && to != null;
            boolean twice = match && p.paidTo.equals("CLEARING") && !policy.safety().matchOriginal();
            String from = p.paidTo == null || twice ? p.customer : p.paidTo;
            // 잔액이 모자라도 반영한다. 가게에는 이미 지급됐으므로 마이너스 잔액이 실제 손실이다.
            change(p.customer, to == null ? p.amount : p.paidTo == null || twice ? -p.amount : 0, 0);
            post(pid, to == null ? "CANCEL" : match ? "MATCH" : "STANDIN", from, to == null ? p.customer : to, p.amount);
        }
        db.sql.sql("update payment set paid_to=?, state=? where pid=?").params(to, state, pid).update();
    }

    // ───────────── 복구 뒤 대행 결과 반영 ─────────────

    /** 대행 은행이 보낸 결과를 우리 장부에 옮긴다. 순서가 바뀌거나 여러 번 와도 결과가 같다. */
    public List<AdviceAck> applyAdvices(AdviceBatch batch) {
        var acks = new ArrayList<AdviceAck>();
        for (var ad : batch.items()) acks.add(db.tx(() -> applyOne(batch.from(), ad)));
        return acks;
    }

    private AdviceAck applyOne(String from, Advice ad) {
        // 대행 은행의 말만 믿고 고객 돈을 빼지 않는다. 고객이 서명한 결제일 때만 반영하고, 아니면 분쟁으로 남긴다.
        var p = lockPayment(ad.pid());
        boolean genuine = (p.customer == null || p.customer.equals(ad.customer()) && p.amount == ad.amount()) && new Order(ad.pid(), id, ad.customer(), ad.amount(), ad.sig()).signedBy(keyOf(ad.customer()));
        if (!genuine) {
            db.sql.sql("insert into dispute(pid, bank, customer, amount) values (?,?,?,?)").params(ad.pid(), from, ad.customer(), ad.amount()).update();
            var a = lockAccount(ad.customer());
            return new AdviceAck(ad.seq(), ad.customer(), a == null ? 0 : a.balance - a.held, a == null ? 0 : a.version);
        }
        lockAccount(ad.customer());
        if (p.customer == null) savePayment(ad.pid(), ad.customer(), ad.amount(), from, null, false, p.state);
        // 쓴 한도는 누가 돈을 내게 되는지와 상관없이 그 은행의 승인과 취소만 따라간다.
        int changed = ad.kind().equals("CANCEL")
                ? db.sql.sql("update claim set state='CANCELLED' where pid=? and bank=? and state='OPEN'").params(ad.pid(), from).update()
                : db.sql.sql("insert into claim(pid, bank, state) values (?,?,'OPEN') on conflict do nothing").params(ad.pid(), from).update();
        if (changed == 1) {
            change(ad.customer(), 0, ad.kind().equals("CANCEL") ? ad.quota() : -ad.quota());
            settle(ad.pid());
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
        var to = standinsOf(id);
        // 은행이 여럿이면 똑같이 나눈다. 한쪽이 모자라면 서로 빌릴 수 있다(authorizeStandin).
        db.sql.sql("""
            with t as (
              select id, least(balance * :pct / 100, :cap) - held as need from account
              where balance > 0 and least(balance * :pct / 100, :cap) - held >= greatest(1000, least(balance * :pct / 100, :cap) / 10)
              order by id for update),
            u as (update account a set held = held + t.need, version = version + 1 from t where a.id = t.id),
            s as (select id, need, bank, (need / :n) + case when ord <= need % :n then 1 else 0 end as part
              from t, unnest(string_to_array(:banks, ',')) with ordinality as b(bank, ord))
            insert into grant_out(bank, customer, amount) select bank, id, part from s where part > 0 order by id, bank
            """).param("pct", policy.quotaPct()).param("cap", policy.maxQuota()).param("n", to.size()).param("banks", String.join(",", to)).update();
    }

    public GrantBatch openGrants(String bank) {
        return new GrantBatch(id, db.sql.sql("select id, customer, amount from grant_out where bank = ? and not acked order by customer, id limit 500").param(bank)
                .query((r, n) -> new Grant(r.getLong(1), r.getString(2), r.getLong(3))).list());
    }

    public void ackGrants(List<Long> ids) {
        if (!ids.isEmpty()) db.sql.sql("update grant_out set acked = true where id in (:ids)").param("ids", ids).update();
    }

    /** 장애가 나기 전에 고객 공개키를 대행 은행에 넘겨 둔다. 그래야 우리가 꺼져 있어도 고객 서명을 확인할 수 있다. */
    public KeyBatch openKeys(String bank) {
        return new KeyBatch(id, db.sql.sql("select id, pubkey from account where pubkey is not null and not exists (select 1 from share where customer = account.id and bank = ? and key_sent) order by id limit 2000").param(bank)
                .query((r, n) -> new CustomerKey(r.getString(1), r.getString(2))).list());
    }

    public void ackKeys(String bank, List<CustomerKey> sent) {
        db.run(() -> sent.forEach(k -> db.sql.sql("insert into share(customer, bank, key_sent) values (?,?,true) on conflict (customer, bank) do update set key_sent = true")
                .params(k.customer(), bank).update()));
    }

    public void receiveKeys(KeyBatch b) {
        db.run(() -> b.items().forEach(k -> db.sql.sql("""
            insert into right_in(home, customer, pubkey) values (?,?,?)
            on conflict (home, customer) do update set pubkey = excluded.pubkey where right_in.pubkey is null""").params(b.home(), k.customer(), k.key()).update()));
    }

    private String keyOf(String customer) {
        return db.sql.sql("select pubkey from account where id = ?").param(customer).query((r, n) -> java.util.Optional.ofNullable(r.getString(1))).optional().flatMap(x -> x).orElse(null);
    }

    public SnapshotBatch openSnapshots(String bank) {
        if (!policy.usesSnapshot()) return new SnapshotBatch(id, List.of());
        return new SnapshotBatch(id, db.sql.sql("""
                select id, balance - held, version from account
                where version > coalesce((select snap_sent from share where customer = account.id and bank = ?), 0) order by id limit 2000""").param(bank)
                .query((r, n) -> new Snapshot(r.getString(1), r.getLong(2), r.getLong(3))).list());
    }

    public void ackSnapshots(String bank, List<Snapshot> sent) {
        db.run(() -> sent.forEach(x -> db.sql.sql("insert into share(customer, bank, snap_sent) values (?,?,?) on conflict (customer, bank) do update set snap_sent = greatest(share.snap_sent, excluded.snap_sent)")
                .params(x.customer(), bank, x.version()).update()));
    }

    /** 한도를 돌려 달라는 요청 하나. 은행마다 따로 간다. */
    public record ReclaimJob(String bank, Reclaim q) {}

    private org.springframework.jdbc.core.RowMapper<ReclaimJob> reclaimRow() {
        return (r, n) -> new ReclaimJob(r.getString(1), new Reclaim(id, r.getString(2), r.getString(3), r.getLong(4)));
    }

    public List<ReclaimJob> openReclaims() {
        return db.sql.sql("select bank, rid, customer, want from reclaim where got is null order by rid, bank limit 200").query(reclaimRow()).list();
    }

    public List<ReclaimJob> reclaimsOf(Order o, boolean direct) {
        return db.sql.sql("select bank, rid, customer, want from reclaim where rid = ? and got is null order by bank").param(keyFor(o, direct ? "DIRECT" : "HUB")).query(reclaimRow()).list();
    }

    /** 대행 은행이 한도를 줄였다고 확인한 금액만 푼다. 같은 응답이 두 번 와도 한 번만 푼다. */
    public void applyReclaim(ReclaimJob j, long got) {
        db.run(() -> {
            lockAccount(j.q.customer());
            int first = db.sql.sql("update reclaim set got = ? where rid = ? and bank = ? and got is null").params(got, j.q.rid(), j.bank).update();
            if (first == 1) change(j.q.customer(), 0, -got);
        });
    }

    // ───────────── 다른 은행 고객을 대신해 주는 쪽 ─────────────

    /** 한도가 모자랄 때 어디까지 알아봤는지. 원 은행에 묻고, 그래도 안 되면 다른 대행 은행에서 빌린다. */
    public enum Tried { NOTHING, HOME, ALL }

    public Reply authorizeStandin(Order o, Tried tried) {
        if (!o.signedBy(standinKey(o))) return Reply.no("BAD_SIGNATURE");
        return db.tx(() -> {
            db.sql.sql("insert into standin(pid, state) values (?, 'NEW') on conflict do nothing").param(o.pid()).update();
            String state = db.sql.sql("select state from standin where pid = ? for update").param(o.pid()).query(String.class).single();
            switch (state) {
                case "APPROVED": return Reply.ok();
                case "DECLINED", "CANCELLED": return Reply.no(state);
                default:
            }
            var r = db.sql.sql("select remaining, snap_free, pending_credit from right_in where home=? and customer=? for update")
                    .params(o.home(), o.customer())
                    .query((x, n) -> new long[]{x.getLong(1), x.getLong(2), x.getLong(3)}).single();
            long quota = policy.usesQuota() ? Math.min(r[0], o.amount()) : 0;
            long credit = o.amount() - quota;
            if (credit > 0 && policy.asksHome() && tried == Tried.NOTHING) {
                // 중계 서버와만 끊겼다면 우리는 원 은행에 닿을 수 있다. 한도를 넘는 결제는 추측하지 않고 물어본다.
                return new Reply("NEED_HOME", null);
            }
            var lender = standinsOf(o.home()).stream().filter(b -> !b.equals(id)).findFirst();
            if (credit > 0 && policy.usesQuota() && tried != Tried.ALL && lender.isPresent()) {
                // 빌리는 요청을 먼저 남긴다. 상대가 줄였다는 답을 잃어버려도 다시 물어 한도가 사라지지 않게 한다.
                db.sql.sql("insert into borrow(pid, lender, home, customer, amount, sig, want) values (?,?,?,?,?,?,?) on conflict do nothing")
                        .params(o.pid(), lender.get(), o.home(), o.customer(), o.amount(), o.sig(), credit).update();
                return new Reply("NEED_BORROW", null);
            }
            // 한도 밖 승인은 아직 원 은행에 반영되지 않은 금액(pending_credit)까지 합쳐서 센다.
            long allowed = switch (policy.kind()) {
                case NONE, RESERVED, ESCROW -> 0;
                case FIXED -> policy.cap() - r[2];
                case SNAPSHOT -> r[1] - r[2];
                case HYBRID -> Math.min(policy.cap(), r[1]) - r[2];
            };
            if (credit > 0 && credit > allowed) return declineStandin(o, "STANDIN_LIMIT");
            db.sql.sql("update right_in set remaining = remaining - ?, pending_credit = pending_credit + ? where home=? and customer=?")
                    .params(quota, credit, o.home(), o.customer()).update();
            db.sql.sql("update standin set home=?, customer=?, amount=?, quota=?, credit=?, credit_open=true, sig=?, state='APPROVED' where pid=?")
                    .params(o.home(), o.customer(), o.amount(), quota, credit, o.sig(), o.pid()).update();
            post(o.pid(), "STANDIN", "DUE_FROM:" + o.home(), "CLEARING", o.amount());
            // 승인과 "알려야 할 목록"을 한 트랜잭션에 넣는다. 승인 직후 죽어도 알림이 사라지지 않는다.
            advise(o.home(), o.pid(), "APPROVE");
            return Reply.ok();
        });
    }

    public record BorrowJob(String lender, Lend ask) {}

    public List<BorrowJob> openBorrows() { return borrows("got is null order by pid limit 200"); }
    public List<BorrowJob> borrowOf(Order o) { return borrows("got is null and pid = ?", o.pid()); }
    private List<BorrowJob> borrows(String where, Object... args) {
        return db.sql.sql("select lender, pid, home, customer, amount, sig, want from borrow where " + where).params(args)
                .query((r, n) -> new BorrowJob(r.getString(1), new Lend(new Order(r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getString(6)), r.getLong(7)))).list();
    }

    /** 상대가 줄였다고 확인한 만큼만 우리 한도에 더한다. 두 은행의 한도 합은 원 은행이 묶어 둔 돈을 넘지 않는다. */
    public void applyBorrow(BorrowJob j, long got) {
        db.run(() -> {
            var o = j.ask.order();
            int first = db.sql.sql("update borrow set got = ? where pid = ? and got is null").params(got, o.pid()).update();
            if (first == 1) db.sql.sql("update right_in set remaining = remaining + ? where home=? and customer=?").params(got, o.home(), o.customer()).update();
        });
    }

    /** 다른 대행 은행이 한도를 빌려 달라고 할 때. 고객이 서명한 결제가 아니면 내주지 않는다. */
    public long lend(String borrower, Lend q) {
        var o = q.order();
        if (!standinsOf(o.home()).contains(borrower) || q.want() > o.amount() || !o.signedBy(standinKey(o))) return 0;
        return giveBack(o.home(), borrower + "/" + o.pid(), o.customer(), q.want());
    }

    private String standinKey(Order o) {
        return db.sql.sql("select pubkey from right_in where home = ? and customer = ?").params(o.home(), o.customer())
                .query((r, n) -> java.util.Optional.ofNullable(r.getString(1))).optional().flatMap(x -> x).orElse(null);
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
                // 쓴 한도는 여기서 되살리지 않는다. 원 은행이 다시 묶었다는 답을 받은 뒤에 되살린다(ackAdvices).
                // 먼저 되살리면 그 한도를 다른 은행이 빌려 써서, 원 은행이 묶은 돈보다 한도가 커지는 순간이 생긴다.
                db.sql.sql("update right_in set pending_credit = pending_credit - ? where home=? and customer=?")
                        .params(s.open ? s.credit : 0, home, s.customer).update();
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
                select a.seq, a.pid, a.kind, s.customer, s.amount, s.quota, s.sig from advice a join standin s using (pid)
                where a.home = ? and not a.acked order by a.seq limit 200""").param(home)
                .query((r, n) -> new Advice(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getString(7))).list());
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
            boolean cancel = db.sql.sql("select kind = 'CANCEL' from advice where seq = ?").param(k.seq()).query(Boolean.class).single();
            long quota = db.sql.sql("select quota from standin where pid = ? for update").param(pid).query(Long.class).single();
            var s = db.sql.sql("select credit, credit_open from standin where pid = ?").param(pid)
                    .query((r, n) -> r.getBoolean(2) ? r.getLong(1) : -1L).single();
            if (db.sql.sql("update advice set acked = true where seq = ? and not acked").param(k.seq()).update() == 0) return;
            saveSnapshot(home, new Snapshot(k.customer(), k.free(), k.version()));
            if (cancel && quota > 0) db.sql.sql("update right_in set remaining = remaining + ? where home=? and customer=?").params(quota, home, k.customer()).update();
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
    public long reclaim(Reclaim q) { return giveBack(q.home(), q.rid(), q.customer(), q.want()); }

    private long giveBack(String home, String rid, String customer, long want) {
        return db.tx(() -> {
            var r = db.sql.sql("select remaining from right_in where home=? and customer=? for update").params(home, customer)
                    .query(Long.class).optional().orElse(0L);
            var done = db.sql.sql("select got from reclaim_in where home=? and rid=?").params(home, rid).query(Long.class).optional();
            if (done.isPresent()) return done.get();
            long got = Math.max(0, Math.min(r, want));
            db.sql.sql("insert into reclaim_in values (?,?,?)").params(home, rid, got).update();
            db.sql.sql("update right_in set remaining = remaining - ? where home=? and customer=?").params(got, home, customer).update();
            return got;
        });
    }

    // ───────────── 공통 ─────────────

    private record PaymentRow(String state, String customer, long amount, String paidTo, boolean self, boolean dead) {}
    private record AccountRow(long balance, long held, long version) {}

    private PaymentRow lockPayment(String pid) {
        db.sql.sql("insert into payment(pid, state) values (?, 'NEW') on conflict do nothing").param(pid).update();
        return db.sql.sql("select state, customer, amount, paid_to, self, dead from payment where pid = ? for update").param(pid)
                .query((r, n) -> new PaymentRow(r.getString(1), r.getString(2), r.getLong(3), r.getString(4), r.getBoolean(5), r.getBoolean(6))).single();
    }

    private AccountRow lockAccount(String customer) {
        return db.sql.sql("select balance, held, version from account where id = ? for update").param(customer)
                .query((r, n) -> new AccountRow(r.getLong(1), r.getLong(2), r.getLong(3))).optional().orElse(null);
    }

    private void change(String customer, long dBalance, long dHeld) {
        db.sql.sql("""
            update account set balance = balance + ?, held = held + ?, version = version + 1,
              min_balance = least(min_balance, balance + ?) where id = ?""").params(dBalance, dHeld, dBalance, customer).update();
    }

    private void savePayment(String pid, String customer, long amount, String via, String paidTo, boolean self, String state) {
        db.sql.sql("update payment set customer=?, amount=?, via=?, paid_to=?, self=?, state=? where pid=?")
                .params(customer, amount, via, paidTo, self, state, pid).update();
    }

    private void post(String pid, String kind, String from, String to, long amount) {
        db.sql.sql("insert into entry(pid, kind, account, amount) values (?,?,?,?), (?,?,?,?)")
                .params(pid, kind, from, -amount, pid, kind, to, amount).update();
    }

    /** 실험과 시연을 시작할 때 장부를 비우고 고객을 만든다. */
    public void reset(java.util.Map<String, Long> customers, java.util.Map<String, String> keys, Policy newPolicy) {
        policy = newPolicy;
        db.run(() -> {
            db.sql.sql("truncate account, entry, payment, claim, share, borrow, reclaim, grant_out, right_in, standin, advice, grant_in, reclaim_in, dispute restart identity").update();
            customers.forEach((c, b) -> {
                db.sql.sql("insert into account(id, balance, min_balance, pubkey) values (?,?,?,?)").params(c, b, b, keys.get(c)).update();
                post("open-" + c, "OPEN", "CASH", c, b);
            });
        });
    }
}
