package com.rinha.fraud;

import com.rinha.fraud.api.dto.CustomerDto;
import com.rinha.fraud.api.dto.FraudRequest;
import com.rinha.fraud.api.dto.FraudResponse;
import com.rinha.fraud.api.dto.MerchantDto;
import com.rinha.fraud.api.dto.TerminalDto;
import com.rinha.fraud.api.dto.TransactionDto;
import com.rinha.fraud.domain.search.IvfIndex;
import com.rinha.fraud.domain.search.QuantizedDataset;
import com.rinha.fraud.domain.search.VectorIndex;
import com.rinha.fraud.domain.vectorization.MccRiskTable;
import com.rinha.fraud.domain.vectorization.NormalizationConfig;
import com.rinha.fraud.domain.vectorization.Vectorizer;
import com.rinha.fraud.infra.dataset.DatasetLoader;
import com.rinha.fraud.infra.dataset.VectorQuantizer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full Spring Boot integration test using the 100-vector test fixture.
 * Verifies:
 *   - /ready returns 200 after context loads
 *   - POST /fraud-score returns 200 + valid FraudResponse
 *   - Response fields are semantically correct
 */
@SpringBootTest(
    classes = {FraudApplication.class, StartupTest.TestConfig.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
class StartupTest {

    @Autowired
    private WebTestClient webClient;

    // -----------------------------------------------------------------------
    // /ready
    // -----------------------------------------------------------------------

    @Test
    void readyReturns200AfterContextLoads() {
        webClient.get().uri("/ready")
            .exchange()
            .expectStatus().isOk();
    }

    // -----------------------------------------------------------------------
    // POST /fraud-score — canonical request
    // -----------------------------------------------------------------------

    @Test
    void fraudScoreReturns200WithValidBody() {
        FraudRequest req = new FraudRequest(
            "startup-001",
            new TransactionDto(100f, 1, "2026-03-11T12:00:00Z"),
            new CustomerDto(100f, 3, List.of("MERC-001")),
            new MerchantDto("MERC-001", "5411", 100f),
            new TerminalDto(false, true, 5f),
            null
        );

        FraudResponse resp = webClient.post().uri("/fraud-score")
            .bodyValue(req)
            .exchange()
            .expectStatus().isOk()
            .expectBody(FraudResponse.class)
            .returnResult()
            .getResponseBody();

        assertNotNull(resp);
        // fraud_score must be one of: 0.0, 0.2, 0.4, 0.6, 0.8, 1.0
        float[] valid = {0.0f, 0.2f, 0.4f, 0.6f, 0.8f, 1.0f};
        boolean ok = false;
        for (float v : valid) if (Math.abs(resp.fraudScore() - v) < 1e-6f) { ok = true; break; }
        assertTrue(ok, "fraud_score=%f is not a valid discrete value".formatted(resp.fraudScore()));

        // approved ↔ fraudScore < 0.6
        assertEquals(resp.fraudScore() < 0.6f, resp.approved());
    }

    @Test
    void fraudScoreReturns400OnMalformedJson() {
        webClient.post().uri("/fraud-score")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .bodyValue("{bad json}")
            .exchange()
            .expectStatus().isBadRequest();
    }

    // -----------------------------------------------------------------------
    // Override beans to use the fast 100-vector fixture instead of 3M dataset
    // -----------------------------------------------------------------------

    @TestConfiguration
    static class TestConfig {

        @Bean
        @Primary
        public QuantizedDataset testDataset(DatasetLoader loader) {
            return loader.load("test-references.json");
        }

        @Bean
        @Primary
        public VectorIndex testIvfIndex(QuantizedDataset dataset) {
            IvfIndex index = new IvfIndex(10, 5, 100, 5);
            index.build(dataset);
            return index;
        }

        @Bean
        @Primary
        public Vectorizer testVectorizer(NormalizationConfig norm, MccRiskTable mcc) {
            return new Vectorizer(norm, mcc);
        }
    }
}
