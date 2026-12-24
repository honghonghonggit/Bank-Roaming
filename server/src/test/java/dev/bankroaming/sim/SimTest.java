package dev.bankroaming.sim;

import static org.junit.jupiter.api.Assertions.*;

import dev.bankroaming.bank.BankService.Tried;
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
        world.standins = 1;
        var a = fresh(Policy.of("RESERVED", 50, 0));
        world.standins = 2;
        var b = world.bank.get("B");
        shareKeys();
        a.refill();
        b.receiveGrants(a.openGrants("B"));
        b.receiveGrants(a.openGrants("B"));     // 같은 알림이 두 번 와도 한 번만 더한다
        var o = Trial.signed("p", "A", "A000", 8000);
        assertEquals("NEED_RECLAIM", a.debit(o, false).status());
        var j = a.reclaimsOf(o, false).getFirst();
        var q = j.q();
        long got = b.reclaim(q);
        assertEquals(got, b.reclaim(q));
        a.applyReclaim(j, got);
        a.applyReclaim(j, got);
        assertEquals("APPROVED", a.debit(o, true).status());
        assertEquals("DECLINED", b.authorizeStandin(Trial.signed("p2", "A", "A000", 2001), Tried.ALL).status());
        assertEquals("APPROVED", b.authorizeStandin(Trial.signed("p3", "A", "A000", 2000), Tried.ALL).status());
    }

    @Test void 한도가_모자라면_다른_대행_은행에서_빌리고_합은_늘지_않는다() {
        var a = fresh(Policy.of("RESERVED", 50, 0));
        var b = world.bank.get("B"); var c = world.bank.get("C");
        a.refill();
        for (var x : List.of(b, c)) { x.receiveKeys(a.openKeys(x.id)); x.receiveGrants(a.openGrants(x.id)); }
        var o = Trial.signed("p", "A", "A000", 4000);       // 두 은행이 2500원씩 받았다
        assertEquals("NEED_BORROW", b.authorizeStandin(o, Tried.NOTHING).status());
        var j = b.borrowOf(o).getFirst();
        assertEquals(0, c.lend("B", new Lend(new Order("p", "A", "A000", 9000, o.sig()), 2500)), "서명과 다른 금액으로는 못 빌린다");
        assertEquals(1500, c.lend("B", j.ask()));
        assertEquals(1500, c.lend("B", j.ask()), "다시 물어도 한 번만 줄인다");
        b.applyBorrow(j, 1500);
        b.applyBorrow(j, 1500);
        assertEquals("APPROVED", b.authorizeStandin(o, Tried.ALL).status());
        assertEquals("DECLINED", c.authorizeStandin(Trial.signed("p2", "A", "A000", 1001), Tried.ALL).status());
        assertEquals("APPROVED", c.authorizeStandin(Trial.signed("p3", "A", "A000", 1000), Tried.ALL).status());
    }

    @Test void 취소한_대행의_한도는_원_은행이_다시_묶은_뒤에_되살아난다() {
        var a = fresh(Policy.of("RESERVED", 50, 0));
        var b = world.bank.get("B");
        a.refill();
        b.receiveKeys(a.openKeys("B")); b.receiveGrants(a.openGrants("B"));
        assertEquals("APPROVED", b.authorizeStandin(Trial.signed("p", "A", "A000", 2500), Tried.ALL).status());
        a.applyAdvices(b.openAdvices("A"));
        b.cancelStandin("p", "A");
        assertEquals(0, b.db().num("select remaining from right_in"));
        var sent = b.openAdvices("A");
        b.ackAdvices("A", a.applyAdvices(sent));
        assertEquals(2500, b.db().num("select remaining from right_in"));
        assertEquals(5000, a.db().num("select held from account"));
    }

    @Test void 두_은행이_모두_대신_냈어도_고객_돈은_한_번만_빠진다() {
        for (boolean bFirst : new boolean[]{true, false}) {
            var a = fresh(Policy.of("NONE", 0, 0));
            var o = Trial.signed("p", "A", "A000", 3000);
            var b = new AdviceBatch("B", List.of(new Advice(1, "p", "APPROVE", "A000", 3000, 0, o.sig()), new Advice(2, "p", "CANCEL", "A000", 3000, 0, o.sig())));
            var c = new AdviceBatch("C", List.of(new Advice(1, "p", "APPROVE", "A000", 3000, 0, o.sig())));
            for (var x : bFirst ? List.of(b, c) : List.of(c, b)) a.applyAdvices(x);
            assertEquals(7000, a.db().num("select balance from account where id='A000'"));
            assertEquals(3000, a.db().num("select sum(amount) from entry where account='DUE_TO:C'"));
            assertEquals(0, a.db().num("select coalesce(sum(amount),0) from entry where account='DUE_TO:B'"));
        }
    }

    @Test void 한도를_넘으면_원_은행에_묻고_답이_없으면_거절한다() {
        fresh(Policy.of("ESCROW", 0, 0));
        var b = world.bank.get("B");
        shareKeys();
        var o = Trial.signed("p", "A", "A000", 1000);
        assertEquals("NEED_HOME", b.authorizeStandin(o, Tried.NOTHING).status());
        assertEquals("STANDIN_LIMIT", b.authorizeStandin(o, Tried.ALL).reason());
    }

    @Test void 고객이_서명하지_않은_결제는_두_은행_모두_거절한다() {
        var a = fresh(Policy.of("SNAPSHOT", 0, 0));
        var b = world.bank.get("B");
        shareKeys();
        b.receiveSnapshots(a.openSnapshots("B"));
        var real = Trial.signed("p", "A", "A000", 1000);
        var raised = new Order("p", "A", "A000", 9000, real.sig());
        assertEquals("BAD_SIGNATURE", a.debit(raised, true).reason());
        assertEquals("BAD_SIGNATURE", b.authorizeStandin(raised, Tried.ALL).reason());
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

    @Test void 맡기에_실패한_서버는_자기_표시에_막히지_않고_다시_맡는다() {
        fresh(Policy.of("NONE", 0, 0));
        var o = Trial.signed("p", "A", "A000", 3000);
        var h1 = world.hub.get("H1");
        assertTrue(h1.prepare(new Prepare(o, 16, false)).ok());
        assertTrue(h1.prepare(new Prepare(o, 33, false)).busy());       // 다른 서버는 잠시 기다린다
        var again = h1.prepare(new Prepare(o, 32, false));
        assertTrue(again.ok());
        assertEquals(16, again.prior());                                 // 앞선 시도가 있었다는 사실은 숨기지 않는다
    }

    @Test void 원_은행의_승인을_전한_대행_은행에도_취소_표시를_남긴다() {
        var a = fresh(Policy.of("ESCROW", 50, 100_000));
        world.runUntil(3000);
        for (var h : world.hubs) world.cutLink("A", h, true);
        world.runUntil(8000);
        var o = Trial.signed("p", "A", "A000", 9000);                    // B의 한도를 넘으므로 B가 A에 물어본다
        var got = new java.util.ArrayList<String>();
        world.at(8000, () -> world.pay(o, 0, x -> got.add(x.status() + " " + x.authorizer())));
        world.runUntil(12_000);
        assertEquals(List.of("APPROVED A"), got);
        // 겹쳐 온 요청이 이제야 처리돼도 B가 스스로 승인하면 안 된다.
        var b = world.bank.get("B");
        assertEquals("CANCELLED", b.db().sql.sql("select state from standin where pid='p'").query(String.class).single());
        assertEquals("DECLINED", b.authorizeStandin(o, dev.bankroaming.bank.BankService.Tried.ALL).status());
        assertEquals(1000, a.db().num("select balance from account where id='A000'"));
    }

    @Test void 남은_두_서버가_번갈아_맡으려_해도_서로_막지_않는다() {
        fresh(Policy.of("ESCROW", 50, 100_000));
        world.runUntil(3000);
        var o = Trial.signed("p", "A", "A000", 1000);
        // H1이 결제를 맡자마자 죽었다. H3에는 조금 늦게 적혀서 두 서버의 "처리 중" 표시가 풀리는 때가 다르다.
        world.at(3000, () -> { world.hub.get("H2").prepare(new Prepare(o, 16, false)); world.crash("H1"); });
        world.at(3400, () -> world.hub.get("H3").prepare(new Prepare(o, 16, false)));
        var got = new java.util.ArrayList<String>();
        // 가게는 답이 없으면 0.3초마다 다음 서버로 다시 보낸다.
        for (int i = 0; i < 40; i++) { var h = i % 2 == 0 ? "H2" : "H3"; world.at(3050 + i * 300L, () -> { if (got.isEmpty()) world.flow.get(h).pay(o, a -> { if (!List.of("BUSY", "RETRY").contains(a.status())) got.add(a.status()); }); }); }
        world.runUntil(8000);
        assertEquals(List.of("APPROVED"), got);
    }

    private static void shareKeys() { world.bank.get("B").receiveKeys(world.bank.get("A").openKeys("B")); }

    private static dev.bankroaming.bank.BankService fresh(Policy p) {
        var none = Map.<String, Long>of();
        world.reset(1, p, Map.of("A", Map.of("A000", 10_000L), "B", none, "C", none), 0, 0);
        return world.bank.get("A");
    }
}
