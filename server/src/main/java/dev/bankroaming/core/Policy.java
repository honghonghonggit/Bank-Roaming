package dev.bankroaming.core;

/**
 * 원 은행이 멈췄을 때 대행 은행이 무엇을 근거로 승인할지.
 *
 * @param quotaPct 평소에 잔액의 몇 %를 대행 한도로 떼어 둘지
 * @param cap      잔액을 확인하지 못한 채 고객 한 명에게 승인할 수 있는 최대 금액
 */
public record Policy(Kind kind, int quotaPct, long cap, Safety safety) {

    public enum Kind {
        /** 대행 없음. 비교 기준. */
        NONE,
        /** 잔액을 보지 않고 고객당 고정 금액까지 승인. 카드 대행 승인(STIP)의 가장 단순한 형태로, 비교 기준. */
        FIXED,
        /** 미리 떼어 둔 한도 안에서만 승인. */
        RESERVED,
        /** 마지막으로 받은 잔액까지 승인. */
        SNAPSHOT,
        /** 떼어 둔 한도를 먼저 쓰고, 모자라면 마지막 잔액을 보고 cap까지만 추가 승인. */
        HYBRID,
        /**
         * HYBRID 개선판. 원 은행이 살아 있으면 대행 은행이 원 은행에 직접 물어보고,
         * 두 은행의 연락이 끊기면 원 은행도 스스로 일부를 남겨 둔다. 자세한 규칙은 BankService의 "연락 확인" 참고.
         */
        LEASE;

        boolean quota() { return this == RESERVED || this == HYBRID || this == LEASE; }
        boolean cap() { return this == FIXED || this == HYBRID || this == LEASE; }
    }

    /** 안전장치를 하나씩 꺼서 실험이 실제로 오류를 잡아내는지 확인하기 위한 스위치. 운영 값은 모두 true다. */
    public record Safety(boolean matchOriginal, boolean tombstone, boolean catchUpGate, boolean snapshotVersion) {
        public static final Safety ON = new Safety(true, true, true, true);
    }

    public Policy {
        if (!kind.quota()) quotaPct = 0;
        if (!kind.cap()) cap = 0;
    }

    public static Policy of(String kind, int quotaPct, long cap) {
        return new Policy(Kind.valueOf(kind.toUpperCase()), quotaPct, cap, Safety.ON);
    }

    public Policy with(Safety s) { return new Policy(kind, quotaPct, cap, s); }

    public boolean usesSnapshot() { return kind == Kind.SNAPSHOT || kind == Kind.HYBRID || kind == Kind.LEASE; }
    public boolean usesLease() { return kind == Kind.LEASE; }
    public boolean usesQuota() { return quotaPct > 0; }
}
