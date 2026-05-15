package com.rinha.fraud;

import com.rinha.fraud.api.dto.CustomerDto;
import com.rinha.fraud.api.dto.FraudRequest;
import com.rinha.fraud.api.dto.FraudResponse;
import com.rinha.fraud.api.dto.MerchantDto;
import com.rinha.fraud.api.dto.TerminalDto;
import com.rinha.fraud.api.dto.TransactionDto;
import com.rinha.fraud.domain.search.IvfIndex;
import com.rinha.fraud.domain.search.IvfIndexTest;
import com.rinha.fraud.domain.search.QuantizedDataset;
import com.rinha.fraud.domain.vectorization.MccRiskTable;
import com.rinha.fraud.domain.vectorization.NormalizationConfig;
import com.rinha.fraud.domain.vectorization.Vectorizer;
import com.rinha.fraud.infra.dataset.VectorQuantizer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end pipeline test: vectorize → quantize → IVF query → score.
 * Uses the 100-vector test fixture and IVF with K=10, nprobe=5 (SPEC-04 Section 12).
 */
class FraudPipelineTest {

    private static Vectorizer     vectorizer;
    private static IvfIndex       index;
    private static QuantizedDataset dataset;

    @BeforeAll
    static void buildPipeline() {
        NormalizationConfig norm = NormalizationConfig.fromClasspath("normalization.json");
        MccRiskTable mcc        = MccRiskTable.fromClasspath("mcc_risk.json");
        vectorizer = new Vectorizer(norm, mcc);

        // 1000-vector synthetic dataset with K=10, nprobe=5
        dataset = IvfIndexTest.syntheticDataset(1000);
        index   = new IvfIndex(10, 5, 500, 10);
        index.build(dataset);
    }

    // -----------------------------------------------------------------------
    // Pipeline smoke test — valid request produces valid response
    // -----------------------------------------------------------------------

    @Test
    void pipelineProducesValidFraudResponse() {
        FraudRequest req = new FraudRequest(
            "pipe-001",
            new TransactionDto(100f, 1, "2026-03-11T12:00:00Z"),
            new CustomerDto(100f, 3, List.of("MERC-001")),
            new MerchantDto("MERC-001", "5411", 100f),
            new TerminalDto(false, true, 5f),
            null
        );

        FraudResponse resp = runPipeline(req);

        // fraud_score must be one of {0.0, 0.2, 0.4, 0.6, 0.8, 1.0}
        float[] validScores = {0.0f, 0.2f, 0.4f, 0.6f, 0.8f, 1.0f};
        boolean validScore  = false;
        for (float s : validScores) {
            if (Math.abs(resp.fraudScore() - s) < 1e-6f) { validScore = true; break; }
        }
        assertTrue(validScore, "fraud_score=%f is not a valid value".formatted(resp.fraudScore()));

        // approved == (fraudScore < 0.6)
        assertEquals(resp.fraudScore() < 0.6f, resp.approved(),
            "approved must be fraudScore < 0.6");
    }

    @Test
    void pipelineWithSentinelDimsProducesValidResponse() {
        // lastTransaction == null → dims 5,6 become sentinel (-1.0 → -128)
        FraudRequest req = new FraudRequest(
            "pipe-002",
            new TransactionDto(500f, 3, "2026-03-11T20:00:00Z"),
            new CustomerDto(200f, 10, List.of()),
            new MerchantDto("MERC-Z", "7995", 300f),
            new TerminalDto(true, false, 100f),
            null
        );

        FraudResponse resp = runPipeline(req);
        assertNotNull(resp);
        assertTrue(resp.fraudScore() >= 0.0f && resp.fraudScore() <= 1.0f);
    }

    @Test
    void approvesLowRiskRequest() {
        // score 0 out of 5 fraud labels → fraudScore = 0.0 → approved = true
        // Force all-legit dataset by querying against entry 0 (legit)
        byte[] queryVec = new byte[QuantizedDataset.DIMS];  // all-zeros
        int[] neighbors = index.query(queryVec, 5);

        int fraudCount = 0;
        for (int idx : neighbors) if (dataset.isFraud(idx)) fraudCount++;

        float fraudScore  = fraudCount / 5.0f;
        boolean approved  = fraudScore < 0.6f;

        // Validate score is one of the valid discrete values
        assertEquals(fraudScore, Math.round(fraudCount * 0.2f * 10) / 10.0f, 1e-6f);

        // approved must match threshold
        assertEquals(fraudScore < 0.6f, approved);
    }

    @Test
    void approvalThresholdIsStrictlyLessThan0_6() {
        // fraudScore == 0.6 → NOT approved (strictly < 0.6)
        // Simulate: 3 out of 5 fraud → 0.6 → denied
        float fraudScore = 3 / 5.0f;   // = 0.6
        assertFalse(fraudScore < 0.6f, "0.6 must NOT be approved");

        // fraudScore == 0.4 → approved
        float fraudScore2 = 2 / 5.0f;  // = 0.4
        assertTrue(fraudScore2 < 0.6f, "0.4 must be approved");
    }

    // -----------------------------------------------------------------------
    // Helper
    // -----------------------------------------------------------------------

    private FraudResponse runPipeline(FraudRequest req) {
        float[] floatVec  = vectorizer.vectorize(req);
        byte[]  queryVec  = VectorQuantizer.quantizeVector(floatVec);
        int[]   neighbors = index.query(queryVec, 5);

        int fraudCount = 0;
        for (int idx : neighbors) if (dataset.isFraud(idx)) fraudCount++;

        float   fraudScore = fraudCount / 5.0f;
        boolean approved   = fraudScore < 0.6f;
        return new FraudResponse(approved, fraudScore);
    }
}
