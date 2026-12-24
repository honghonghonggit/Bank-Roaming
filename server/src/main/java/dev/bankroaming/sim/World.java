package dev.bankroaming.sim;

import static dev.bankroaming.bank.BankServer.PEER_TIMEOUT;
import static dev.bankroaming.bank.BankServer.VIA_TIMEOUT;

import dev.bankroaming.bank.BankService;
import dev.bankroaming.bank.BankService.*;
import dev.bankroaming.core.Db;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import dev.bankroaming.hub.HubFlow;
import dev.bankroaming.hub.HubFlow.Answer;
import dev.bankroaming.hub.HubMsg.*;
import dev.bankroaming.hub.HubServer;
import dev.bankroaming.hub.HubService;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 가상 시간으로 도는 은행 3곳과 중계 서버들.
 * 장부 규칙과 중계 순서는 실제 서버와 같은 BankService, HubService, HubFlow를 PostgreSQL 위에서 그대로 실행하고,
 * 네트워크와 시계만 흉내 낸다. 같은 시드는 항상 같은 순서로 실행되므로 틀린 경우를 그대로 다시 볼 수 있다.
 */
final class World {
    static final List<String> HUBS = List.of("H1", "H2", "H3");
    static final List<String> BANKS = List.of("A", "B", "C");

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
    final Map<String, HubService> hub = new LinkedHashMap<>();
    private final Map<String, HubFlow> flow = new HashMap<>();
    /** 이번 실험에서 쓰는 중계 서버. 한 대일 때와 여러 대일 때를 비교한다. */
    List<String> hubs = HUBS;
    /** 은행마다 대신할 은행 수. */
    int standins = 2;
    private Policy.Safety safety = Policy.Safety.ON;
    /** 끊긴 연결. 겹치는 장애가 있을 수 있어 횟수로 센다. */
    final Map<String, Integer> cut = new HashMap<>();
    private Random net = new Random(0);
    double loss, dup;
    /** 메시지가 크게 늦는 비율. 순서가 바뀌는 상황을 만든다. */
    double late = 0.02;
    StringBuilder trace;

    World(Map<String, Db> dbs) {
        for (var b : BANKS) bank.put(b, new BankService(b, BANKS, dbs.get(b), Policy.of("NONE", 0, 0)));
        for (var h : HUBS) hub.put(h, new HubService(dbs.get(h), BANKS, () -> now, 10_000));
    }

    void reset(long seed, Policy policy, Map<String, Map<String, Long>> customers, double loss, double dup) {
        safety = policy.safety();
        queue.clear(); order = 0; now = 0; cut.clear(); nodes.clear();
        for (var h : hubs) nodes.put(h, new Node(h));
        for (var b : BANKS) { nodes.put(b, new Node(b)); bank.get(b).useStandins(standins); bank.get(b).reset(customers.get(b), Trial.publicKeys(customers.get(b).keySet()), policy); }
        for (var h : HUBS) hub.get(h).useStandins(standins);
        for (var h : HUBS) hub.get(h).reset(policy.kind() != Policy.Kind.NONE, policy.needsGate() && policy.safety().catchUpGate());
        net = new Random(seed * 31 + 7);
        this.loss = loss; this.dup = dup;
        for (var b : BANKS) startBankLoops(b);
        for (var h : hubs) startHub(h);
    }

    List<String> standinsOf(String bank) { return hub.get("H1").standinsOf(bank); }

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
        if (hubs.contains(n)) startHub(n); else startBankLoops(n);
    }

    // ── 은행 동작 (BankServer와 같은 순서) ──
    private void startBankLoops(String b) {
        var s = bank.get(b);
        every(b, 200, () -> { for (var h : BANKS) if (!h.equals(b)) {
            var batch = s.openAdvices(h);
            if (!batch.items().isEmpty()) this.<List<AdviceAck>>ask(b, h, 1000, () -> bank.get(h).applyAdvices(batch), a -> { if (a != null) s.ackAdvices(h, a); });
        } });
        every(b, 1000, s::refill);
        for (var peer : standinsOf(b)) every(b, 1000, () -> {
            var to = bank.get(peer);
            var g = s.openGrants(peer);
            if (!g.items().isEmpty()) this.<Boolean>ask(b, peer, 1000, () -> { to.receiveGrants(g); return true; },
                    ok -> { if (ok != null) s.ackGrants(g.items().stream().map(Grant::id).toList()); });
            var ks = s.openKeys(peer);
            if (!ks.items().isEmpty()) this.<Boolean>ask(b, peer, 1000, () -> { to.receiveKeys(ks); return true; },
                    ok -> { if (ok != null) s.ackKeys(peer, ks.items()); });
            var sn = s.openSnapshots(peer);
            if (!sn.items().isEmpty()) this.<Boolean>ask(b, peer, 1000, () -> { to.receiveSnapshots(sn); return true; },
                    ok -> { if (ok != null) s.ackSnapshots(peer, sn.items()); });
        });
        every(b, 1000, () -> { for (var j : s.openReclaims()) reclaim(b, j, () -> { }); });
        every(b, 1000, () -> { for (var j : s.openBorrows()) borrow(b, j, () -> { }); });
    }

    private void reclaim(String b, ReclaimJob j, Runnable then) {
        this.<Long>ask(b, j.bank(), PEER_TIMEOUT, () -> bank.get(j.bank()).reclaim(j.q()), got -> { if (got != null) bank.get(b).applyReclaim(j, got); then.run(); });
    }

    private void borrow(String b, BorrowJob j, Runnable then) {
        this.<Long>ask(b, j.lender(), PEER_TIMEOUT, () -> bank.get(j.lender()).lend(b, j.ask()), got -> { if (got != null) bank.get(b).applyBorrow(j, got); then.run(); });
    }

    void debitAt(String b, Order o, boolean direct, Consumer<Reply> reply) {
        var s = bank.get(b);
        var first = direct ? s.direct(o, false) : s.debit(o, false);
        if (!first.status().equals("NEED_RECLAIM")) { reply.accept(first); return; }
        var jobs = s.reclaimsOf(o, direct);
        int[] left = {jobs.size()};
        Runnable last = () -> reply.accept(direct ? s.direct(o, true) : s.debit(o, true));
        if (jobs.isEmpty()) last.run();
        for (var j : jobs) reclaim(b, j, () -> { if (--left[0] == 0) last.run(); });
    }

    void standinAt(String st, Order o, Consumer<Reply> reply) {
        var r = bank.get(st).authorizeStandin(o, Tried.NOTHING);
        if (!r.status().equals("NEED_HOME")) { borrowIfNeeded(st, o, r, reply); return; }
        this.<Reply>call(st, o.home(), VIA_TIMEOUT, rep -> debitAt(o.home(), o, false, rep), h -> {
            if (h != null && !h.status().equals("STANDIN")) reply.accept(h.status().equals("APPROVED") ? new Reply("VIA_HOME", null) : h);
            else borrowIfNeeded(st, o, bank.get(st).authorizeStandin(o, Tried.HOME), reply);
        });
    }

    private void borrowIfNeeded(String st, Order o, Reply r, Consumer<Reply> reply) {
        if (!r.status().equals("NEED_BORROW")) { reply.accept(r); return; }
        Runnable last = () -> reply.accept(bank.get(st).authorizeStandin(o, Tried.ALL));
        var jobs = bank.get(st).borrowOf(o);
        if (jobs.isEmpty()) last.run(); else borrow(st, jobs.getFirst(), last);
    }

    // ── 중계 서버 ──
    /** HubFlow가 시키는 통신을 가상 네트워크로 보낸다. */
    private final class Wire implements HubFlow.Out {
        final String me;
        Wire(String me) { this.me = me; }
        /** replay에서 결제 하나가 지나간 길을 볼 수 있게 남긴다. */
        private <T> Consumer<T> note(String what, String to, Order o, Consumer<T> cb) {
            if (trace == null) return cb;
            log(o.pid() + " " + me + "→" + to + " " + what);
            return x -> { log(o.pid() + " " + me + "←" + to + " " + what + ": " + x); cb.accept(x); };
        }
        @Override public void ping(String b, Consumer<Boolean> cb) { ask(me, b, HubServer.BEAT_TIMEOUT, () -> true, cb); }
        @Override public void pending(String st, String home, Consumer<Long> cb) { ask(me, st, HubServer.BEAT_TIMEOUT, () -> bank.get(st).pendingAdvices(home), cb); }
        @Override public void debit(String b, Order o, Consumer<Reply> cb) { call(me, b, HubServer.HOME_TIMEOUT, rep -> debitAt(b, o, false, rep), note("출금", b, o, cb)); }
        @Override public void standin(String b, Order o, Consumer<Reply> cb) { call(me, b, HubServer.STANDIN_TIMEOUT, rep -> standinAt(b, o, rep), note("대행", b, o, cb)); }
        @Override public void cancel(String b, Cancel c, Consumer<Boolean> cb) {
            ask(me, b, 1000, () -> { if (b.equals(c.home())) bank.get(b).cancelDebit(c.pid()); else bank.get(b).cancelStandin(c.pid(), c.home()); return true; }, cb);
        }
        @Override public void prepare(String h, Prepare q, Consumer<Promise> cb) { ask(me, h, HubServer.HUB_TIMEOUT, () -> hub.get(h).prepare(q), note("맡기 " + q.ballot(), h, q.order(), cb)); }
        @Override public void accept(String h, Accept q, Consumer<Accepted> cb) { ask(me, h, HubServer.HUB_TIMEOUT, () -> hub.get(h).accept(q), note("적기 " + q.ballot(), h, q.order(), cb)); }
        @Override public void learn(String h, Decided d) { ask(me, h, 1000, () -> { hub.get(h).decide(d, false); return true; }, x -> { }); }
        @Override public void cancelDone(String h, CancelDone c) { ask(me, h, 1000, () -> { hub.get(h).cancelDone(c); return true; }, x -> { }); }
        @Override public void gate(String h, String b, Consumer<Long> cb) { ask(me, h, HubServer.BEAT_TIMEOUT, () -> flow.get(h).gateView(b), cb); }
        @Override public void later(long ms, Runnable r) { after(nodes.get(me), ms, r); }
        @Override public int random(int n) { return net.nextInt(n); }
    }

    /** 켤 때마다 HubFlow를 새로 만든다. 꺼지면서 메모리에 있던 것은 모두 사라졌기 때문이다. */
    private void startHub(String h) {
        var f = new HubFlow(h, hubs, hub.get(h), new Wire(h), safety);
        flow.put(h, f);
        for (var b : BANKS) {
            every(h, HubFlow.BEAT, () -> {
                var before = hub.get(h).state(b);
                f.beat(b, next -> { if (before != next) { log(h + ": " + b + " 상태 " + before + " → " + next); onState.accept(new String[]{b, next.name(), h}); } });
            });
            every(h, 300, () -> f.sendCancels(b));
        }
        every(h, 1000, f::sweep);
    }

    Consumer<String[]> onState = x -> { };

    /**
     * 가게가 보낸 결제. 꺼진 중계 서버에는 접속이 안 되므로 바로 다음 서버로 보낸다.
     * 결과를 모른다는 답이 오면 다음 서버로 보내고, 답이 아예 없으면 answer는 불리지 않는다.
     */
    void pay(Order o, int attempt, Consumer<Answer> answer) { pay(o, Math.floorMod(o.pid().hashCode(), hubs.size()) + attempt, hubs.size(), answer); }

    private void pay(Order o, int first, int tries, Consumer<Answer> answer) {
        for (; tries > 0; first++, tries--) {
            String h = hubs.get(first % hubs.size());
            if (!nodes.get(h).up) continue;
            int next = first + 1, left = tries - 1;
            flow.get(h).pay(o, a -> {
                if (a.status().equals("RETRY")) pay(o, next, left, answer);
                else if (!a.status().equals("BUSY")) answer.accept(a);
            });
            return;
        }
    }
}
