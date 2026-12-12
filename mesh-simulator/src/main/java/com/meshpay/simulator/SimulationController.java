package com.meshpay.simulator;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/simulations")
@RequiredArgsConstructor
public class SimulationController {

    private final SimulationService simulationService;

    @PostMapping
    public ResponseEntity<SimulationService.SimulationView> create(
            @RequestBody SimulationService.SimulationRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(simulationService.create(request));
    }

    @GetMapping("/{packetId}")
    public ResponseEntity<?> status(@PathVariable String packetId) {
        SimulationService.SimulationView view = simulationService.status(packetId);
        if (view == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Simulation was not found. Start a new payment to continue."));
        }
        return ResponseEntity.ok(view);
    }

    @PostMapping("/{packetId}/resume")
    public ResponseEntity<?> resumeSettlement(@PathVariable String packetId) {
        SimulationService.SimulationView view = simulationService.resumeSettlement(packetId);
        if (view == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Simulation was not found. Start a new payment to continue."));
        }
        return ResponseEntity.ok(view);
    }
}
