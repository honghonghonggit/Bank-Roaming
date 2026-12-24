package dev.bankroaming.sim;

import dev.bankroaming.core.Policy;
import java.util.*;

/** 모든 장애가 끝나고 밀린 일이 다 처리된 뒤, 돈이 맞는지 검사한다. */
final class Checker {
    private Checker() {}

    static boolean quiet(World w) {
        for (var b : World.BANKS) {
            var db = w.bank.get(b).db();
            if (db.num("select (select count(*) from advice where not acked) + (select count(*) from grant_out where not acked) + (select count(*) from reclaim where got is null)") > 0) return false;
        }
        var h = w.hub.db();
        return h.num("select (select count(*) from payment where state in ('HOME','STANDIN','WAIT')) + (select count(*) from cancel_out where not done) + (select count(*) from bank_status where state <> 'UP')") == 0;
    }

    private record Final(String home, String state, String authorizer, long amount) {}

    static void check(World w, Policy policy, Map<String, Long> truth, Map<String, String> answers, Trial.Result out) {
        var bad = out.violations;
        var fin = new HashMap<String, Final>();
        w.hub.db().sql.sql("select pid, home, state, authorizer, amount from payment").query((r) -> {
            fin.put(r.getString(1), new Final(r.getString(2), r.getString(3), r.getString(4), r.getLong(5)));
        });
        answers.forEach((pid, a) -> { if (!fin.get(pid).state.equals(a)) bad.add("ANSWER_MISMATCH " + pid); });

        for (var b : World.BANKS) {
            var db = w.bank.get(b).db();
            if (db.num("select count(*) from dispute") > 0) bad.add("DISPUTE " + b);
            long unbalanced = db.num("select count(*) from (select pid from entry group by pid having sum(amount) <> 0) x");
            if (unbalanced > 0) bad.add("UNBALANCED " + b + " 분개 합이 0이 아닌 결제 " + unbalanced);
            long drift = db.num("select count(*) from account a where balance <> (select coalesce(sum(amount),0) from entry where account = a.id)");
            if (drift > 0) bad.add("DRIFT " + b + " 잔액과 분개가 다른 고객 " + drift);

            // 고객이 승인받은 만큼만 정확히 한 번 빠졌는지
            db.sql.sql("select id, balance, min_balance from account").query(r -> {
                long diff = r.getLong(2) - truth.get(r.getString(1));
                if (diff != 0) bad.add((diff < 0 ? "DOUBLE_DEBIT " : "MISSING_DEBIT ") + r.getString(1) + " " + diff);
                long low = -r.getLong(3);
                if (low > 0) {
                    out.overdraft += low; if (r.getString(1).compareTo(b + String.format("%03d", Trial.CUSTOMERS - Trial.ATTACKERS)) >= 0) out.attackLoss += low; out.overdraftCustomers++; out.maxOverdraft = Math.max(out.maxOverdraft, low);
                    if (policy.kind() == Policy.Kind.RESERVED || policy.kind() == Policy.Kind.ESCROW || policy.kind() == Policy.Kind.NONE) bad.add("OVERDRAFT " + r.getString(1) + " " + low);
                    if (policy.kind() == Policy.Kind.HYBRID && low > policy.cap()) bad.add("OVER_CAP " + r.getString(1) + " " + low);
                }
            });

            var home = new HashMap<String, String>();
            db.sql.sql("select pid, state from payment where via is distinct from 'DIRECT'").query(r -> { home.put(r.getString(1), r.getString(2)); });
            var stand = new HashMap<String, String>();
            db.sql.sql("select pid, state from standin").query(r -> { stand.put(r.getString(1), r.getString(2)); });
            long owed = 0;
            for (var e : fin.entrySet()) {
                var f = e.getValue();
                boolean ok = f.state.equals("APPROVED");
                if (ok && f.authorizer.equals(b)) owed += f.amount;
                if (f.home.equals(b)) {
                    String want = !ok ? "없음" : f.authorizer.equals(b) ? "DEBITED" : "STANDIN";
                    String got = home.getOrDefault(e.getKey(), "없음");
                    boolean moved = got.equals("DEBITED") || got.equals("STANDIN");
                    if (ok ? !got.equals(want) : moved) bad.add("STATE " + e.getKey() + " 확정 " + f.state + "/" + f.authorizer + " 장부 " + got);
                }
                if (w.hub.standinOf(f.home).equals(b) && "APPROVED".equals(stand.get(e.getKey())) != (ok && b.equals(f.authorizer)))
                    bad.add("STANDIN_STATE " + e.getKey() + " 확정 " + f.state + "/" + f.authorizer + " 대행 " + stand.get(e.getKey()));
            }
            long clearing = db.num("select coalesce(sum(amount),0) from entry where account = 'CLEARING'");
            if (clearing != owed) bad.add("CLEARING " + b + " 가게에 줄 돈 " + owed + " 장부 " + clearing);

            String peer = w.hub.standinOf(b);
            var pdb = w.bank.get(peer).db();
            long dueTo = db.num("select coalesce(sum(amount),0) from entry where account = ?", "DUE_TO:" + peer);
            long dueFrom = pdb.num("select coalesce(sum(amount),0) from entry where account = ?", "DUE_FROM:" + b);
            if (dueTo + dueFrom != 0) bad.add("INTERBANK " + b + "가 줄 돈 " + dueTo + ", " + peer + "가 받을 돈 " + -dueFrom);

            long held = db.num("select coalesce(sum(held),0) from account");
            long remaining = pdb.num("select coalesce(sum(remaining),0) from right_in where home = ?", b);
            if (held != remaining) bad.add("QUOTA " + b + " 묶은 돈 " + held + " 대행 한도 " + remaining);

            out.standinCount += (int) db.num("select count(*) from payment where state='STANDIN'");
            out.matched += (int) db.num("select count(*) from entry where kind='MATCH'") / 2;
            out.cancelled += (int) db.num("select count(*) from entry where kind='CANCEL' and account='CLEARING'");
        }
    }
}
