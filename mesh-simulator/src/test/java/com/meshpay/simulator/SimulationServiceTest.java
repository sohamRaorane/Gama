package com.meshpay.simulator;

import com.meshpay.crypto.PaymentSerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationServiceTest {

    @Test
    void missingBridgeKeepsEncryptedPacketOfflineUntilTtlExpires() {
        SimulationService service = new SimulationService(PaymentSerializer.objectMapper());

        SimulationService.SimulationView view = service.create(
                new SimulationService.SimulationRequest("user-123", "user-456", 2_450, false, "NORMAL"));

        assertEquals("NO_BRIDGE", view.status());
        assertNull(view.bridgeId());
        assertFalse(view.processed());
        assertFalse(view.createdPublished());
        assertFalse(view.resultPublished());
        assertTrue(view.error().contains("no payment was submitted"));
        assertEquals(4, view.hops().size());
        assertEquals(3, view.hops().getFirst().ttl());
        assertEquals(0, view.hops().getLast().ttl());
        assertTrue(view.stages().getFirst().complete());
        assertTrue(view.stages().subList(1, view.stages().size()).stream()
                .noneMatch(SimulationService.StageView::complete));
        assertTrue(view.ledger().isEmpty());

        SimulationService.SimulationView status = service.status(view.packetId());
        assertEquals("NO_BRIDGE", status.status());
        assertEquals(view.hops(), status.hops());
    }
}
