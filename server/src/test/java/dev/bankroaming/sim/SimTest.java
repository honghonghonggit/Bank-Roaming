package dev.bankroaming.sim;

import static org.junit.jupiter.api.Assertions.*;

import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import dev.bankroaming.core.Policy.Safety;
import dev.bankroaming.hub.HubMsg.*;
import java.util.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** PostgreSQL의 roaming_sim 데이터베이스가 필요하다. */
class SimTest {
    static World world;

    @BeforeAll static void open() { world = SimMain.world(99); }

    @Test void 모든_방식에서_복구_뒤_돈이_맞는다() {
        for (var p : List.of(Policy.of("NONE", 0, 0), Policy.of("FIXED", 0, 50_000), Policy.of("RESERVED", 30, 0),
                Policy.of("SNAPSHOT", 0, 0), Policy.of("HYBRID", 15, 50_000), Policy.of("ESCROW", 50, 100_000)))
          for (long seed = 9001; seed <= 9003; seed++)
            assertEquals(List.of(), new Trial(seed, "random").run(world, p).violations, p + " 시드 " + seed);
    }

    @Test void 같은_시드는_같은_결과를_낸다() {
        String[] logs = new String[2];
        for (int i = 0; i < 2; i++) {
            world.trace = new StringBuilder();
            new Trial(9010, "random").run(world, Policy.of("ESCROW", 50, 100_000));
            logs[i] = world.trace.toString();
        }
        world.trace = null;
        assertEquals(logs[0], logs[1]);
    }

    @Test void 짝_맞추기를_끄면_검사기가_이중_출금을_잡는다() {
        var p = Policy.of("RESERVED", 30, 0).with(Safety.ON.without("match"));
        assertTrue(new Trial(1, "random").run(world, p).violations.stream().anyMatch(v -> v.startsWith("DOUBLE_DEBIT")));
    }

    @Test void 취소가_먼저_도착하면_늦게_온_출금은_거절된다() {
        var a = fresh(Policy.of("NONE", 0, 0));
        a.cancelDebit("p");
        assertEquals("DECLINED", a.debit(Trial.signed("p", "A", "A000", 1000), true).status());
        assertEquals(10_000, a.db().num("select balance from account where id='A000'"));
    }

    @Test void 묶인_한도는_대행_은행이_줄인_뒤에만_쓸_수_있다() {
        var a = fresh(Policy.of("RESERVED", 50, 0));
        var b = world.bank.get("B");
        shareKeys();
        a.refill();
        b.receiveGrants(a.openGrants());
        b.receiveGrants(a.openGrants());     // 같은 알림이 두 번 와도 한 번만 더한다
        var o = Trial.signed("p", "A", "A000", 8000);
        assertEquals("NEED_RECLAIM", a.debit(o, false).status());
        var q = a.reclaimOf(o, false);
        long got = b.reclaim(q);
        assertEquals(got, b.reclaim(q));
        a.applyReclaim(q, got);
        a.applyReclaim(q, got);
        assertEquals("APPROVED", a.debit(o, true).status());
        assertEquals("DECLINED", b.authorizeStandin(Trial.signed("p2", "A", "A000", 2001), true).status());
        assertEquals("APPROVED", b.authorizeStandin(Trial.signed("p3", "A", "A000", 2000), true).status());
    }

    @Test void 한도를_넘으면_원_은행에_묻고_답이_없으면_거절한다() {
        fresh(Policy.of("ESCROW", 0, 0));
        var b = world.bank.get("B");
        shareKeys();
        var o = Trial.signed("p", "A", "A000", 1000);
        assertEquals("NEED_HOME", b.authorizeStandin(o, false).status());
        assertEquals("STANDIN_LIMIT", b.authorizeStandin(o, true).reason());
    }

    @Test void 고객이_서명하지_않은_결제는_두_은행_모두_거절한다() {
        var a = fresh(Policy.of("SNAPSHOT", 0, 0));
        var b = world.bank.get("B");
        shareKeys();
        b.receiveSnapshots(a.openSnapshots());
        var real = Trial.signed("p", "A", "A000", 1000);
        var raised = new Order("p", "A", "A000", 9000, real.sig());
        assertEquals("BAD_SIGNATURE", a.debit(raised, true).reason());
        assertEquals("BAD_SIGNATURE", b.authorizeStandin(raised, true).reason());
        assertEquals("APPROVED", a.debit(real, true).status());
        assertEquals("PID_REUSED", a.debit(Trial.signed("p", "A", "A000", 2000), true).reason());
    }

    @Test void 대행_은행이_지어낸_결과는_고객_돈을_빼지_못한다() {
        var a = fresh(Policy.of("SNAPSHOT", 0, 0));
        a.debit(Trial.signed("mine", "A", "A000", 3000), true);
        a.applyAdvices(new AdviceBatch("B", List.of(new Advice(1, "fake", "APPROVE", "A000", 5000, 0, "AAAA"))));
        var ok = Trial.signed("mine", "A", "A000", 3000);
        a.applyAdvices(new AdviceBatch("B", List.of(new Advice(2, "mine", "CANCEL", "A000", 3000, 0, ok.sig()))));
        assertEquals(7000, a.db().num("select balance from account where id='A000'"));
        assertEquals(1, a.db().num("select count(*) from dispute"));
    }

    @Test void 창구에서_찾은_번호로_가게에서_또_결제하면_돈이_따로_빠진다() {
        var a = fresh(Policy.of("NONE", 0, 0));
        var o = Trial.signed("p", "A", "A000", 3000);
        assertEquals("APPROVED", a.direct(o, true).status());
        assertEquals("APPROVED", a.debit(o, true).status());
        assertEquals(4000, a.db().num("select balance from account where id='A000'"));
    }

    @Test void 대행이_취소되면_우리가_뺀_결제는_그대로_남는다() {
        var a = fresh(Policy.of("NONE", 0, 0));
        var o = Trial.signed("p", "A", "A000", 3000);
        a.debit(o, true);
        a.applyAdvices(new AdviceBatch("B", List.of(new Advice(1, "p", "APPROVE", "A000", 3000, 0, o.sig()))));
        assertEquals(-3000, -a.db().num("select sum(amount) from entry where account='DUE_TO:B'"));
        a.applyAdvices(new AdviceBatch("B", List.of(new Advice(2, "p", "CANCEL", "A000", 3000, 0, o.sig()))));
        assertEquals(3000, a.db().num("select sum(amount) from entry where account='CLEARING'"));
        assertEquals(7000, a.db().num("select balance from account where id='A000'"));
    }

    @Test void 과반이_적은_결과는_더_큰_순번이_와도_바뀌지_않는다() {
        fresh(Policy.of("NONE", 0, 0));
        var o = Trial.signed("p", "A", "A000", 3000);
        var h1 = world.hub.get("H1"); var h2 = world.hub.get("H2"); var h3 = world.hub.get("H3");
        var yes = new Value("APPROVED", "A", null, "");
        for (var h : List.of(h1, h2)) { assertTrue(h.prepare(new Prepare(o, 16, false)).ok()); assertTrue(h.accept(new Accept(o, 16, yes)).ok()); }
        // 확정됐다는 사실을 아무도 못 들은 채 H3가 나선다. H2와 겹치므로 적힌 결과를 반드시 보게 된다.
        assertTrue(h3.prepare(new Prepare(o, 34, true)).ok());
        assertEquals(yes, h2.prepare(new Prepare(o, 34, true)).accepted());
        // 밀려난 순번으로는 더 적을 수 없다.
        assertFalse(h2.accept(new Accept(o, 16, new Value("DECLINED", null, "X", ""))).ok());
    }

    private static void shareKeys() { world.bank.get("B").receiveKeys(world.bank.get("A").openKeys()); }

    private static dev.bankroaming.bank.BankService fresh(Policy p) {
        var none = Map.<String, Long>of();
        world.reset(1, p, Map.of("A", Map.of("A000", 10_000L), "B", none, "C", none), 0, 0);
        return world.bank.get("A");
    }
}
