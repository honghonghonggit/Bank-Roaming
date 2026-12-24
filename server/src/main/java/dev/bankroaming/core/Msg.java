package dev.bankroaming.core;

import java.util.List;

/** 은행과 중계 서버가 주고받는 메시지. */
public final class Msg {
    private Msg() {}

    public record Order(String pid, String home, String customer, long amount) {}

    /** status: APPROVED, DECLINED, NEED_RECLAIM(한도를 돌려받아야 가능), STANDIN(이미 대행 은행이 처리함),
     *  NEED_HOME(대행 은행이 원 은행에 직접 물어봐야 함), VIA_HOME(대행 은행이 원 은행의 승인을 받아 전달함) */
    public record Reply(String status, String reason) {
        public static Reply ok() { return new Reply("APPROVED", null); }
        public static Reply no(String why) { return new Reply("DECLINED", why); }
    }

    public record Cancel(String pid, String home) {}

    public record Advice(long seq, String pid, String kind, String customer, long amount, long quota) {}
    public record AdviceBatch(String from, List<Advice> items) {}
    /** 반영 결과와 함께 그 순간의 사용 가능 잔액을 돌려준다. */
    public record AdviceAck(long seq, String customer, long free, long version) {}

    public record Grant(long id, String customer, long amount) {}
    public record GrantBatch(String home, List<Grant> items) {}

    public record Snapshot(String customer, long free, long version) {}
    public record SnapshotBatch(String home, List<Snapshot> items) {}

    public record Reclaim(String home, String rid, String customer, long want) {}
}
