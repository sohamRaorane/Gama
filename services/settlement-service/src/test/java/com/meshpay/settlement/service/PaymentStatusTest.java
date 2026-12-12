package com.meshpay.settlement.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaymentStatusTest {

    @Test
    void shouldAllowOnlyForwardSettlementTransitions() {
        assertTrue(PaymentStatus.RECEIVED.canTransitionTo(PaymentStatus.VALIDATED));
        assertTrue(PaymentStatus.VALIDATED.canTransitionTo(PaymentStatus.PENDING));
        assertTrue(PaymentStatus.PENDING.canTransitionTo(PaymentStatus.PROCESSING));
        assertTrue(PaymentStatus.PROCESSING.canTransitionTo(PaymentStatus.SETTLED));
        assertTrue(PaymentStatus.PROCESSING.canTransitionTo(PaymentStatus.FAILED));
        assertFalse(PaymentStatus.SETTLED.canTransitionTo(PaymentStatus.PENDING));
        assertThrows(IllegalStateException.class,
                () -> PaymentStatus.SETTLED.requireTransitionTo(PaymentStatus.RECEIVED));
    }
}
