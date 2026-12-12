package com.meshpay.settlement.service;

import java.util.EnumSet;
import java.util.Map;

/** Explicit state-transition guard for a payment's settlement lifecycle. */
public enum PaymentStatus {
    RECEIVED,
    VALIDATED,
    PENDING,
    PROCESSING,
    SETTLED,
    INVALID,
    FAILED;

    private static final Map<PaymentStatus, EnumSet<PaymentStatus>> ALLOWED = Map.of(
            RECEIVED, EnumSet.of(VALIDATED, INVALID),
            VALIDATED, EnumSet.of(PENDING, FAILED),
            PENDING, EnumSet.of(PROCESSING, FAILED),
            PROCESSING, EnumSet.of(SETTLED, FAILED),
            INVALID, EnumSet.noneOf(PaymentStatus.class),
            SETTLED, EnumSet.noneOf(PaymentStatus.class),
            FAILED, EnumSet.noneOf(PaymentStatus.class)
    );

    public boolean canTransitionTo(PaymentStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    public void requireTransitionTo(PaymentStatus next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException("Payment transition is not allowed: " + this + " -> " + next);
        }
    }
}
