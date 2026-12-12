package com.meshpay.settlement.service;

import com.meshpay.settlement.event.PaymentCreatedEnvelope;

/** Day 21 hook; Phase 6 replaces this permissive stub with fraud rules. */
public interface RiskCheckService {

    boolean allows(PaymentCreatedEnvelope event);
}
