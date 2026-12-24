package dev.bankroaming.bank;

import dev.bankroaming.core.*;
import dev.bankroaming.core.Msg.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** 은행 서버. 네트워크 호출 순서만 담고, 장부 규칙은 BankService에 있다. 시뮬레이터의 World와 순서가 같아야 한다. */
@RestController
@ConditionalOnProperty(name = "role", havingValue = "bank")
public class BankServer {
    private final BankService bank;
    private final Net net;
    private final boolean dev;

    BankServer(DataSource ds, JsonMapper json, @Value("${roaming.bank-id}") String id, @Value("${roaming.banks}") String banks, @Value("${roaming.hubs}") String hubs, @Value("${roaming.key-dir}") String keyDir, @Value("${roaming.dev}") boolean dev) {
        bank = new BankService(id, new Db(ds, "bank.sql"), Policy.of("ESCROW", 50, 200_000));
        net = new Net(id, banks, hubs, keyDir, json);
        this.dev = dev;
    }

    // ── 중계 서버가 부르는 것 ──
    @PostMapping("/hub/ping") boolean ping() { return true; }
    @PostMapping("/hub/debit") Reply debit(@RequestBody Order o) { return withdraw(o, false); }
    @PostMapping("/hub/standin") Reply standin(@RequestBody Order o) {
        var first = bank.authorizeStandin(o, false);
        if (!first.status().equals("NEED_HOME")) return first;
        var r = net.post(o.home(), "/peer/debit", o, Reply.class, 500);
        if (r == null || r.status().equals("STANDIN")) return bank.authorizeStandin(o, true);
        return r.status().equals("APPROVED") ? new Reply("VIA_HOME", null) : r;
    }
    @PostMapping("/hub/cancel") boolean cancel(@RequestBody Cancel c) {
        if (c.home().equals(bank.id)) bank.cancelDebit(c.pid()); else bank.cancelStandin(c.pid(), c.home());
        return true;
    }
    @PostMapping("/hub/pending") long pending(@RequestBody String home) { return bank.pendingAdvices(home.replace("\"", "")); }

    // ── 지점, ATM ──
    @PostMapping("/direct/pay") Reply direct(@RequestBody Order o) { check(o); return withdraw(o, true); }

    private static void check(Order o) {
        if (o.pid() == null || o.pid().isBlank() || o.customer() == null || o.amount() <= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 번호, 고객, 1원 이상의 금액이 필요합니다");
    }

    private Reply withdraw(Order o, boolean direct) {
        var first = direct ? bank.direct(o, false) : bank.debit(o, false);
        if (!first.status().equals("NEED_RECLAIM")) return first;
        reclaim(bank.reclaimOf(o, direct));
        return direct ? bank.direct(o, true) : bank.debit(o, true);
    }

    private void reclaim(Reclaim q) {
        var got = net.post(net.next(bank.id), "/peer/reclaim", q, Long.class, 300);
        if (got != null) bank.applyReclaim(q, got);
    }

    // ── 다른 은행이 부르는 것 ──
    // 본문에 적힌 은행 이름이 요청에 서명한 은행과 같아야 한다. 아니면 C은행이 B은행 행세를 할 수 있다.
    private static void same(String claimed, String signer) {
        if (!signer.equals(claimed)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    /** 대행 은행이 한도를 넘는 결제를 물어볼 때. */
    @PostMapping("/peer/debit") Reply asked(@RequestBody Order o) { return withdraw(o, false); }
    @PostMapping("/peer/advices") AdviceAck[] advices(@RequestHeader("X-From") String f, @RequestBody AdviceBatch b) { same(b.from(), f); return bank.applyAdvices(b).toArray(AdviceAck[]::new); }
    @PostMapping("/peer/grants") boolean grants(@RequestHeader("X-From") String f, @RequestBody GrantBatch b) { same(b.home(), f); bank.receiveGrants(b); return true; }
    @PostMapping("/peer/keys") boolean keys(@RequestHeader("X-From") String f, @RequestBody KeyBatch b) { same(b.home(), f); bank.receiveKeys(b); return true; }
    @PostMapping("/peer/snapshots") boolean snapshots(@RequestHeader("X-From") String f, @RequestBody SnapshotBatch b) { same(b.home(), f); bank.receiveSnapshots(b); return true; }
    @PostMapping("/peer/reclaim") long reclaimed(@RequestHeader("X-From") String f, @RequestBody Reclaim q) { same(q.home(), f); return bank.reclaim(q); }

    @EventListener(ApplicationReadyEvent.class)
    void loops() {
        String peer = net.next(bank.id);
        for (var h : net.banks()) if (!h.equals(bank.id)) Net.loop("advice-" + h, 200, () -> {
            var b = bank.openAdvices(h);
            if (b.items().isEmpty()) return;
            var acks = net.post(h, "/peer/advices", b, AdviceAck[].class, 1000);
            if (acks != null) bank.ackAdvices(h, List.of(acks));
        });
        Net.loop("share", 1000, () -> {
            bank.refill();
            var g = bank.openGrants();
            if (!g.items().isEmpty() && net.post(peer, "/peer/grants", g, Boolean.class, 1000) != null)
                bank.ackGrants(g.items().stream().map(Grant::id).toList());
            var k = bank.openKeys();
            if (!k.items().isEmpty() && net.post(peer, "/peer/keys", k, Boolean.class, 1000) != null) bank.ackKeys(k.items());
            var s = bank.openSnapshots();
            if (!s.items().isEmpty() && net.post(peer, "/peer/snapshots", s, Boolean.class, 1000) != null) bank.ackSnapshots(s.items());
            bank.openReclaims().forEach(this::reclaim);
        });
    }

    // ── 시연과 실험용 ──
    @GetMapping("/view") Map<String, Object> view() {
        devOnly();
        var sql = bank.db().sql;
        return Map.of(
            "accounts", sql.sql("select id, balance, held, min_balance from account order by id limit 200").query().listOfRows(),
            "entries", sql.sql("select id, pid, kind, account, amount from entry where kind <> 'OPEN' order by id desc limit 24").query().listOfRows(),
            "due", sql.sql("select account, sum(amount) as amount from entry where account like 'DUE%' group by account order by account").query().listOfRows(),
            "unsent", bank.db().num("select count(*) from advice where not acked"));
    }
    @GetMapping("/dev/audit") Map<String, Object> audit() {
        devOnly();
        var sql = bank.db().sql;
        return Map.of(
            "accounts", sql.sql("select id, balance, held, min_balance from account").query().listOfRows(),
            "payments", sql.sql("select pid, via, state, amount from payment").query().listOfRows(),
            "standins", sql.sql("select pid, home, state from standin").query().listOfRows(),
            "sums", sql.sql("select account, sum(amount) as amount from entry group by account").query().listOfRows(),
            "remaining", bank.db().num("select coalesce(sum(remaining),0) from right_in"),
            "disputes", bank.db().num("select count(*) from dispute"),
            "unbalanced", bank.db().num("select count(*) from (select pid from entry group by pid having sum(amount) <> 0) x"),
            "open", bank.db().num("select (select count(*) from advice where not acked) + (select count(*) from grant_out where not acked) + (select count(*) from reclaim where got is null)"));
    }
    record Reset(String policy, int quotaPct, long cap, Map<String, Long> customers, Map<String, String> keys) {}
    @PostMapping("/dev/reset") boolean reset(@RequestBody Reset r) {
        devOnly();
        net.blocked.clear();
        bank.reset(r.customers(), r.keys(), Policy.of(r.policy(), r.quotaPct(), r.cap()));
        return true;
    }
    @PostMapping("/dev/policy") boolean policy(@RequestBody Reset r) { devOnly(); bank.usePolicy(Policy.of(r.policy(), r.quotaPct(), r.cap())); return true; }
    @PostMapping("/dev/block") boolean block(@RequestBody List<String> peers) { devOnly(); net.blocked.retainAll(peers); net.blocked.addAll(peers); return true; }
    private void devOnly() { if (!dev) throw new ResponseStatusException(HttpStatus.NOT_FOUND); }

    @org.springframework.context.annotation.Bean
    org.springframework.web.filter.OncePerRequestFilter guard() { return net.guard(); }
}
