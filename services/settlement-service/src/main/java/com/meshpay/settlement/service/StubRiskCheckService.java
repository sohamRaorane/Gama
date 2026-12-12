package com.meshpay.settlement.service;

import com.meshpay.settlement.event.PaymentCreatedEnvelope;
import java.util.logging.Logger;
import org.springframework.stereotype.Service;

@Service
public class StubRiskCheckService implements RiskCheckService {

    private static final Logger log = Logger.getLogger(StubRiskCheckService.class.getName());

    @Override
    public boolean allows(PaymentCreatedEnvelope event) {
        log.info(() -> "Risk stub passed payment " + event.payload().packetId());
        return true;
    }
}
