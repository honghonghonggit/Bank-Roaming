package dev.bankroaming.sim;

import static org.junit.jupiter.api.Assertions.*;

import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import dev.bankroaming.core.Policy.Safety;
import java.util.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** PostgreSQL의 roaming_sim 데이터베이스가 필요하다. */
class SimTest {
    static World world;

    @BeforeAll static void open() { world = SimMain.world(99); }

    @Test void 모든_방식에서_복구_뒤_돈이_맞는다() {
        for (var p : List.of(Policy.of("NONE", 0, 0), Policy.of("FIXED", 0, 50_000), Policy.of("RESERVED", 30, 0),
                Policy.of("SNAPSHOT", 0, 0), Policy.of("HYBRID", 15, 50_000), Policy.of("LEASE", 15, 50_000)))
          for (long seed = 9001; seed <= 9003; seed++)
            assertEquals(List.of(), new Trial(seed, false).run(world, p).violations, p + " 시드 " + seed);
    }

    @Test void 같은_시드는_같은_결과를_낸다() {
        String[] logs = new String[2];
        for (int i = 0; i < 2; i++) {
            world.trace = new StringBuilder();
            new Trial(9010, false).run(world, Policy.of("LEASE", 15, 50_000));
            logs[i] = world.trace.toString();
        }
        world.trace = null;
        assertEquals(logs[0], logs[1]);
    }

    @Test void 짝_맞추기를_끄면_검사기가_이중_출금을_잡는다() {
        var p = Policy.of("RESERVED", 30, 0).with(new Safety(false, true, true, true));
        assertTrue(new Trial(1, false).run(world, p).violations.stream().anyMatch(v -> v.startsWith("DOUBLE_DEBIT")));
    }

    @Test void 취소가_먼저_도착하면_늦게_온_출금은_거절된다() {
        var a = fresh(Policy.of("NONE", 0, 0));
        a.cancelDebit("p");
        assertEquals("DECLINED", a.debit(new Order("p", "A", "A000", 1000), true).status());
        assertEquals(10_000, a.db().num("select balance from account where id='A000'"));
    }

    @Test void 묶인_한도는_대행_은행이_줄인_뒤에만_쓸_수_있다() {
        var a = fresh(Policy.of("RESERVED", 50, 0));
        var b = world.bank.get("B");
        a.refill();
        b.receiveGrants(a.openGrants());
        b.receiveGrants(a.openGrants());     // 같은 알림이 두 번 와도 한 번만 더한다
        var o = new Order("p", "A", "A000", 8000);
        assertEquals("NEED_RECLAIM", a.debit(o, false).status());
        var q = a.reclaimOf("p");
        long got = b.reclaim(q);
        assertEquals(got, b.reclaim(q));
        a.applyReclaim(q, got);
        a.applyReclaim(q, got);
        assertEquals("APPROVED", a.debit(o, true).status());
        assertEquals("DECLINED", b.authorizeStandin(new Order("p2", "A", "A000", 2001), true).status());
        assertEquals("APPROVED", b.authorizeStandin(new Order("p3", "A", "A000", 2000), true).status());
    }

    @Test void 연락이_끊긴_직후에는_대행_은행이_한도_밖_승인을_하지_않는다() {
        var a = fresh(Policy.of("LEASE", 0, 50_000));
        var b = world.bank.get("B");
        b.receiveSnapshots(a.openSnapshots());
        b.answerSync("A");
        assertEquals("NEED_HOME", b.authorizeStandin(new Order("p", "A", "A000", 1000), false).status());
        world.now += dev.bankroaming.bank.BankService.LEASE_MS + 1;
        assertEquals("APPROVED", b.authorizeStandin(new Order("p", "A", "A000", 1000), false).status());
        // 같은 시점에 원 은행은 이미 절반을 남겨 두고 있다
        assertEquals("UNSURE", a.direct(new Order("d", "A", "A000", 6000), true).reason());
        assertEquals("APPROVED", a.direct(new Order("e", "A", "A000", 5000), true).status());
    }

    private static dev.bankroaming.bank.BankService fresh(Policy p) {
        var none = Map.<String, Long>of();
        world.reset(1, p, Map.of("A", Map.of("A000", 10_000L), "B", none, "C", none), 0, 0);
        return world.bank.get("A");
    }
}
