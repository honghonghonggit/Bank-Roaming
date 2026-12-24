package dev.bankroaming.hub;

import dev.bankroaming.core.Msg.Order;

/** 중계 서버끼리 주고받는 메시지. */
public final class HubMsg {
    private HubMsg() {}

    /** 결제의 최종 결과. cancels는 결과와 맞지 않는 처리를 했을 수 있어 취소를 보내야 하는 은행들(쉼표로 이음). */
    public record Value(String status, String authorizer, String reason, String cancels) {
        boolean approved() { return status.equals("APPROVED"); }
    }

    /** 1단계: "이 결제는 이 순번으로 내가 맡겠다". force가 아니면 다른 서버가 한창 처리 중인 결제는 빼앗지 않는다. */
    public record Prepare(Order order, long ballot, boolean force) {}
    /**
     * 1단계의 답.
     * @param prior    전에 맡았던 순번. 0보다 크면 다른 시도가 이미 은행을 불렀을 수 있다
     * @param promised 지금 약속한 가장 큰 순번
     */
    public record Promise(boolean ok, boolean busy, boolean reused, long prior, long promised, long accBallot, Value accepted, Value decided) {}

    /** 2단계: "결과를 이렇게 적어 달라". */
    public record Accept(Order order, long ballot, Value value) {}
    public record Accepted(boolean ok, long promised) {}

    public record Decided(Order order, Value value) {}
    public record CancelDone(String pid, String bank) {}
}
