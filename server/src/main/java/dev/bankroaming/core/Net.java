package dev.bankroaming.core;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 서버끼리의 호출. 요청과 응답에 모두 서명한다.
 * 시간 안에 정상 답을 못 받으면 이유와 관계없이 null을 준다. 상대가 처리했는지는 알 수 없다.
 */
public final class Net {
    /** 이보다 오래된 요청은 버린다. 그 안에 다시 보낸 요청은 번호 덕분에 두 번 처리되지 않는다. */
    static final long FRESH_MS = 10_000;
    private final String self;
    private final PrivateKey key;
    private final Map<String, String> urls = new LinkedHashMap<>(), publicKeys = new HashMap<>();
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofMillis(500)).build();
    /** 실험용. 여기 든 상대와는 양방향으로 연락이 끊긴 것처럼 행동한다. */
    public final Set<String> blocked = ConcurrentHashMap.newKeySet();

    private final List<String> banks, hubs;

    public Net(String self, String banks, String hubs, String keyDir, JsonMapper json) {
        this.self = self;
        this.json = json;
        this.banks = addresses(banks);
        this.hubs = addresses(hubs);
        key = Sign.privateKey(Path.of(keyDir), self);
        for (var n : urls.keySet()) publicKeys.put(n, Sign.publicKey(Path.of(keyDir), n));
    }

    private List<String> addresses(String list) {
        var names = new ArrayList<String>();
        for (var b : list.split(",")) { names.add(b.substring(0, b.indexOf('='))); urls.put(names.getLast(), b.substring(b.indexOf('=') + 1)); }
        return List.copyOf(names);
    }

    public List<String> banks() { return banks; }
    public List<String> hubs() { return hubs; }
    public String next(String bank) { return banks.get((banks.indexOf(bank) + 1) % banks.size()); }

    private static String requestText(String from, String to, String path, String time, byte[] body) {
        return String.join("|", "req", from, to, path, time, Sign.hash(body));
    }
    /** 응답 서명에 요청 서명을 넣는다. 다른 요청에 대한 진짜 응답을 가져다 붙이지 못하게 한다. */
    private static String responseText(String requestSig, byte[] body) { return "res|" + requestSig + "|" + Sign.hash(body); }

    public <T> T post(String to, String path, Object body, Class<T> type, long timeoutMs) {
        try {
            if (blocked.contains(to)) { Thread.sleep(timeoutMs); return null; }
            byte[] data = json.writeValueAsBytes(body);
            String time = String.valueOf(System.currentTimeMillis());
            String sig = Sign.sign(key, requestText(self, to, path, time, data));
            var req = HttpRequest.newBuilder(URI.create(urls.get(to) + path)).timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json").header("X-From", self).header("X-Time", time).header("X-Sig", sig)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200 || blocked.contains(to)) return null;
            if (!Sign.ok(publicKeys.get(to), responseText(sig, res.body()), res.headers().firstValue("X-Sig").orElse(null))) return null;
            return json.readValue(res.body(), type);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** /hub/와 /hubs/는 중계 서버만, /peer/는 다른 은행만 부를 수 있게 한다. */
    public OncePerRequestFilter guard() {
        return new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest q, HttpServletResponse s, FilterChain c) throws IOException, ServletException {
                String path = q.getRequestURI();
                if (!path.startsWith("/hub/") && !path.startsWith("/hubs/") && !path.startsWith("/peer/")) { c.doFilter(q, s); return; }
                String from = q.getHeader("X-From"), time = q.getHeader("X-Time"), sig = q.getHeader("X-Sig");
                byte[] body = q.getInputStream().readAllBytes();
                boolean role = from != null && !from.equals(self) && (path.startsWith("/peer/") ? banks : hubs).contains(from);
                if (!role || !fresh(time) || !Sign.ok(publicKeys.get(from), requestText(from, self, path, time, body), sig)) { s.setStatus(401); return; }
                if (blocked.contains(from)) {
                    try { Thread.sleep(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    s.setStatus(503);
                    return;
                }
                var out = new ContentCachingResponseWrapper(s);
                c.doFilter(new Replay(q, body), out);
                out.setHeader("X-Sig", Sign.sign(key, responseText(sig, out.getContentAsByteArray())));
                out.copyBodyToResponse();
            }
        };
    }

    private static boolean fresh(String time) {
        try { return Math.abs(System.currentTimeMillis() - Long.parseLong(time)) <= FRESH_MS; }
        catch (NumberFormatException e) { return false; }
    }

    /** 서명을 확인하느라 이미 읽은 본문을 컨트롤러가 다시 읽게 한다. */
    private static final class Replay extends HttpServletRequestWrapper {
        private final byte[] body;
        Replay(HttpServletRequest q, byte[] body) { super(q); this.body = body; }
        @Override public ServletInputStream getInputStream() {
            var in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return in.read(); }
                @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener l) { throw new UnsupportedOperationException(); }
            };
        }
        @Override public BufferedReader getReader() { return new BufferedReader(new InputStreamReader(getInputStream(), java.nio.charset.StandardCharsets.UTF_8)); }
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
