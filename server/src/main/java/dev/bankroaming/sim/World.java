package dev.bankroaming.sim;

import dev.bankroaming.bank.BankService;
import dev.bankroaming.core.Db;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import dev.bankroaming.hub.HubService;
import dev.bankroaming.hub.HubService.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 가상 시간으로 도는 은행 3곳과 중계 서버.
 * 장부 규칙은 실제 서버와 같은 BankService, HubService를 PostgreSQL 위에서 그대로 실행하고,
 * 네트워크와 시계만 흉내 낸다. 같은 시드는 항상 같은 순서로 실행되므로 틀린 경우를 그대로 다시 볼 수 있다.
 */
final class World {
    static final String HUB = "HUB";
    static final List<String> BANKS = List.of("A", "B", "C");
    static final long HOME_TIMEOUT = 800, STANDIN_TIMEOUT = 800, PEER_TIMEOUT = 300, VIA_TIMEOUT = 500, BEAT = 500, WAIT_LIMIT = 3000;

    private record Event(long at, long order, Runnable run) {}

    final class Node {
        final String name;
        boolean up = true;
        boolean slow = false;
        int life = 0;
        Node(String n) { name = n; }
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>(Comparator.comparingLong(Event::at).thenComparingLong(Event::order));
    private long order = 0;
    long now = 0;
    final Map<String, Node> nodes = new LinkedHashMap<>();
    final Map<String, BankService> bank = new LinkedHashMap<>();
    final HubService hub;
    /** 끊긴 연결. 겹치는 장애가 있을 수 있어 횟수로 센다. */
    final Map<String, Integer> cut = new HashMap<>();
    private Random net = new Random(0);
    double loss, dup;
    /** 메시지가 크게 늦는 비율. 순서가 바뀌는 상황을 만든다. */
    double late = 0.02;
    StringBuilder trace;

    World(Map<String, Db> dbs) {
        for (var b : BANKS) bank.put(b, new BankService(b, dbs.get(b), Policy.of("NONE", 0, 0)));
        hub = new HubService(dbs.get(HUB), BANKS, () -> now, 10_000);
    }

    void reset(long seed, Policy policy, Map<String, Map<String, Long>> customers, double loss, double dup) {
        queue.clear(); order = 0; now = 0; cut.clear(); nodes.clear();
        nodes.put(HUB, new Node(HUB));
        for (var b : BANKS) { nodes.put(b, new Node(b)); bank.get(b).reset(customers.get(b), Trial.publicKeys(customers.get(b).keySet()), policy); }
        hub.reset(policy.kind() != Policy.Kind.NONE, policy.needsGate() && policy.safety().catchUpGate());
        net = new Random(seed * 31 + 7);
        this.loss = loss; this.dup = dup;
        for (var b : BANKS) startBankLoops(b);
        startHubLoops();
    }

    // ── 시간 ──
    void at(long t, Runnable r) { queue.add(new Event(Math.max(t, now), order++, r)); }
    void runUntil(long end) {
        while (!queue.isEmpty() && queue.peek().at <= end) { var e = queue.poll(); now = e.at; e.run.run(); }
        now = end;
    }
    void log(String s) { if (trace != null) trace.append(String.format("%8d  %s%n", now, s)); }

    /** 노드가 살아 있고 그사이 재시작하지 않았을 때만 실행한다. 재시작하면 메모리에 있던 일은 사라진다. */
    private void after(Node n, long delay, Runnable r) {
        int life = n.life;
        at(now + delay, () -> { if (n.up && n.life == life) r.run(); });
    }

    // ── 네트워크 ──
    private static String link(String a, String b) { return a.compareTo(b) < 0 ? a + b : b + a; }
    void cutLink(String a, String b, boolean on) { cut.merge(link(a, b), on ? 1 : -1, Integer::sum); }
    boolean open(String a, String b) { return cut.getOrDefault(link(a, b), 0) == 0; }

    private void deliver(String from, String to, Runnable r) {
        boolean lost = net.nextDouble() < loss;
        long ms = 2 + net.nextInt(15) + (net.nextDouble() < late ? net.nextInt(late > 0.1 ? 4000 : 1500) : 0);
        if (nodes.get(from).slow || nodes.get(to).slow) ms += 200 + net.nextInt(900);
        if (lost || !open(from, to)) return;
        at(now + ms, () -> { if (open(from, to) && nodes.get(to).up) r.run(); });
    }

    /** 요청과 응답. 요청이 사라진 것과 응답만 사라진 것을 보낸 쪽은 구분할 수 없다. */
    <T> void call(String from, String to, long timeout, Consumer<Consumer<T>> handler, Consumer<T> onReply) {
        var src = nodes.get(from);
        int life = src.life;
        boolean[] done = {false};
        Consumer<T> reply = v -> deliver(to, from, () -> {
            if (!done[0] && src.life == life) { done[0] = true; onReply.accept(v); }
        });
        deliver(from, to, () -> handler.accept(reply));
        if (net.nextDouble() < dup) deliver(from, to, () -> handler.accept(v -> { }));
        after(src, timeout, () -> { if (!done[0]) { done[0] = true; onReply.accept(null); } });
    }

    <T> void ask(String from, String to, long timeout, Supplier<T> work, Consumer<T> onReply) {
        call(from, to, timeout, rep -> rep.accept(work.get()), onReply);
    }

    private void every(String node, long ms, Runnable r) {
        var n = nodes.get(node);
        after(n, ms, () -> { r.run(); every(node, ms, r); });
    }

    // ── 장애 ──
    void crash(String n) { var x = nodes.get(n); if (x.up) { x.up = false; x.life++; log(n + " 꺼짐"); } }
    void restart(String n) {
        var x = nodes.get(n);
        if (x.up) return;
        x.up = true; log(n + " 켜짐");
        if (n.equals(HUB)) { hub.recover(); startHubLoops(); } else startBankLoops(n);
    }

    // ── 은행 동작 (BankServer와 같은 순서) ──
    private void startBankLoops(String b) {
        var s = bank.get(b);
        String peer = hub.standinOf(b);
        every(b, 200, () -> { for (var h : BANKS) if (!h.equals(b)) {
            var batch = s.openAdvices(h);
            if (!batch.items().isEmpty()) this.<List<AdviceAck>>ask(b, h, 1000, () -> bank.get(h).applyAdvices(batch), a -> { if (a != null) s.ackAdvices(h, a); });
        } });
        every(b, 1000, () -> {
            s.refill();
            var g = s.openGrants();
            if (!g.items().isEmpty()) this.<Boolean>ask(b, peer, 1000, () -> { bank.get(peer).receiveGrants(g); return true; },
                    ok -> { if (ok != null) s.ackGrants(g.items().stream().map(Grant::id).toList()); });
            var ks = s.openKeys();
            if (!ks.items().isEmpty()) this.<Boolean>ask(b, peer, 1000, () -> { bank.get(peer).receiveKeys(ks); return true; },
                    ok -> { if (ok != null) s.ackKeys(ks.items()); });
            var sn = s.openSnapshots();
            if (!sn.items().isEmpty()) this.<Boolean>ask(b, peer, 1000, () -> { bank.get(peer).receiveSnapshots(sn); return true; },
                    ok -> { if (ok != null) s.ackSnapshots(sn.items()); });
            for (var q : s.openReclaims()) this.<Long>ask(b, peer, PEER_TIMEOUT, () -> bank.get(peer).reclaim(q), got -> { if (got != null) s.applyReclaim(q, got); });
        });
    }

    void debitAt(String b, Order o, boolean direct, Consumer<Reply> reply) {
        var s = bank.get(b);
        var first = direct ? s.direct(o, false) : s.debit(o, false);
        if (!first.status().equals("NEED_RECLAIM")) { reply.accept(first); return; }
        var q = s.reclaimOf(o.pid());
        String peer = hub.standinOf(b);
        this.<Long>ask(b, peer, PEER_TIMEOUT, () -> bank.get(peer).reclaim(q), got -> {
            if (got != null) s.applyReclaim(q, got);
            reply.accept(direct ? s.direct(o, true) : s.debit(o, true));
        });
    }

    void standinAt(String st, Order o, Consumer<Reply> reply) {
        var s = bank.get(st);
        var first = s.authorizeStandin(o, false);
        if (!first.status().equals("NEED_HOME")) { reply.accept(first); return; }
        this.<Reply>call(st, o.home(), VIA_TIMEOUT, rep -> debitAt(o.home(), o, false, rep), r ->
            reply.accept(r == null || r.status().equals("STANDIN") ? s.authorizeStandin(o, true)
                    : r.status().equals("APPROVED") ? new Reply("VIA_HOME", null) : r));
    }

    // ── 중계 서버 동작 (HubServer와 같은 순서) ──
    private void startHubLoops() {
        for (var b : BANKS) {
            String st = hub.standinOf(b);
            every(HUB, BEAT, () -> this.<Boolean>ask(HUB, b, BEAT - 50, () -> true, ok -> {
                var state = hub.state(b);
                if (ok == null || (state != BankState.CATCHUP && state != BankState.CUTOVER)) { beat(b, ok != null, null); return; }
                this.<Long>ask(HUB, st, BEAT - 50, () -> bank.get(st).pendingAdvices(b), n -> beat(b, true, n));
            }));
            every(HUB, 300, () -> hub.openCancels(b).forEach(c -> this.<Boolean>ask(HUB, b, 1000, () -> {
                if (c.bank().equals(c.home())) bank.get(b).cancelDebit(c.pid()); else bank.get(b).cancelStandin(c.pid(), c.home());
                return true;
            }, ok -> { if (ok != null) hub.cancelDone(c.id()); })));
        }
    }

    Consumer<String[]> onState = x -> { };
    private void beat(String b, boolean alive, Long pending) {
        var before = hub.state(b);
        var next = hub.heartbeat(b, alive, pending);
        if (before != next) { log(b + " 상태 " + before + " → " + next); onState.accept(new String[]{b, next.name()}); }
    }

    Consumer<Order> onDecided = x -> { };

    /** 가게가 보낸 결제. 중계 서버가 꺼져 있으면 answer는 불리지 않는다. */
    void pay(Order o, Consumer<Step> answer) {
        if (nodes.get(HUB).up) proceed(o, hub.accept(o), now + WAIT_LIMIT, answer);
    }

    private void proceed(Order o, Step s, long limit, Consumer<Step> answer) {
        switch (s.next()) {
            case DONE -> { onDecided.accept(o); answer.accept(s); }
            case BUSY -> { }
            case HOME -> this.<Reply>call(HUB, o.home(), HOME_TIMEOUT, rep -> debitAt(o.home(), o, false, rep),
                    r -> proceed(o, hub.homeResult(o.pid(), r), limit, answer));
            case STANDIN -> {
                String st = hub.standinOf(o.home());
                this.<Reply>call(HUB, st, STANDIN_TIMEOUT, rep -> standinAt(st, o, rep),
                        r -> proceed(o, hub.standinResult(o.pid(), r), limit, answer));
            }
            case WAIT -> after(nodes.get(HUB), 50, () -> proceed(o, now > limit ? hub.giveUp(o.pid()) : hub.resume(o), limit, answer));
        }
    }
}
