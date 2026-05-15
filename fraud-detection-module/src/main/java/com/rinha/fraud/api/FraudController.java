package com.rinha.fraud.api;

import com.rinha.fraud.api.dto.FraudRequest;
import com.rinha.fraud.api.dto.FraudResponse;
import com.rinha.fraud.domain.search.QuantizedDataset;
import com.rinha.fraud.domain.search.VectorIndex;
import com.rinha.fraud.domain.vectorization.Vectorizer;
import com.rinha.fraud.infra.dataset.VectorQuantizer;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

/**
 * POST /fraud-score — fraud detection endpoint (SPEC-05 Section 3).
 *
 * Hot path (SPEC-05 Section 8):
 *   1. Jackson deserialises FraudRequest      ~0.1 ms
 *   2. Vectorizer.vectorize()                 ~0.01 ms
 *   3. VectorQuantizer.quantizeVector()       ~0.001 ms
 *   4. IvfIndex.query() (SIMD + int8 scan)    ~1-3 ms
 *   5. Score computation                      ~0.001 ms
 *   6. Jackson serialise FraudResponse        ~0.05 ms
 */
@RestController
public class FraudController {

    private final Vectorizer      vectorizer;
    private final VectorIndex     index;
    private final QuantizedDataset dataset;

    public FraudController(Vectorizer vectorizer, VectorIndex index, QuantizedDataset dataset) {
        this.vectorizer = vectorizer;
        this.index      = index;
        this.dataset    = dataset;
    }

    @PostMapping(
        path     = "/fraud-score",
        consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public Mono<ResponseEntity<FraudResponse>> fraudScore(
            @RequestBody Mono<FraudRequest> requestMono) {

        return requestMono
            .map(req -> {
                float[] floatVec  = vectorizer.vectorize(req);
                byte[]  queryVec  = VectorQuantizer.quantizeVector(floatVec);
                int[]   neighbors = index.query(queryVec, 5);
                return score(neighbors);
            })
            .map(ResponseEntity::ok)
            .onErrorResume(ServerWebInputException.class, ex ->
                Mono.just(ResponseEntity.<FraudResponse>badRequest().build()))
            .onErrorResume(Exception.class, ex ->
                Mono.just(ResponseEntity.<FraudResponse>internalServerError().build()));
    }

    /**
     * Derives the fraud score and approval decision from the 5 nearest neighbours.
     *
     * Valid fraud_score values: 0.0, 0.2, 0.4, 0.6, 0.8, 1.0
     * Approval threshold: fraudScore < 0.6f (strict less-than)
     */
    private FraudResponse score(int[] neighbors) {
        int fraudCount = 0;
        for (int idx : neighbors) {
            if (dataset.isFraud(idx)) fraudCount++;
        }
        float   fraudScore = fraudCount / 5.0f;
        boolean approved   = fraudScore < 0.6f;
        return new FraudResponse(approved, fraudScore);
    }
}
