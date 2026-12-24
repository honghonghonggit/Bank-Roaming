package dev.bankroaming.core;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.json.JsonMapper;

/** 다른 서버 호출. 시간 안에 정상 답을 못 받으면 이유와 관계없이 null을 준다. 상대가 처리했는지는 알 수 없다. */
public final class Net {
    private final String self;
    private final Map<String, String> urls = new LinkedHashMap<>();
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofMillis(500)).build();
    /** 실험용. 여기 든 상대와는 양방향으로 연락이 끊긴 것처럼 행동한다. */
    public final Set<String> blocked = ConcurrentHashMap.newKeySet();

    public Net(String self, String banks, JsonMapper json) {
        this.self = self;
        this.json = json;
        for (var b : banks.split(",")) urls.put(b.substring(0, b.indexOf('=')), b.substring(b.indexOf('=') + 1));
    }

    public List<String> banks() { return List.copyOf(urls.keySet()); }
    public String next(String bank) { var l = banks(); return l.get((l.indexOf(bank) + 1) % l.size()); }

    public <T> T post(String to, String path, Object body, Class<T> type, long timeoutMs) {
        try {
            if (blocked.contains(to)) { Thread.sleep(timeoutMs); return null; }
            var req = HttpRequest.newBuilder(URI.create(urls.get(to) + path)).timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json").header("X-From", self)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200 || blocked.contains(to)) return null;
            return json.readValue(res.body(), type);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 주기 작업 하나를 가상 스레드로 돌린다. 한 번 실패해도 다음 차례에 다시 한다. */
    public static void loop(String name, long everyMs, Runnable work) {
        var log = org.slf4j.LoggerFactory.getLogger("loop." + name);
        Thread.ofVirtual().name(name).start(() -> {
            while (true) {
                try { work.run(); } catch (RuntimeException e) { log.warn("{} 실패, 다음 차례에 다시 시도: {}", name, e.toString()); }
                try { Thread.sleep(everyMs); } catch (InterruptedException e) { return; }
            }
        });
    }
}
