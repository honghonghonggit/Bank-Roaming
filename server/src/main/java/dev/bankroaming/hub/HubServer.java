package dev.bankroaming.hub;

import dev.bankroaming.core.*;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.hub.HubFlow.Answer;
import dev.bankroaming.hub.HubMsg.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** 중계 서버 한 대. 주소와 통신만 담는다. 호출 순서는 HubFlow, 저장하는 규칙은 HubService에 있다. */
@RestController
@ConditionalOnProperty(name = "role", havingValue = "hub")
public class HubServer {
    public static final long HOME_TIMEOUT = 800, STANDIN_TIMEOUT = 1000, HUB_TIMEOUT = 400, BEAT_TIMEOUT = 450;
    private final HubService hub;
    private final HubFlow flow;
    private final Net net;
    private final boolean dev;

    HubServer(DataSource ds, JsonMapper json, @Value("${roaming.hub-id}") String id, @Value("${roaming.banks}") String banks, @Value("${roaming.hubs}") String hubs,
              @Value("${roaming.standins}") int standins, @Value("${roaming.key-dir}") String keyDir, @Value("${roaming.dev}") boolean dev, @Value("${roaming.policy}") String policy) {
        net = new Net(id, banks, hubs, keyDir, json);
        hub = new HubService(new Db(ds, "hub.sql"), net.banks(), System::currentTimeMillis, 10_000);
        hub.useStandins(standins);
        String kind = policy.split(",")[0];
        // 예약 계열은 한도만큼만 내주므로 돌아온 은행이 장부에 반영하기를 기다릴 필요가 없다
        hub.useMode(!kind.equals("NONE"), !kind.equals("RESERVED") && !kind.equals("ESCROW"));
        flow = new HubFlow(id, net.hubs(), hub, new Wire());
        this.dev = dev;
    }

    /** HubFlow가 시키는 통신. 하나하나를 가상 스레드에서 보내고 답을 돌려준다. */
    private final class Wire implements HubFlow.Out {
        private static final int CANCELS = 16;
        private final Map<String, Semaphore> cancels = new ConcurrentHashMap<>();
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "timer"); t.setDaemon(true); return t; });

        private <T> void send(String to, String path, Object body, Class<T> type, long timeout, Consumer<T> cb) {
            Thread.startVirtualThread(() -> cb.accept(net.post(to, path, body, type, timeout)));
        }
        @Override public void ping(String b, Consumer<Boolean> cb) { send(b, "/hub/ping", "", Boolean.class, BEAT_TIMEOUT, cb); }
        @Override public void pending(String st, String home, Consumer<Long> cb) { send(st, "/hub/pending", home, Long.class, BEAT_TIMEOUT, cb); }
        @Override public void debit(String b, Order o, Consumer<Reply> cb) { send(b, "/hub/debit", o, Reply.class, HOME_TIMEOUT, cb); }
        @Override public void standin(String b, Order o, Consumer<Reply> cb) { send(b, "/hub/standin", o, Reply.class, STANDIN_TIMEOUT, cb); }
        /**
         * 답을 기다리는 취소가 은행마다 CANCELS건을 넘지 않게 한다. 넘으면 "답 없음"으로 돌려주고 다음 차례에 다시 보낸다.
         * 제한이 없으면 장애 동안 밀린 취소 수백 건을 중계 서버 3대가 계속 다시 보내, 막 켜진 은행이 그 요청에 깔려 다시 멈춘다.
         */
        @Override public void cancel(String b, Cancel c, Consumer<Boolean> cb) {
            var room = cancels.computeIfAbsent(b, k -> new Semaphore(CANCELS));
            if (!room.tryAcquire()) { cb.accept(null); return; }
            send(b, "/hub/cancel", c, Boolean.class, 1000, ok -> { room.release(); cb.accept(ok); });
        }
        @Override public void prepare(String h, Prepare q, Consumer<Promise> cb) { send(h, "/hubs/prepare", q, Promise.class, HUB_TIMEOUT, cb); }
        @Override public void accept(String h, Accept q, Consumer<Accepted> cb) { send(h, "/hubs/accept", q, Accepted.class, HUB_TIMEOUT, cb); }
        @Override public void learn(String h, Decided d) { send(h, "/hubs/learn", d, Boolean.class, 1000, x -> { }); }
        @Override public void cancelDone(String h, CancelDone c) { send(h, "/hubs/cancel-done", c, Boolean.class, 1000, x -> { }); }
        @Override public void gate(String h, String b, Consumer<Long> cb) { send(h, "/hubs/gate", b, Long.class, BEAT_TIMEOUT, cb); }
        @Override public void later(long ms, Runnable r) { timer.schedule(() -> { Thread.startVirtualThread(r); }, ms, TimeUnit.MILLISECONDS); }
        @Override public int random(int n) { return ThreadLocalRandom.current().nextInt(n); }
    }

    /** 가게가 부른다. 어느 중계 서버에 보내도 되고, 503이면 같은 번호로 다른 중계 서버에 다시 보내면 된다. */
    @PostMapping("/payments") Answer pay(@RequestBody Order o) throws InterruptedException {
        if (o.pid() == null || o.pid().isBlank() || o.customer() == null || o.amount() <= 0 || !hub.banks().contains(o.home()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 번호, 은행, 고객, 1원 이상의 금액이 필요합니다");
        var box = new CompletableFuture<Answer>();
        flow.pay(o, box::complete);
        try {
            var a = box.get(HubFlow.GIVE_UP + 1000, TimeUnit.MILLISECONDS);
            if (a.status().equals("BUSY")) throw new ResponseStatusException(HttpStatus.CONFLICT, "같은 결제를 처리하고 있습니다");
            if (a.status().equals("RETRY")) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "다른 중계 서버로 다시 보내 주세요");
            return a;
        } catch (ExecutionException | TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    // ── 다른 중계 서버가 부르는 것 ──
    @PostMapping("/hubs/prepare") Promise prepare(@RequestBody Prepare q) { return hub.prepare(q); }
    @PostMapping("/hubs/accept") Accepted accept(@RequestBody Accept q) { return hub.accept(q); }
    @PostMapping("/hubs/learn") boolean learn(@RequestBody Decided d) { hub.decide(d, false); return true; }
    @PostMapping("/hubs/cancel-done") boolean cancelDone(@RequestBody CancelDone c) { hub.cancelDone(c); return true; }
    @PostMapping("/hubs/gate") long gate(@RequestBody String bank) { return flow.gateView(bank.replace("\"", "")); }

    @EventListener(ApplicationReadyEvent.class)
    void loops() {
        for (var b : hub.banks()) {
            // 앞 확인이 끝난 뒤에 다음 확인을 한다. 늦은 답이 새 답을 덮으면 상태가 거꾸로 간다.
            Net.loop("beat-" + b, HubFlow.BEAT, () -> {
                var end = new CountDownLatch(1);
                flow.beat(b, s -> end.countDown());
                try { end.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            Net.loop("cancel-" + b, 300, () -> flow.sendCancels(b));
        }
        Net.loop("sweep", 1000, flow::sweep);
    }

    // ── 시연과 실험용 ──
    @GetMapping("/view") Map<String, Object> view() {
        devOnly();
        var sql = hub.db().sql;
        return Map.of(
            "banks", sql.sql("select bank, state, since_ms from bank_status order by bank").query().listOfRows(),
            "payments", sql.sql("""
                select pid, home, customer, amount, case when decided then status else 'OPEN' end as state, authorizer, reason, created_ms, decided_ms
                from payment order by created_ms desc limit 40""").query().listOfRows(),
            "log", sql.sql("select bank, state, at_ms from status_log order by id desc limit 20").query().listOfRows());
    }
    @GetMapping("/dev/audit") Map<String, Object> audit() {
        devOnly();
        return Map.of(
            "payments", hub.db().sql.sql("select pid, home, amount, case when decided then status else 'OPEN' end as state, authorizer from payment").query().listOfRows(),
            "log", hub.db().sql.sql("select bank, state, at_ms from status_log order by id").query().listOfRows(),
            "open", hub.db().num("select (select count(*) from payment where not decided) + (select count(*) from cancel_out where not done) + (select count(*) from bank_status where state <> 'UP')"));
    }
    record Mode(boolean roaming, boolean gate) {}
    @PostMapping("/dev/reset") boolean reset(@RequestBody Mode m) { devOnly(); net.blocked.clear(); hub.reset(m.roaming(), m.gate()); return true; }
    @PostMapping("/dev/block") boolean block(@RequestBody List<String> peers) { devOnly(); net.blocked.retainAll(peers); net.blocked.addAll(peers); return true; }
    private void devOnly() { if (!dev) throw new ResponseStatusException(HttpStatus.NOT_FOUND); }

    @org.springframework.context.annotation.Bean
    org.springframework.web.filter.OncePerRequestFilter guard() { return net.guard(); }
}
