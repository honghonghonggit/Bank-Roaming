package dev.bankroaming.core;

import java.util.List;

/** 은행과 중계 서버가 주고받는 메시지. */
public final class Msg {
    private Msg() {}

    /** 고객이 서명한 결제. 대행 은행과 원 은행이 각각 서명을 확인한다. */
    public record Order(String pid, String home, String customer, long amount, String sig) {
        public static String text(String pid, String home, String customer, long amount) {
            return String.join("|", "pay", pid, home, customer, String.valueOf(amount));
        }
        public boolean signedBy(String publicKey) { return Sign.ok(publicKey, text(pid, home, customer, amount), sig); }
    }

    /** status: APPROVED, DECLINED, NEED_RECLAIM(한도를 돌려받아야 가능), STANDIN(이미 대행 은행이 처리함),
     *  NEED_HOME(대행 은행이 원 은행에 직접 물어봐야 함), NEED_BORROW(다른 대행 은행에서 한도를 빌려야 함), VIA_HOME(대행 은행이 원 은행의 승인을 받아 전달함) */
    public record Reply(String status, String reason) {
        public static Reply ok() { return new Reply("APPROVED", null); }
        public static Reply no(String why) { return new Reply("DECLINED", why); }
    }

    public record Cancel(String pid, String home) {}

    public record Advice(long seq, String pid, String kind, String customer, long amount, long quota, String sig) {}
    public record AdviceBatch(String from, List<Advice> items) {}
    /** 반영 결과와 함께 그 순간의 사용 가능 잔액을 돌려준다. */
    public record AdviceAck(long seq, String customer, long free, long version) {}

    public record Grant(long id, String customer, long amount) {}
    public record GrantBatch(String home, List<Grant> items) {}

    public record Snapshot(String customer, long free, long version) {}
    public record SnapshotBatch(String home, List<Snapshot> items) {}

    public record CustomerKey(String customer, String key) {}
    public record KeyBatch(String home, List<CustomerKey> items) {}

    public record Reclaim(String home, String rid, String customer, long want) {}
    /** 대행 은행끼리 한도를 빌리는 요청. 고객이 실제로 서명한 결제에 필요한 만큼만 빌릴 수 있다. */
    public record Lend(Order order, long want) {}
}
