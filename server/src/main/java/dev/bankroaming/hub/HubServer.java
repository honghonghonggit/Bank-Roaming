package dev.bankroaming.hub;

import dev.bankroaming.core.*;
import dev.bankroaming.core.Msg.*;
import dev.bankroaming.hub.HubService.*;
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

/** 중계 서버. 호출 순서만 담고, 결과를 정하는 규칙은 HubService에 있다. */
@RestController
@ConditionalOnProperty(name = "role", havingValue = "hub")
public class HubServer {
    static final long HOME_TIMEOUT = 800, STANDIN_TIMEOUT = 800, BEAT = 500, WAIT_LIMIT = 3000;
    private final HubService hub;
    private final Net net;
    private final boolean dev;

    HubServer(DataSource ds, JsonMapper json, @Value("${roaming.banks}") String banks, @Value("${roaming.key-dir}") String keyDir, @Value("${roaming.dev}") boolean dev) {
        net = new Net("HUB", banks, keyDir, json);
        hub = new HubService(new Db(ds, "hub.sql"), net.banks(), System::currentTimeMillis, 10_000);
        this.dev = dev;
        hub.recover();
    }

    public record Answer(String status, String reason, String authorizer) {}

    @PostMapping("/payments") Answer pay(@RequestBody Order o) throws InterruptedException {
        if (o.pid() == null || o.pid().isBlank() || o.customer() == null || o.amount() <= 0 || !hub.banks().contains(o.home()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 번호, 은행, 고객, 1원 이상의 금액이 필요합니다");
        long limit = System.nanoTime() + WAIT_LIMIT * 1_000_000;
        var s = hub.accept(o);
        while (true) {
            switch (s.next()) {
                case DONE -> { return new Answer(s.status(), s.reason(), s.authorizer()); }
                case BUSY -> throw new ResponseStatusException(HttpStatus.CONFLICT, "같은 결제를 처리하고 있습니다");
                case HOME -> s = hub.homeResult(o.pid(), net.post(o.home(), "/hub/debit", o, Reply.class, HOME_TIMEOUT));
                case STANDIN -> s = hub.standinResult(o.pid(), net.post(hub.standinOf(o.home()), "/hub/standin", o, Reply.class, STANDIN_TIMEOUT));
                case WAIT -> { Thread.sleep(50); s = System.nanoTime() > limit ? hub.giveUp(o.pid()) : hub.resume(o); }
            }
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void loops() {
        for (var b : hub.banks()) {
            Net.loop("beat-" + b, BEAT, () -> {
                boolean ok = net.post(b, "/hub/ping", "", Boolean.class, BEAT - 50) != null;
                var st = hub.state(b);
                Long pending = ok && (st == BankState.CATCHUP || st == BankState.CUTOVER)
                        ? net.post(hub.standinOf(b), "/hub/pending", b, Long.class, BEAT - 50) : null;
                hub.heartbeat(b, ok, pending);
            });
            Net.loop("cancel-" + b, 300, () -> {
                for (var c : hub.openCancels(b)) {
                    if (net.post(b, "/hub/cancel", new Cancel(c.pid(), c.home()), Boolean.class, 1000) == null) return;
                    hub.cancelDone(c.id());
                }
            });
        }
    }

    // ── 시연과 실험용 ──
    @GetMapping("/view") Map<String, Object> view() {
        devOnly();
        var sql = hub.db().sql;
        return Map.of(
            "banks", sql.sql("select bank, state, since_ms from bank_status order by bank").query().listOfRows(),
            "payments", sql.sql("select pid, home, customer, amount, state, authorizer, reason, created_ms, decided_ms from payment order by created_ms desc limit 40").query().listOfRows(),
            "log", sql.sql("select bank, state, at_ms from status_log order by id desc limit 20").query().listOfRows());
    }
    @GetMapping("/dev/audit") Map<String, Object> audit() {
        devOnly();
        return Map.of(
            "payments", hub.db().sql.sql("select pid, home, amount, state, authorizer from payment").query().listOfRows(),
            "log", hub.db().sql.sql("select bank, state, at_ms from status_log order by id").query().listOfRows(),
            "open", hub.db().num("select (select count(*) from payment where state in ('HOME','STANDIN','WAIT')) + (select count(*) from cancel_out where not done) + (select count(*) from bank_status where state <> 'UP')"));
    }
    record Mode(boolean roaming, boolean gate) {}
    @PostMapping("/dev/reset") boolean reset(@RequestBody Mode m) { devOnly(); hub.reset(m.roaming(), m.gate()); return true; }
    private void devOnly() { if (!dev) throw new ResponseStatusException(HttpStatus.NOT_FOUND); }
}
