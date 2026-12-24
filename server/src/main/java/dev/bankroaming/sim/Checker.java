package dev.bankroaming.sim;

import dev.bankroaming.core.Policy;
import java.util.*;

/** 모든 장애가 끝나고 밀린 일이 다 처리된 뒤, 돈이 맞는지 검사한다. */
final class Checker {
    private Checker() {}

    static boolean quiet(World w) {
        for (var b : World.BANKS) {
            var db = w.bank.get(b).db();
            if (db.num("select (select count(*) from advice where not acked) + (select count(*) from grant_out where not acked) + (select count(*) from reclaim where got is null) + (select count(*) from borrow where got is null)") > 0) return false;
        }
        for (var h : w.hubs) if (w.hub.get(h).db().num("select (select count(*) from payment where not decided) + (select count(*) from cancel_out where not done) + (select count(*) from bank_status where state <> 'UP')") > 0) return false;
        return true;
    }

    private record Final(String home, String state, String authorizer, long amount, String customer) {}

    static void check(World w, Policy policy, Map<String, Long> truth, Map<String, String> answers, Trial.Result out) {
        var bad = out.violations;
        var fin = new HashMap<String, Final>();
        for (var h : w.hubs) w.hub.get(h).db().sql.sql("select pid, home, status, authorizer, amount, customer from payment where decided").query(r -> {
            var f = new Final(r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getString(6));
            // 중계 서버끼리 확정한 결과가 다르면 안 된다. 이 검사가 여러 대로 늘린 이유 전부다.
            var before = fin.putIfAbsent(r.getString(1), f);
            if (before != null && !before.equals(f)) bad.add("SPLIT_DECISION " + r.getString(1) + " " + before + " / " + f);
        });
        answers.forEach((pid, a) -> { if (!fin.containsKey(pid) || !fin.get(pid).state.equals(a)) bad.add("ANSWER_MISMATCH " + pid); });

        // 가게가 끝내 답을 못 들었지만 승인으로 확정된 결제. 가게가 나중에 번호로 조회하면 알게 되므로 돈이 빠진 것이 맞다.
        fin.forEach((pid, f) -> { if (f.state.equals("APPROVED") && !answers.containsKey(pid)) { out.unheard++; truth.merge(f.customer, -f.amount, Long::sum); } });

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
                    // 상한은 대행 은행마다 따로 센다. 두 은행은 서로의 승인을 모르므로 합치면 은행 수만큼 커질 수 있다
                    if (policy.kind() == Policy.Kind.HYBRID && low > policy.cap() * w.standins) bad.add("OVER_CAP " + r.getString(1) + " " + low);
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
                if (!f.home.equals(b) && "APPROVED".equals(stand.get(e.getKey())) != (ok && b.equals(f.authorizer)))
                    bad.add("STANDIN_STATE " + e.getKey() + " 확정 " + f.state + "/" + f.authorizer + " 대행 " + stand.get(e.getKey()));
            }
            long clearing = db.num("select coalesce(sum(amount),0) from entry where account = 'CLEARING'");
            if (clearing != owed) bad.add("CLEARING " + b + " 가게에 줄 돈 " + owed + " 장부 " + clearing);

            long held = db.num("select coalesce(sum(held),0) from account"), remaining = 0;
            for (var peer : World.BANKS) if (!peer.equals(b)) {
                var pdb = w.bank.get(peer).db();
                long dueTo = db.num("select coalesce(sum(amount),0) from entry where account = ?", "DUE_TO:" + peer);
                long dueFrom = pdb.num("select coalesce(sum(amount),0) from entry where account = ?", "DUE_FROM:" + b);
                if (dueTo + dueFrom != 0) bad.add("INTERBANK " + b + "가 줄 돈 " + dueTo + ", " + peer + "가 받을 돈 " + -dueFrom);
                remaining += pdb.num("select coalesce(sum(remaining),0) from right_in where home = ?", b);
            }
            if (held != remaining) bad.add("QUOTA " + b + " 묶은 돈 " + held + " 대행 한도 " + remaining);

            out.borrowed += (int) db.num("select count(*) from borrow where got > 0");
            out.standinCount += (int) db.num("select count(*) from payment where state='STANDIN'");
            out.matched += (int) db.num("select count(*) from entry where kind='MATCH'") / 2;
            out.cancelled += (int) db.num("select count(*) from entry where kind='CANCEL' and account='CLEARING'");
        }
    }
}
