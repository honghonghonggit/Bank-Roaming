package dev.bankroaming.sim;

import dev.bankroaming.core.Db;
import dev.bankroaming.core.Policy;
import dev.bankroaming.core.Policy.Safety;
import java.io.PrintWriter;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * 사용법: sim 모드=main|sweep|ablation|replay 시드=1..1000 작업=4 결과=../results
 * replay는 시드 하나를 자세한 기록과 함께 다시 돌린다.
 */
public final class SimMain {
    private static String only = "";

    private record Job(String label, long seed, Policy policy, int hubs, int standins) {}

    public static void main(String[] args) throws Exception {
        var opt = new HashMap<String, String>();
        for (var a : args) if (a.contains("=")) opt.put(a.substring(0, a.indexOf('=')), a.substring(a.indexOf('=') + 1));
        String mode = opt.getOrDefault("mode", "main");
        String[] range = opt.getOrDefault("seeds", "1..20").split("\\.\\.");
        long from = Long.parseLong(range[0]), to = Long.parseLong(range[range.length - 1]);
        int workers = Integer.parseInt(opt.getOrDefault("workers", "4"));

        Trial.LOSS = Double.parseDouble(opt.getOrDefault("loss", "0.01"));
        Trial.DUP = Double.parseDouble(opt.getOrDefault("dup", "0.02"));
        if (opt.containsKey("only")) only = opt.get("only");

        if (mode.equals("replay")) {
            var w = world(90 + Integer.parseInt(opt.getOrDefault("slot", "0")));     // 돌고 있는 실험의 스키마를 건드리지 않는다
            w.hubs = World.HUBS.subList(0, hubsOf("", opt));
            w.standins = standinsOf("", opt);
            w.trace = new StringBuilder();
            var t = new Trial(from, opt.getOrDefault("kind", "random"));
            t.faults.forEach(f -> System.out.println(f));
            var r = t.run(w, policy(opt.getOrDefault("policy", "HYBRID"), opt));
            System.out.print(w.trace);
            r.violations.forEach(System.out::println);
            return;
        }

        var jobs = new ArrayList<Job>();
        for (long s = from; s <= to; s++) for (var e : plan(mode).entrySet()) if (e.getKey().startsWith(only)) jobs.add(new Job(e.getKey(), s, e.getValue(), hubsOf(e.getKey(), opt), standinsOf(e.getKey(), opt)));
        var next = new AtomicInteger();
        var results = new Trial.Result[jobs.size()];
        long start = System.currentTimeMillis();
        try (var pool = Executors.newFixedThreadPool(workers)) {
            var fs = new ArrayList<Future<?>>();
            for (int i = 0; i < workers; i++) {
                int id = i;
                fs.add(pool.submit(() -> {
                    var w = world(id);
                    for (int j; (j = next.getAndIncrement()) < jobs.size(); ) {
                        var job = jobs.get(j);
                        w.hubs = World.HUBS.subList(0, job.hubs); w.standins = job.standins;
                        try { results[j] = new Trial(job.seed, kindOf(mode)).run(w, job.policy); }
                        catch (RuntimeException e) { throw new IllegalStateException(job.toString(), e); }
                        if ((j + 1) % 500 == 0) System.out.printf("%d/%d (%ds)%n", j + 1, jobs.size(), (System.currentTimeMillis() - start) / 1000);
                    }
                    return null;
                }));
            }
            for (var f : fs) f.get();
        }
        var file = Path.of(opt.getOrDefault("out", "../results"), "sim-" + opt.getOrDefault("name", mode) + ".csv");
        Files.createDirectories(file.getParent());
        var cols = Arrays.stream(Trial.Result.class.getDeclaredFields()).filter(f -> !f.getName().equals("violations")).toList();
        try (var o = new PrintWriter(Files.newBufferedWriter(file))) {
            o.println("label," + String.join(",", cols.stream().map(f -> f.getName()).toList()) + ",violationCount,violationKinds");
            for (int j = 0; j < results.length; j++) {
                var r = results[j];
                var kinds = new TreeSet<String>();
                r.violations.forEach(v -> kinds.add(v.split(" ")[0]));
                var row = new ArrayList<String>();
                row.add(jobs.get(j).label);
                for (var f : cols) row.add(String.valueOf(f.get(r)));
                row.add(String.valueOf(r.violations.size()));
                row.add(String.join("|", kinds));
                o.println(String.join(",", row));
            }
        }
        var bad = new TreeMap<String, List<String>>();
        for (int j = 0; j < results.length; j++) if (!results[j].violations.isEmpty())
            bad.computeIfAbsent(jobs.get(j).label, k -> new ArrayList<>()).add(jobs.get(j).seed + ": " + results[j].violations.get(0));
        System.out.printf("%d회, %d초, 저장 %s%n", results.length, (System.currentTimeMillis() - start) / 1000, file);
        bad.forEach((k, v) -> System.out.println(k + " 위반 " + v.size() + "회, 예: " + v.subList(0, Math.min(4, v.size()))));
    }

    /** 이름표 앞의 "중계 1대"가 중계 서버 수를 정한다. */
    private static int hubsOf(String label, Map<String, String> opt) {
        return label.startsWith("중계 ") ? label.charAt(3) - '0' : Integer.parseInt(opt.getOrDefault("hubs", "3"));
    }

    /** 이름표 끝의 "/대행 1곳"이 대신할 은행 수를 정한다. */
    private static int standinsOf(String label, Map<String, String> opt) {
        int i = label.indexOf("/대행 ");
        return i >= 0 ? label.charAt(i + 4) - '0' : Integer.parseInt(opt.getOrDefault("standins", "2"));
    }

    private static String kindOf(String mode) { return List.of("attack", "gap", "reorder", "relink", "hub", "double").contains(mode) ? mode : "random"; }

    private static Policy policy(String kind, Map<String, String> o) {
        var s = o.getOrDefault("off", "");
        return Policy.of(kind, Integer.parseInt(o.getOrDefault("pct", kind.equals("RESERVED") ? "30" : kind.equals("ESCROW") ? "50" : "15")), Long.parseLong(o.getOrDefault("cap", kind.equals("ESCROW") ? "100000" : "50000")))
                .with(Safety.ON.without(s));
    }

    private static Map<String, Policy> plan(String mode) {
        var m = new LinkedHashMap<String, Policy>();
        switch (mode) {
            case "main", "attack", "gap" -> {
                m.put("NONE", Policy.of("NONE", 0, 0));
                m.put("FIXED", Policy.of("FIXED", 0, 50_000));
                m.put("RESERVED", Policy.of("RESERVED", 30, 0));
                m.put("SNAPSHOT", Policy.of("SNAPSHOT", 0, 0));
                m.put("HYBRID", Policy.of("HYBRID", 15, 50_000));
                m.put("ESCROW", Policy.of("ESCROW", 50, 100_000));
            }
            case "sweep" -> {
                for (int q : new int[]{10, 20, 30, 50, 70}) m.put("RESERVED-" + q, Policy.of("RESERVED", q, 0));
                for (int q : new int[]{0, 10, 20, 30}) for (long c : new long[]{20_000, 50_000, 100_000}) {
                    m.put("HYBRID-" + q + "-" + c / 1000, Policy.of("HYBRID", q, c));
                }
                for (int q : new int[]{30, 50, 70}) for (long c : new long[]{50_000, 100_000, 200_000, 0}) m.put("ESCROW-" + q + "-" + c / 1000, Policy.of("ESCROW", q, c));
                for (long c : new long[]{20_000, 50_000, 100_000}) m.put("FIXED-" + c / 1000, Policy.of("FIXED", 0, c));
                m.put("SNAPSHOT", Policy.of("SNAPSHOT", 0, 0));
            }
            case "reorder" -> {
                for (var k : new String[]{"SNAPSHOT", "HYBRID"}) {
                    m.put(k + "/전부 켬", policy(k, Map.of()));
                    m.put(k + "/잔액 번호 확인 끔", policy(k, Map.of("off", "version")));
                }
            }
            case "relink" -> {
                for (var k : new String[]{"RESERVED", "SNAPSHOT", "HYBRID", "ESCROW"}) {
                    m.put(k + "/전부 켬", policy(k, Map.of()));
                    m.put(k + "/반영 후 재개 끔", policy(k, Map.of("off", "gate")));
                }
            }
            case "ablation" -> {
                for (var k : new String[]{"RESERVED", "SNAPSHOT", "HYBRID", "ESCROW"}) {
                    var p = policy(k, Map.of());
                    m.put(k + "/전부 켬", p);
                    m.put(k + "/짝 맞추기 끔", p.with(Safety.ON.without("match")));
                    m.put(k + "/취소 표시 끔", p.with(Safety.ON.without("tombstone")));
                    m.put(k + "/반영 후 재개 끔", p.with(Safety.ON.without("gate")));
                    m.put(k + "/잔액 번호 확인 끔", p.with(Safety.ON.without("version")));
                }
            }
            case "double", "single" -> {
                for (int n = 1; n <= 2; n++) for (var k : new String[]{"FIXED", "RESERVED", "SNAPSHOT", "HYBRID", "ESCROW"}) m.put(k + "/대행 " + n + "곳", policy(k, Map.of()));
            }
            case "hub" -> {
                var p = policy("ESCROW", Map.of());
                m.put("중계 1대", p);
                m.put("중계 3대", p);
                m.put("중계 3대/과반 확인 끔", p.with(Safety.ON.without("quorum")));
                m.put("중계 3대/이어받을 때 취소 끔", p.with(Safety.ON.without("takeover")));
            }
            default -> throw new IllegalArgumentException(mode);
        }
        return m;
    }

    static World world(int worker) {
        String base = System.getenv().getOrDefault("SIM_DB", "jdbc:postgresql://localhost:5432/roaming_sim");
        String user = System.getenv().getOrDefault("DB_USER", "roaming"), pw = System.getenv().getOrDefault("DB_PASSWORD", "roaming");
        var dbs = new HashMap<String, Db>();
        for (var n : List.of("A", "B", "C", "H1", "H2", "H3")) {
            String schema = "w" + worker + "_" + n.toLowerCase();
            var admin = new SingleConnectionDataSource(base, user, pw, true);
            org.springframework.jdbc.core.simple.JdbcClient.create(admin).sql("drop schema if exists " + schema + " cascade").update();
            org.springframework.jdbc.core.simple.JdbcClient.create(admin).sql("create schema " + schema).update();
            admin.destroy();
            dbs.put(n, new Db(new SingleConnectionDataSource(base + "?currentSchema=" + schema + "&options=-csynchronous_commit%3Doff", user, pw, true),
                    World.HUBS.contains(n) ? "hub.sql" : "bank.sql"));
        }
        return new World(dbs);
    }
}
