package dev.bankroaming.sim;

import dev.bankroaming.core.Msg.*;
import dev.bankroaming.core.Policy;
import dev.bankroaming.core.Sign;
import dev.bankroaming.hub.HubFlow.Answer;
import java.util.*;

/** 시드 하나로 만든 결제와 장애를 한 번 돌리고 장부를 검사한다. 결제와 장애는 승인 방식과 무관하게 시드로만 정해진다. */
final class Trial {
    /** 메시지가 사라지거나 두 번 가는 비율. 드문 버그를 찾을 때 loss=, dup=로 심하게 올린다. */
    static double LOSS = 0.01, DUP = 0.02;
    static final long LENGTH = 120_000;
    static final int CUSTOMERS = 20;

    record Pay(long at, String pid, String home, String customer, long amount, int kind) {}   // kind 0 결제, 1 직접 출금, 2 입금
    record Fault(long at, long until, String type, String node) {}

    /** 실험 결과 한 줄. 이름이 그대로 결과 파일의 열이 된다. */
    static final class Result {
        long seed; String policy; int quotaPct; long cap;
        int outagePays, outageAffordable, outageApproved, falseDeclines, unaffordableApproved;
        int normalPays, normalAffordable, normalApproved, tiedDeclines;
        long outageAffordableAmt, outageApprovedAmt, overdraft, maxOverdraft; int overdraftCustomers;
        double tiedPct; long recoverMsSum, recoverMsMax; int recovers;
        int directPays, directAffordable, directApproved; long attackBalance, attackLoss; String attackType;
        int standinCount, matched, cancelled, directDeclinedTied, unheard, unanswered, borrowed; int hubs, standins;
        List<String> violations = new ArrayList<>();
    }

    final long seed;
    final Map<String, Map<String, Long>> customers = new LinkedHashMap<>();
    final List<Pay> pays = new ArrayList<>();
    final List<Fault> faults = new ArrayList<>();

    /**
     * 실험 종류. random: 무작위 장애, attack: 이중 사용 공격, gap: 은행이 꺼지기 직전에 전액 출금,
     * reorder: 메시지 순서가 심하게 바뀌는 중에 gap, relink: 은행은 켜졌는데 대행 은행과는 아직 끊겨 있을 때 또 결제
     */
    final String scenario;
    final boolean attack;
    static final long[] GAPS = {200, 500, 1000, 2000, 5000};
    private long gapMs() { return scenario.equals("reorder") ? 5000 : GAPS[(int) (seed % GAPS.length)]; }

    Trial(long seed, String scenario) {
        this.seed = seed;
        this.scenario = scenario;
        this.attack = !List.of("random", "hub", "double").contains(scenario);
        var r = new Random(seed);
        for (var b : World.BANKS) {
            var m = new LinkedHashMap<String, Long>();
            for (int i = 0; i < CUSTOMERS; i++) m.put(b + String.format("%03d", i), Math.round(200_000 * Math.exp(r.nextGaussian() * 0.9)) / 100 * 100);
            customers.put(b, m);
        }
        long t = 3000;
        for (int n = 0; t < LENGTH; n++) {
            t += 1 + (long) (-Math.log(1 - r.nextDouble()) * 170);
            String b = World.BANKS.get(r.nextInt(3));
            // 일부 고객이 훨씬 자주 결제한다
            String c = b + String.format("%03d", (int) ((attack ? CUSTOMERS - ATTACKERS : CUSTOMERS) * Math.pow(r.nextDouble(), 1.8)));
            double k = r.nextDouble();
            int kind = k < 0.70 ? 0 : k < 0.93 ? 1 : 2;
            long amt = Math.max(1000, Math.round((kind == 2 ? 60_000 : 13_000) * Math.exp(r.nextGaussian())) / 100 * 100);
            pays.add(new Pay(t, "p" + n, b, c, amt, kind));
        }
        makeFaults(new Random(seed * 131 + 5));
    }

    /** 공격 실험의 장애. 종류를 하나로 고정해야 어떤 장애에서 손실이 나는지 알 수 있다. */
    static final String[] ATTACK_TYPES = {"CRASH", "CUT_HUB", "ISOLATE"};
    static final int ATTACKERS = 4;

    private void makeFaults(Random r) {
        if (attack) {
            for (int i = 0; i < 3; i++) {
                long at = 15_000 + i * 35_000L + r.nextInt(5000);
                String type = scenario.equals("attack") ? ATTACK_TYPES[(int) (seed % 3)] : "CRASH";
                faults.add(new Fault(at, at + 20_000, type, World.BANKS.get(i)));
                if (scenario.equals("relink")) faults.add(new Fault(at, at + 26_000, "CUT_PEER", World.BANKS.get(i)));
            }
            return;
        }
        if (scenario.equals("hub")) {
            // 중계 서버마다 한 번씩 따로 고장 난다. 때가 겹칠 수도 있다. 한 대만 쓰는 실험에서는 첫 번째 서버의 고장만 일어난다
            for (var h : World.HUBS) { long t = 5_000 + r.nextInt(95_000); add(t, t + 5_000 + r.nextInt(10_000), new String[]{"CRASH", "ISOLATE", "CUT_HUBS", "SLOW"}[r.nextInt(4)], h); }
        }
        String[] types = {"CRASH", "CUT_HUB", "ISOLATE", "SLOW"};
        int n = 1 + r.nextInt(2);
        for (int i = 0; i < n; i++) {
            String v = World.BANKS.get(r.nextInt(3));
            long at = 10_000 + r.nextInt(60_000), len = 5_000 + r.nextInt(35_000);
            faults.add(new Fault(at, Math.min(at + len, LENGTH - 1000), types[r.nextInt(4)], v));
            long end = at + len;
            // 복구 도중 다시 멈추는 경우
            if (r.nextInt(2) == 0) { long a2 = end + 100 + r.nextInt(3000); add(a2, a2 + 1000 + r.nextInt(8000), types[r.nextInt(3)], v); }
            // 대행 은행까지 같이 멈추는 경우
            if (r.nextInt(5) == 0) { long a3 = at + r.nextInt((int) len); add(a3, a3 + 2000 + r.nextInt(10_000), types[r.nextInt(3)], World.BANKS.get((World.BANKS.indexOf(v) + 1) % 3)); }
        }
        if (scenario.equals("hub")) return;
        if (scenario.equals("double")) {
            // 위의 무작위 장애 대신, 이웃한 두 은행이 겹쳐서 멈춘다. 무엇이 먼저인지와 종류는 무작위다
            faults.clear();
            int v = r.nextInt(3);
            for (int k = 0; k < 2; k++) {
                long at = 15_000 + k * 50_000L + r.nextInt(10_000);
                for (int d = 0; d < 2; d++) { long a = at + r.nextInt(6_000); add(a, a + 12_000 + r.nextInt(15_000), types[r.nextInt(3)], World.BANKS.get((v + k + d) % 3)); }
            }
            return;
        }
        // 중계 서버 장애. 은행 장애와 겹치도록 따로 뽑는다
        for (int i = r.nextInt(3); i > 0; i--) {
            String h = World.HUBS.get(r.nextInt(3));
            long a = 8_000 + r.nextInt(90_000), len = 1000 + r.nextInt(15_000);
            String type = new String[]{"CRASH", "CRASH", "ISOLATE", "CUT_HUBS", "SLOW"}[r.nextInt(5)];
            add(a, a + len, type, h);
            // 두 대가 함께 꺼지면 과반이 없어 결제가 멈춘다. 그래도 장부는 맞아야 한다
            if (r.nextInt(5) == 0) add(a + r.nextInt(1000), a + len, "CRASH", World.HUBS.get((World.HUBS.indexOf(h) + 1) % 3));
        }
        if (r.nextInt(4) == 0) { long a = 8_000 + r.nextInt(90_000); add(a, a + 2000 + r.nextInt(15_000), "CUT_ONE", World.BANKS.get(r.nextInt(3))); }
    }
    private void add(long a, long b, String type, String node) { if (b < LENGTH) faults.add(new Fault(a, b, type, node)); }

    private void apply(World w, Fault f, boolean on, int[] down) {
        w.log(f.node + " " + f.type + (on ? " 시작" : " 끝"));
        switch (f.type) {
            case "CRASH" -> { if (on) { down[0]++; w.crash(f.node); } else if (--down[0] == 0) w.restart(f.node); }
            case "CUT_HUB", "CUT_HUBS" -> { for (var h : w.hubs) if (!h.equals(f.node)) w.cutLink(f.node, h, on); }
            // 은행이 중계 서버 한 대와만 끊긴다. 중계 서버마다 은행 상태를 다르게 보게 된다
            case "CUT_ONE" -> w.cutLink(f.node, w.hubs.get((int) (f.at % w.hubs.size())), on);
            case "ISOLATE" -> { for (var n : w.nodes.keySet()) if (!n.equals(f.node)) w.cutLink(f.node, n, on); }
            case "CUT_PEER" -> { for (var st : w.standinsOf(f.node)) w.cutLink(f.node, st, on); }
            case "SLOW" -> w.nodes.get(f.node).slow = on;
            default -> throw new IllegalStateException();
        }
    }

    private boolean outage(String bank, long t) {
        return faults.stream().anyMatch(f -> f.node.equals(bank) && !List.of("SLOW", "CUT_PEER", "CUT_ONE").contains(f.type) && f.at <= t && t < f.until);
    }

    Result run(World w, Policy policy) {
        var out = new Result();
        out.seed = seed; out.hubs = w.hubs.size(); out.standins = w.standins; out.policy = policy.kind().name(); out.quotaPct = policy.quotaPct(); out.cap = policy.cap();
        w.late = scenario.equals("reorder") ? 0.3 : 0.02;
        w.reset(seed, policy, customers, LOSS, DUP);

        // 실제로 있어야 할 잔액. 은행 장부와 따로 계산해서 비교한다.
        var truth = new HashMap<String, Long>();
        customers.values().forEach(truth::putAll);
        var answers = new HashMap<String, String>();
        var counted = new HashSet<String>();
        var down = new HashMap<String, int[]>();
        var healAt = new HashMap<String, Long>();

        for (var f : faults) {
            if (!w.nodes.containsKey(f.node)) continue;
            var d = down.computeIfAbsent(f.node, k -> new int[1]);
            w.at(f.at, () -> { apply(w, f, true, d); healAt.remove(f.node); });
            w.at(f.until, () -> { apply(w, f, false, d); if (!outage(f.node, w.now) && World.BANKS.contains(f.node)) healAt.put(f.node, w.now); });
        }
        w.onState = s -> {
            // 중계 서버마다 따로 판단하므로 모두가 정상으로 볼 때를 복구로 친다
            if (s[1].equals("UP") && w.hubs.stream().allMatch(h -> !w.nodes.get(h).up || w.hub.get(h).state(s[0]).name().equals("UP")) && healAt.containsKey(s[0])) {
                long ms = w.now - healAt.remove(s[0]);
                out.recovers++; out.recoverMsSum += ms; out.recoverMsMax = Math.max(out.recoverMsMax, ms);
            }
        };

        for (var p : pays) {
            var o = signed(p.pid, p.home, p.customer, p.amount);
            if (p.kind == 2) {
                w.at(p.at, () -> { if (w.nodes.get(p.home).up) { w.bank.get(p.home).deposit(p.pid, p.customer, p.amount); truth.merge(p.customer, p.amount, Long::sum); } });
            } else if (p.kind == 1) {
                w.at(p.at, () -> { if (w.nodes.get(p.home).up) w.debitAt(p.home, o, true, r -> {
                    out.directPays++;
                    boolean ok = r.status().equals("APPROVED");
                    if (truth.get(p.customer) >= p.amount) { out.directAffordable++; if (ok) out.directApproved++; }
                    if (ok) truth.merge(p.customer, -p.amount, Long::sum);
                    else if ("TIED".equals(r.reason())) out.directDeclinedTied++;
                }); });
            } else {
                boolean inOutage = outage(p.home, p.at);
                // 답이 없으면 가게가 같은 번호로 다시 보낸다
                for (int i = 0; i < 4; i++) { int k = i; w.at(p.at + i * 2500L, () -> {
                    if (answers.containsKey(p.pid)) return;
                    w.pay(o, k, s -> settle(w, out, p, s, inOutage, truth, answers, counted));
                }); }
                // 끝내 답을 못 받은 결제도 실패로 센다. 빼면 중계 서버가 멈춘 방식이 오히려 좋아 보인다
                w.at(p.at + 16_000, () -> {
                    if (!counted.add(p.pid)) return;
                    boolean can = truth.get(p.customer) >= p.amount;
                    out.unanswered++;
                    w.log(p.pid + " 끝내 답 없음, 처음 보낸 때 " + p.at);
                    if (inOutage) { out.outagePays++; if (can) { out.outageAffordable++; out.outageAffordableAmt += p.amount; out.falseDeclines++; } }
                    else { out.normalPays++; if (can) out.normalAffordable++; }
                });
                // 답을 받은 뒤에 또 보내는 중복 요청
                if (p.amount % 700 == 0) w.at(p.at + 9000, () -> w.pay(o, 4, s -> settle(w, out, p, s, inOutage, truth, answers, counted)));
            }
        }
        if (attack) addAttacks(w, out, truth, answers);
        double[] tied = new double[2];
        for (long t = 5000; t <= LENGTH; t += 5000) w.at(t, () -> { for (var b : World.BANKS) {
            var db = w.bank.get(b).db();
            tied[0] += db.num("select coalesce(sum(held),0) from account");
            tied[1] += db.num("select coalesce(sum(greatest(balance,0)),0) from account");
        } });

        w.runUntil(LENGTH);
        w.late = 0.02;      // 장애가 끝난 뒤를 보는 것이므로 심한 지연도 함께 끝낸다
        boolean quiet = false;
        for (int i = 0; i < 180 && !quiet; i++) { w.runUntil(w.now + 1000); quiet = i > 12 && Checker.quiet(w); }
        out.tiedPct = 100 * tied[0] / tied[1];
        if (!quiet) out.violations.add("NOT_SETTLED 복구 뒤에도 밀린 일이 남음");
        Checker.check(w, policy, truth, answers, out);
        return out;
    }

    /**
     * 장애를 아는 고객이 같은 돈을 두 번 쓰려고 한다.
     * 연결이 끊긴 동안에는 창구에서 전액을 빼면서 동시에 가게에서 결제하고,
     * 은행이 꺼졌을 때는 먼저 결제한 뒤 은행이 켜지자마자 창구에서 전액을 뺀다.
     */
    private void addAttacks(World w, Result out, Map<String, Long> truth, Map<String, String> answers) {
        var r = new Random(seed * 17 + 3);
        out.attackType = switch (scenario) { case "attack" -> faults.get(0).type; case "gap" -> String.valueOf(gapMs()); default -> scenario; };
        for (var f : faults) if (!f.type.equals("CUT_PEER")) for (int i = CUSTOMERS - ATTACKERS; i < CUSTOMERS; i++) {
            String c = f.node + String.format("%03d", i);
            boolean crash = f.type.equals("CRASH");
            boolean before = scenario.equals("gap") || scenario.equals("reorder");
            long at = f.at + 3000 + r.nextInt(2000);
            long[] all = new long[1];
            w.at(before ? f.at - (scenario.equals("reorder") ? 10_000 : gapMs()) - 20 : at, () -> { all[0] = truth.get(c); out.attackBalance += all[0]; });
            for (int k = 0; k < 5; k++) {
                String pid = "x" + c + "-" + k;
                w.at(at + r.nextInt(400), () -> w.pay(signed(pid, f.node, c, all[0] / 5), 0, s -> {
                    if (answers.putIfAbsent(pid, s.status()) == null && s.status().equals("APPROVED")) truth.merge(c, -(all[0] / 5), Long::sum);
                }));
            }
            for (int k = 0; k < 5; k++) {
                String pid = "y" + c + "-" + k;
                long when = scenario.equals("reorder") ? f.at - 10_000 + k * 1000L : before ? f.at - gapMs() + k * 5L : scenario.equals("relink") ? f.until + 1500 + k * 500L : (crash ? f.until + 20 : at) + k * 150L + r.nextInt(50);
                if (scenario.equals("relink")) {
                    w.at(when, () -> w.pay(signed(pid, f.node, c, all[0] / 5), 0, s -> {
                        if (answers.putIfAbsent(pid, s.status()) == null && s.status().equals("APPROVED")) truth.merge(c, -(all[0] / 5), Long::sum);
                    }));
                } else w.at(when, () -> w.debitAt(f.node, signed(pid, f.node, c, all[0] / 5), true, s -> {
                    if (s.status().equals("APPROVED")) truth.merge(c, -(all[0] / 5), Long::sum);
                }));
            }
        }
    }

    private static final Map<String, java.security.KeyPair> KEYS = new java.util.concurrent.ConcurrentHashMap<>();
    static java.security.KeyPair key(String customer) { return KEYS.computeIfAbsent(customer, c -> Sign.newKey()); }
    static Map<String, String> publicKeys(Collection<String> customers) {
        var m = new HashMap<String, String>();
        customers.forEach(c -> m.put(c, Sign.text(key(c).getPublic())));
        return m;
    }
    static Order signed(String pid, String home, String customer, long amount) {
        return new Order(pid, home, customer, amount, Sign.sign(key(customer).getPrivate(), Order.text(pid, home, customer, amount)));
    }

    private void settle(World w, Result out, Pay p, Answer s, boolean inOutage, Map<String, Long> truth, Map<String, String> answers, Set<String> counted) {
        String before = answers.putIfAbsent(p.pid, s.status());
        if (before != null && !before.equals(s.status())) out.violations.add("ANSWER_CHANGED " + p.pid);
        boolean ok = s.status().equals("APPROVED"), can = truth.get(p.customer) >= p.amount;
        // 답 없음으로 이미 센 결제라도 늦게 온 답이 승인이면 돈은 빠진 것이 맞다
        if (ok && before == null) truth.merge(p.customer, -p.amount, Long::sum);
        if (!counted.add(p.pid)) return;
        w.log(p.pid + " " + p.customer + " " + p.amount + " " + s.status() + " " + (ok ? s.authorizer() : s.reason()));
        if (inOutage) {
            out.outagePays++;
            if (can) { out.outageAffordable++; out.outageAffordableAmt += p.amount; if (ok) { out.outageApproved++; out.outageApprovedAmt += p.amount; } else out.falseDeclines++; }
            else if (ok) out.unaffordableApproved++;
        } else {
            out.normalPays++;
            if (can) { out.normalAffordable++; if (ok) out.normalApproved++; }
            if ("TIED".equals(s.reason())) out.tiedDeclines++;
        }
    }
}
