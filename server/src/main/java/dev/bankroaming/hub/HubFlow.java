package dev.bankroaming.hub;

import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import dev.bankroaming.hub.HubMsg.*;
import dev.bankroaming.hub.HubService.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 중계 서버 한 대의 호출 순서. 실제 서버와 시뮬레이터가 이 코드를 그대로 같이 쓴다.
 *
 * 결제 하나는 이렇게 지나간다.
 *  1. 맡기: 과반에 결제를 적고 "내가 맡는다"는 약속을 받는다. 그 전에는 은행을 부르지 않는다.
 *     그래서 이 서버가 죽어도 나머지가 결제의 존재를 알고, 과반과 끊긴 서버는 돈을 움직이지 못한다.
 *  2. 은행 부르기: 원 은행, 답이 없으면 대행 은행.
 *  3. 확정: 과반이 같은 결과를 적으면 확정이다. 가게에는 그 뒤에 답한다.
 * 메모리에 있는 것(Attempt)은 서버가 죽으면 사라져도 된다. 필요한 것은 모두 HubService가 먼저 적는다.
 */
public final class HubFlow {
    public static final long WAIT_LIMIT = 3000, GIVE_UP = 7000, ABANDON = 6000, BEAT = 500;

    /** 바깥과의 통신과 시간. 답을 못 받으면 null로 부른다. 답은 정확히 한 번 온다. */
    public interface Out {
        void ping(String bank, Consumer<Boolean> cb);
        void pending(String standin, String home, Consumer<Long> cb);
        void debit(String bank, Order o, Consumer<Reply> cb);
        void standin(String bank, Order o, Consumer<Reply> cb);
        void cancel(String bank, Cancel c, Consumer<Boolean> cb);
        void prepare(String hub, Prepare q, Consumer<Promise> cb);
        void accept(String hub, Accept q, Consumer<Accepted> cb);
        void learn(String hub, Decided d);
        void cancelDone(String hub, CancelDone c);
        void gate(String hub, String bank, Consumer<Long> cb);
        void later(long ms, Runnable r);
        /** 0 이상 n 미만. 시뮬레이터에서는 시드로 정해진다. */
        int random(int n);
    }

    /** status: APPROVED, DECLINED, BUSY(다른 서버가 처리 중), RETRY(여기서는 결과를 알 수 없음. 다른 중계 서버로 다시 보내면 된다) */
    public record Answer(String status, String reason, String authorizer) {}

    private final String self;
    private final List<String> peers;
    private final int index, majority;
    private final HubService hub;
    private final Out out;
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> inFlight = new HashMap<>();      // 원 은행별로 대행 은행의 답을 기다리는 결제 수
    // synchronized를 쓰지 않는다. 자바 21의 가상 스레드는 synchronized 안에서 DB를 기다리면 실제 스레드를 붙잡고 있다.
    private final ReentrantLock flightLock = new ReentrantLock();

    private static void locked(ReentrantLock l, Runnable work) {
        l.lock();
        try { work.run(); } finally { l.unlock(); }
    }

    private final boolean cancelAllOnTakeover;

    public HubFlow(String self, List<String> hubs, HubService hub, Out out) { this(self, hubs, hub, out, Policy.Safety.ON); }

    /** safety는 안전장치를 꺼 보는 실험에서만 바꾼다. */
    public HubFlow(String self, List<String> hubs, HubService hub, Out out, Policy.Safety safety) {
        cancelAllOnTakeover = safety.takeoverCancel();
        this.self = self;
        this.hub = hub;
        this.out = out;
        index = hubs.indexOf(self);
        majority = safety.quorum() ? hubs.size() / 2 + 1 : 1;
        peers = hubs.stream().filter(h -> !h.equals(self)).toList();
    }

    public void pay(Order o, Consumer<Answer> cb) { start(o, cb, false); }

    private void start(Order o, Consumer<Answer> cb, boolean cleanup) {
        if (!active.add(o.pid())) { cb.accept(new Answer("BUSY", null, null)); return; }
        var a = new Attempt(o, cb, cleanup);
        out.later(GIVE_UP, () -> a.answer(new Answer("RETRY", null, null)));
        a.prepare(false);
    }

    private enum Next { HOME, STANDIN, WAIT }

    /** 결제 한 건을 처리하는 한 번의 시도. */
    private final class Attempt {
        final ReentrantLock lock = new ReentrantLock();
        final Order o;
        final Consumer<Answer> cb;
        final boolean cleanup;
        final Set<String> unsure = new LinkedHashSet<>();   // 돈을 움직였을 수 있는 은행
        boolean ended, takeover, busy;                      // busy: 다른 서버가 처리 중이라고 답한 서버가 있음
        long ballot, seen, waited;
        Next next;
        int tries;
        int round;                                          // 지난 단계에 대한 늦은 답을 버리기 위한 번호
        Value mine;

        Attempt(Order o, Consumer<Answer> cb, boolean cleanup) { this.o = o; this.cb = cb; this.cleanup = cleanup; }

        void answer(Answer a) {
            locked(lock, () -> {
                if (ended) return;
                ended = true;
                active.remove(o.pid());
                cb.accept(a);
            });
        }

        void decided(Value v) { answer(new Answer(v.status(), v.reason(), v.authorizer())); }

        // ── 1. 맡기 ──
        void prepare(boolean force) { locked(lock, () -> prepareLocked(force)); }

        private void prepareLocked(boolean force) {
            if (ended) return;
            seen = Math.max(seen, hub.promised(o.pid()));
            ballot = (seen / 16 + 1) * 16 + index;
            busy = false;
            int r = ++round;
            var got = new ArrayList<Promise>();
            int[] left = {peers.size()};
            var q = new Prepare(o, ballot, force);
            // 자기 DB에 먼저 적는다. 그래야 다시 켜져도 같은 순번을 두 번 쓰지 않는다.
            onPromise(r, got, left, hub.prepare(q), force);
            if (r == round) for (var h : peers) out.prepare(h, q, p -> locked(lock, () -> { left[0]--; onPromise(r, got, left, p, force); }));
        }

        private void onPromise(int r, List<Promise> got, int[] left, Promise p, boolean force) {
            if (ended || r != round) return;
            if (p != null) {
                seen = Math.max(seen, p.promised());
                if (p.decided() != null) { round++; hub.decide(new Decided(o, p.decided()), false); decided(p.decided()); return; }
                if (p.reused()) { round++; answer(new Answer("DECLINED", "PID_REUSED", null)); return; }
                if (p.busy()) {
                    // 자기 서버의 표시에 막혔으면 다른 서버에는 묻지도 않는다. 물으면 그쪽 표시만 새로 늘어난다.
                    if (left[0] == peers.size()) { round++; answer(new Answer("BUSY", null, null)); return; }
                    busy = true;
                    // 죽은 서버의 답까지 기다리지 않고 바로 내린다. 그 사이에 온 다른 서버가 우리 표시에 막히지 않게 한다.
                    hub.release(o.pid(), ballot);
                }
                if (p.ok()) got.add(p);
                else if (!p.busy()) retrySoon(r, force);
            }
            if (got.size() >= majority) { round++; prepared(got); }
            else if (got.size() + left[0] < majority) {
                round++;
                if (busy) answer(new Answer("BUSY", null, null));
                else again(force);
            }
        }

        /** 다른 서버와 순번이 부딪쳤거나 과반이 답하지 않았다. 같은 순간에 또 부딪치지 않게 조금 다르게 쉰다. */
        private void again(boolean force) {
            // 메시지 하나가 사라진 것일 수 있어 두 번 더 해 보고, 그래도 안 되면 다른 중계 서버로 보내게 한다. 아직 아무 은행도 부르지 않았다.
            if (!cleanup && !takeover && mine == null && unsure.isEmpty() && tries >= 2) { answer(new Answer("RETRY", null, null)); return; }
            backOff(force);
        }

        /**
         * 더 큰 순번을 본 서버가 있다. 죽은 서버의 답까지 기다리면 그 사이 순번이 또 밀리므로, 조금만 쉬고 더 큰 순번으로 다시 맡는다.
         * 그 전에 과반이 모이면 round가 바뀌어 아무 일도 하지 않는다.
         */
        private void retrySoon(int r, boolean force) {
            long ms = 50L << Math.min(tries++, 6);
            out.later(ms + out.random((int) ms), () -> locked(lock, () -> { if (r == round) prepareLocked(force); }));
        }

        /** 갈수록 길게 쉰다. 느려진 서버가 계속 더 큰 순번으로 끼어들면 멀쩡한 서버도 끝내지 못한다. */
        private void backOff(boolean force) {
            long ms = 50L << Math.min(tries++, 6);
            out.later(ms + out.random((int) ms * 2), () -> prepare(force));
        }

        private void prepared(List<Promise> got) {
            // 앞선 시도가 있었다면 어느 은행을 불렀는지 알 수 없으므로 모두 불렀다고 본다.
            // 은행을 부르려면 과반의 약속이 필요하고 과반끼리는 반드시 겹치므로, 앞선 시도를 놓치지 않는다.
            if (got.stream().anyMatch(p -> p.prior() > 0)) takeover = true;
            var old = got.stream().filter(p -> p.accepted() != null).max(Comparator.comparingLong(Promise::accBallot));
            // 이미 적힌 결과가 있으면 확정됐을 수도 있으므로 내 결과를 버리고 그것을 따른다.
            if (old.isPresent()) propose(old.get().accepted());
            else if (mine != null) propose(mine);
            else if (cleanup) propose(new Value("DECLINED", null, "ABANDONED", ""));
            else route();
        }

        // ── 2. 은행 부르기 ──
        private void route() {
            // 상태를 읽는 것과 "대행 중"으로 세는 것을 한 번에 한다. 나누면 그 사이에 복구가 끝난 줄 알고 문을 열 수 있다.
            locked(flightLock, () -> {
                next = switch (hub.state(o.home())) {
                    case UP -> Next.HOME;
                    case DOWN, CATCHUP -> hub.roaming() ? Next.STANDIN : Next.HOME;
                    case CUTOVER -> Next.WAIT;
                };
                if (next == Next.STANDIN) inFlight.merge(o.home(), 1, Integer::sum);
            });
            switch (next) {
                case HOME -> home();
                case STANDIN -> standins();
                case WAIT -> {
                    if ((waited += 50) > WAIT_LIMIT) propose(new Value("DECLINED", null, "CUTOVER_WAIT", ""));
                    else out.later(50, () -> locked(lock, () -> { if (!ended) route(); }));
                }
            }
        }

        private void home() {
            unsure.add(o.home());
            int r = ++round;
            out.debit(o.home(), o, x -> locked(lock, () -> {
                if (ended || r != round) return;
                if (x != null && x.status().equals("APPROVED")) { propose(new Value("APPROVED", o.home(), null, "")); return; }
                if (x != null && x.status().equals("DECLINED")) { unsure.remove(o.home()); propose(new Value("DECLINED", null, x.reason(), "")); return; }
                locked(flightLock, () -> {
                    next = hub.roaming() && hub.state(o.home()) != BankState.CUTOVER ? Next.STANDIN : Next.WAIT;
                    if (next == Next.STANDIN) inFlight.merge(o.home(), 1, Integer::sum);
                });
                if (next == Next.STANDIN) standins(); else propose(new Value("DECLINED", null, "HOME_TIMEOUT", ""));
            }));
        }

        /** 대신할 은행을 차례로 부른다. 멈춘 것으로 아는 은행은 건너뛰되, 모두 멈춘 것으로 보이면 그래도 물어본다. */
        private void standins() {
            var all = hub.standinsOf(o.home());
            var up = all.stream().filter(b -> hub.state(b) == BankState.UP).toList();
            standin(new ArrayDeque<>(up.isEmpty() ? all : up));
        }

        private void standin(Deque<String> left) {
            String st = left.poll();
            unsure.add(st);
            // 대행 은행이 원 은행에 물어봤을 수 있으므로 원 은행도 돈을 뺐을 수 있다.
            unsure.add(o.home());
            int r = ++round;
            out.standin(st, o, x -> locked(lock, () -> {
                // 답이 없으면 다음 은행으로 간다. 앞 은행도 승인했을 수 있지만 확정할 때 취소가 가고,
                // 원 은행은 두 은행의 결과를 모두 받아도 취소되지 않은 한 곳에만 돈을 준다.
                boolean next = !ended && r == round && x == null && !left.isEmpty();
                if (!next) locked(flightLock, () -> inFlight.merge(o.home(), -1, Integer::sum));
                if (ended || r != round) return;
                if (next) standin(left);
                else if (x == null) propose(new Value("DECLINED", null, "STANDIN_TIMEOUT", ""));
                else if (x.status().equals("APPROVED")) propose(new Value("APPROVED", st, null, ""));
                // 여기서 st를 "돈을 안 움직였다"고 보면 안 된다. 같은 요청이 겹쳐 닿으면 대행 은행이 하나에는 원 은행의 답을 전하고
                // 다른 하나는 스스로 승인할 수 있다. 취소를 보내 두면 어느 쪽이 먼저든 표시가 남아 하나로 정리된다.
                else if (x.status().equals("VIA_HOME")) propose(new Value("APPROVED", o.home(), null, ""));
                else propose(new Value("DECLINED", null, x.reason(), ""));
            }));
        }

        // ── 3. 확정 ──
        private void propose(Value v) {
            mine = withCancels(v);
            int r = ++round;
            int[] yes = {0}, left = {peers.size()};
            var q = new Accept(o, ballot, mine);
            onAccepted(r, yes, left, hub.accept(q));
            if (r == round) for (var h : peers) out.accept(h, q, a -> locked(lock, () -> { left[0]--; onAccepted(r, yes, left, a); }));
        }

        private void onAccepted(int r, int[] yes, int[] left, Accepted a) {
            if (ended || r != round) return;
            if (a != null) { seen = Math.max(seen, a.promised()); if (a.ok()) yes[0]++; }
            if (yes[0] >= majority) {
                round++;
                var d = new Decided(o, mine);
                hub.decide(d, true);
                for (var h : peers) out.learn(h, d);
                decided(mine);
            } else if (yes[0] + left[0] < majority) {
                // 과반이 답하지 않았다고 거절로 답하면 안 된다. 이미 확정됐는데 답만 못 받았을 수 있다.
                round++;
                backOff(true);
            }
        }

        /**
         * 결과와 맞지 않게 돈을 움직였을 수 있는 은행에는 취소를 보낸다. 요청보다 취소가 먼저 닿아도 은행이 표시를 남긴다.
         * 원 은행이 뺐는데 대행 은행이 승인한 결제는 취소하지 않는다. 대행 결과가 도착하면 결제 번호로 짝을 맞춘다.
         */
        private Value withCancels(Value v) {
            var to = new TreeSet<String>(unsure);
            if (takeover && cancelAllOnTakeover) { to.add(o.home()); to.addAll(hub.standinsOf(o.home())); }
            if (v.cancels() != null && !v.cancels().isEmpty()) to.addAll(List.of(v.cancels().split(",")));
            if (v.approved()) { to.remove(v.authorizer()); to.remove(o.home()); }
            return new Value(v.status(), v.authorizer(), v.reason(), String.join(",", to));
        }
    }

    // ───────────── 주기 작업 ─────────────

    /** 은행 상태 확인. */
    public void beat(String bank, Consumer<BankState> after) {
        out.ping(bank, ok -> {
            var st = hub.state(bank);
            if (ok == null || (st != BankState.CATCHUP && st != BankState.CUTOVER)) { after.accept(hub.heartbeat(bank, ok != null, null)); return; }
            var sts = hub.standinsOf(bank);
            // 대행 은행에 밀린 결과가 없고, 연락되는 다른 중계 서버도 대행을 멈췄을 때만 0이 된다.
            var sum = new Sum(sts.size() + (st == BankState.CUTOVER ? peers.size() : 0), total -> after.accept(hub.heartbeat(bank, true, total)));
            locked(flightLock, () -> sum.total += inFlight.getOrDefault(bank, 0));
            for (var s : sts) out.pending(s, bank, n -> sum.add(n, true));
            if (st == BankState.CUTOVER) for (var h : peers) out.gate(h, bank, n -> sum.add(n, false));
        });
    }

    private static final class Sum {
        int left; long total; boolean unknown;
        final Consumer<Long> done;
        Sum(int n, Consumer<Long> done) { left = n; this.done = done; }
        void add(Long n, boolean needed) {
            synchronized (this) {   // DB도 통신도 하지 않는 짧은 구간
                if (n != null) total += n; else if (needed) unknown = true;
                if (--left > 0) return;
            }
            done.accept(unknown ? null : total);
        }
    }

    /** 다른 중계 서버가 묻는다. 이 은행에 대해 아직 끝나지 않은 대행 수. 아직 대행으로 보내는 중이면 0이 될 수 없다. */
    public long gateView(String bank) {
        flightLock.lock();
        try {
            var st = hub.state(bank);
            return inFlight.getOrDefault(bank, 0) + (st == BankState.DOWN || st == BankState.CATCHUP ? 1 : 0);
        } finally { flightLock.unlock(); }
    }

    public void sendCancels(String bank) {
        for (var c : hub.openCancels(bank)) out.cancel(bank, new Cancel(c.pid(), c.home()), ok -> {
            if (ok == null) return;
            var done = new CancelDone(c.pid(), bank);
            hub.cancelDone(done);
            for (var h : peers) out.cancelDone(h, done);
        });
    }

    /** 맡은 서버가 죽어 멈춘 결제를 끝낸다. 적힌 결과가 있으면 그대로, 없으면 거절로 확정한다. 서버마다 다른 때에 나서게 한다. */
    public void sweep() {
        for (var o : hub.abandoned(ABANDON + index * 1500L)) if (!active.contains(o.pid())) start(o, a -> { }, true);
    }
}
