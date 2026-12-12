package com.meshpay.settlement.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import jakarta.annotation.PreDestroy;

/** Local-demo controls for pausing and resuming payment settlement. */
@RestController
@RequestMapping("/internal/simulation/settlement")
@ConditionalOnProperty(name = "meshpay.simulation-control-enabled", havingValue = "true")
public class SettlementSimulationController {

    private static final String LISTENER_ID = "payment-created-listener";
    private final KafkaListenerEndpointRegistry listeners;
    private final String controlToken;
    private final Duration pauseLimit;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "settlement-demo-pause-lease");
        thread.setDaemon(true);
        return thread;
    });
    private ScheduledFuture<?> autoResume;
    private MessageListenerContainer pausedListener;

    public SettlementSimulationController(KafkaListenerEndpointRegistry listeners,
                                          @Value("${meshpay.simulation-control-token:}") String controlToken,
                                          @Value("${meshpay.simulation-control-pause-limit:PT2M}") Duration pauseLimit) {
        this.listeners = listeners;
        this.controlToken = controlToken;
        this.pauseLimit = pauseLimit;
    }

    @PostMapping("/{action}")
    public synchronized Map<String, Object> control(@PathVariable String action,
                                                    @RequestHeader(name = "X-Simulation-Control-Token", required = false)
                                                    String requestToken) {
        verifyToken(requestToken);
        MessageListenerContainer listener = listeners.getListenerContainer(LISTENER_ID);
        if (listener == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Settlement listener is not available");
        }
        if ("pause".equals(action)) {
            listener.pause();
            pausedListener = listener;
            scheduleAutoResume();
            awaitPause(listener);
            return Map.of("paused", true);
        }
        if ("resume".equals(action)) {
            listener.resume();
            cancelAutoResume();
            return Map.of("paused", false);
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown settlement control action");
    }

    @GetMapping("/status")
    public Map<String, Object> status(
            @RequestHeader(name = "X-Simulation-Control-Token", required = false) String requestToken) {
        verifyToken(requestToken);
        MessageListenerContainer listener = listeners.getListenerContainer(LISTENER_ID);
        if (listener == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Settlement listener is not available");
        }
        return Map.of("paused", listener.isContainerPaused());
    }

    private void awaitPause(MessageListenerContainer listener) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!listener.isContainerPaused() && System.nanoTime() < deadline) {
            try {
                TimeUnit.MILLISECONDS.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Settlement listener pause was interrupted", exception);
            }
        }
        if (!listener.isContainerPaused()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Settlement listener did not pause in time");
        }
    }

    private synchronized void scheduleAutoResume() {
        cancelScheduledResume();
        autoResume = scheduler.schedule(this::resumeExpiredPause,
                pauseLimit.toMillis(), TimeUnit.MILLISECONDS);
    }

    private synchronized void resumeExpiredPause() {
        if (pausedListener == null) {
            return;
        }
        try {
            pausedListener.resume();
            pausedListener = null;
            autoResume = null;
        } catch (RuntimeException exception) {
            autoResume = scheduler.schedule(this::resumeExpiredPause, 5, TimeUnit.SECONDS);
        }
    }

    private void cancelAutoResume() {
        cancelScheduledResume();
        pausedListener = null;
    }

    private void cancelScheduledResume() {
        if (autoResume != null) {
            autoResume.cancel(false);
            autoResume = null;
        }
    }

    @PreDestroy
    void stopScheduler() {
        scheduler.shutdownNow();
    }

    private void verifyToken(String requestToken) {
        if (controlToken.isBlank() || requestToken == null
                || !MessageDigest.isEqual(controlToken.getBytes(StandardCharsets.UTF_8),
                requestToken.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Settlement demo control token is invalid");
        }
    }
}
