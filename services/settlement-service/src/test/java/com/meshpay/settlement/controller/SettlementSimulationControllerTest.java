package com.meshpay.settlement.controller;

import org.junit.jupiter.api.Test;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SettlementSimulationControllerTest {

    @Test
    void validTokenPausesAndResumesSettlementListener() {
        KafkaListenerEndpointRegistry listeners = mock(KafkaListenerEndpointRegistry.class);
        MessageListenerContainer listener = mock(MessageListenerContainer.class);
        when(listeners.getListenerContainer("payment-created-listener")).thenReturn(listener);
        when(listener.isContainerPaused()).thenReturn(true);
        SettlementSimulationController controller = new SettlementSimulationController(
                listeners, "local-demo-token", Duration.ofMinutes(2));

        assertEquals(Boolean.TRUE, controller.control("pause", "local-demo-token").get("paused"));
        assertEquals(Boolean.FALSE, controller.control("resume", "local-demo-token").get("paused"));

        verify(listener).pause();
        verify(listener).resume();
        controller.stopScheduler();
    }

    @Test
    void invalidTokenCannotChangeSettlementListenerState() {
        KafkaListenerEndpointRegistry listeners = mock(KafkaListenerEndpointRegistry.class);
        SettlementSimulationController controller = new SettlementSimulationController(
                listeners, "local-demo-token", Duration.ofMinutes(2));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.control("pause", "wrong-token"));

        assertEquals(403, exception.getStatusCode().value());
        verifyNoInteractions(listeners);
        controller.stopScheduler();
    }

    @Test
    void statusEndpointReportsListenerStateOnlyWithValidToken() {
        KafkaListenerEndpointRegistry listeners = mock(KafkaListenerEndpointRegistry.class);
        MessageListenerContainer listener = mock(MessageListenerContainer.class);
        when(listeners.getListenerContainer("payment-created-listener")).thenReturn(listener);
        when(listener.isContainerPaused()).thenReturn(false);
        SettlementSimulationController controller = new SettlementSimulationController(
                listeners, "local-demo-token", Duration.ofMinutes(2));

        assertEquals(Boolean.FALSE, controller.status("local-demo-token").get("paused"));
        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.status("wrong-token"));

        assertEquals(403, exception.getStatusCode().value());
        controller.stopScheduler();
    }

    @Test
    void pausedListenerAutomaticallyResumesAfterItsLeaseExpires() throws Exception {
        KafkaListenerEndpointRegistry listeners = mock(KafkaListenerEndpointRegistry.class);
        MessageListenerContainer listener = mock(MessageListenerContainer.class);
        when(listeners.getListenerContainer("payment-created-listener")).thenReturn(listener);
        when(listener.isContainerPaused()).thenReturn(true);
        SettlementSimulationController controller = new SettlementSimulationController(
                listeners, "local-demo-token", Duration.ofMillis(50));

        controller.control("pause", "local-demo-token");
        TimeUnit.MILLISECONDS.sleep(150);

        verify(listener).pause();
        verify(listener).resume();
        when(listener.isContainerPaused()).thenReturn(false);
        assertEquals(Boolean.FALSE, controller.status("local-demo-token").get("paused"));
        controller.stopScheduler();
    }
}
