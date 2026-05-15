package com.rinha.fraud.api;

import com.rinha.fraud.domain.search.VectorIndex;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /ready — competition health-check endpoint.
 *
 * Returns 200 only after the IVF index is fully built.
 * Returns 503 during dataset loading and index construction.
 */
@RestController
public class ReadyController {

    private final VectorIndex index;

    public ReadyController(VectorIndex index) {
        this.index = index;
    }

    @GetMapping("/ready")
    public ResponseEntity<Void> ready() {
        return index.isReady()
            ? ResponseEntity.ok().build()
            : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }
}
