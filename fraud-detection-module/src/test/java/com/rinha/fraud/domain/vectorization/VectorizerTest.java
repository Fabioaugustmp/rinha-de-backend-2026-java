package com.rinha.fraud.domain.vectorization;

import com.rinha.fraud.api.dto.CustomerDto;
import com.rinha.fraud.api.dto.FraudRequest;
import com.rinha.fraud.api.dto.LastTransactionDto;
import com.rinha.fraud.api.dto.MerchantDto;
import com.rinha.fraud.api.dto.TerminalDto;
import com.rinha.fraud.api.dto.TransactionDto;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VectorizerTest {

    private static final float DELTA = 0.0001f;

    private static Vectorizer vectorizer;

    @BeforeAll
    static void setUp() {
        NormalizationConfig norm = NormalizationConfig.fromClasspath("normalization.json");
        MccRiskTable mcc        = MccRiskTable.fromClasspath("mcc_risk.json");
        vectorizer = new Vectorizer(norm, mcc);
    }

    // -----------------------------------------------------------------------
    // Case 1: Legitimate transaction, no last_transaction (SPEC-03 Section 8)
    // -----------------------------------------------------------------------

    @Test
    void canonicalCase1_legitimateTransaction() {
        FraudRequest req = new FraudRequest(
            "test-001",
            new TransactionDto(41.12f, 2, "2026-03-11T18:00:00Z"),
            new CustomerDto(82.24f, 3, List.of("MERC-001")),
            new MerchantDto("MERC-001", "5912", 60.0f),
            new TerminalDto(false, true, 29.2f),
            null
        );

        float[] v = vectorizer.vectorize(req);

        assertEquals(14, v.length);
        assertEquals(0.004112f,  v[0],  DELTA);   // amount
        assertEquals(0.166667f,  v[1],  DELTA);   // installments
        assertEquals(0.05f,      v[2],  DELTA);   // amount_vs_avg
        assertEquals(0.782609f,  v[3],  DELTA);   // hour=18 / 23
        assertEquals(0.333333f,  v[4],  DELTA);   // Wednesday: (3-1)/6
        assertEquals(-1.0f,      v[5],  0.0f);    // sentinel
        assertEquals(-1.0f,      v[6],  0.0f);    // sentinel
        assertEquals(0.0292f,    v[7],  DELTA);   // km_from_home
        assertEquals(0.15f,      v[8],  DELTA);   // tx_count_24h: 3/20
        assertEquals(0.0f,       v[9],  0.0f);    // not online
        assertEquals(1.0f,       v[10], 0.0f);    // card present
        assertEquals(0.0f,       v[11], 0.0f);    // known merchant
        assertEquals(0.20f,      v[12], DELTA);   // mcc 5912
        assertEquals(0.006f,     v[13], DELTA);   // merchant avg: 60/10000
    }

    // -----------------------------------------------------------------------
    // Case 2: High-risk transaction, no last_transaction (SPEC-03 Section 8)
    // -----------------------------------------------------------------------

    @Test
    void canonicalCase2_highRiskTransaction() {
        FraudRequest req = new FraudRequest(
            "test-002",
            new TransactionDto(9505.97f, 10, "2026-03-11T05:00:00Z"),
            new CustomerDto(9505.97f, 20, List.of("MERC-999")),
            new MerchantDto("MERC-001", "5944", 55.0f),
            new TerminalDto(false, true, 952.27f),
            null
        );

        float[] v = vectorizer.vectorize(req);

        assertEquals(0.950597f, v[0],  DELTA);
        assertEquals(0.833333f, v[1],  DELTA);
        assertEquals(0.1f,      v[2],  DELTA);
        assertEquals(0.217391f, v[3],  DELTA);   // hour=5 / 23
        assertEquals(0.333333f, v[4],  DELTA);   // Wednesday
        assertEquals(-1.0f,     v[5],  0.0f);
        assertEquals(-1.0f,     v[6],  0.0f);
        assertEquals(0.95227f,  v[7],  DELTA);
        assertEquals(1.0f,      v[8],  0.0f);    // 20/20 clamped to 1
        assertEquals(0.0f,      v[9],  0.0f);
        assertEquals(1.0f,      v[10], 0.0f);
        assertEquals(1.0f,      v[11], 0.0f);    // MERC-001 NOT in [MERC-999]
        assertEquals(0.45f,     v[12], DELTA);   // mcc 5944 Jewelry
        assertEquals(0.0055f,   v[13], DELTA);
    }

    // -----------------------------------------------------------------------
    // Sentinel dimensions
    // -----------------------------------------------------------------------

    @Test
    void sentinelDimensionsExactlyMinusOneWhenNoLastTransaction() {
        FraudRequest req = minimalRequest(null);
        float[] v = vectorizer.vectorize(req);
        assertEquals(-1.0f, v[5], 0.0f);
        assertEquals(-1.0f, v[6], 0.0f);
    }

    @Test
    void lastTransactionPresent_sentinelNotUsed() {
        LastTransactionDto last = new LastTransactionDto("2026-03-11T17:30:00Z", 5.0f);
        FraudRequest req = new FraudRequest(
            "t",
            new TransactionDto(100f, 1, "2026-03-11T18:00:00Z"),
            new CustomerDto(100f, 1, List.of()),
            new MerchantDto("MERC-X", "5411", 100f),
            new TerminalDto(false, true, 0f),
            last
        );
        float[] v = vectorizer.vectorize(req);
        // 30 minutes elapsed, clamped by 1440
        assertEquals(30f / 1440f, v[5], DELTA);
        assertEquals(5.0f / 1000f, v[6], DELTA);
    }

    // -----------------------------------------------------------------------
    // Clamping
    // -----------------------------------------------------------------------

    @Test
    void clampingAmountAboveMaxProducesOne() {
        FraudRequest req = new FraudRequest(
            "t",
            new TransactionDto(99999f, 1, "2026-03-11T12:00:00Z"),
            new CustomerDto(100f, 1, List.of()),
            new MerchantDto("MERC-X", "5411", 100f),
            new TerminalDto(false, true, 0f),
            null
        );
        assertEquals(1.0f, vectorizer.vectorize(req)[0], 0.0f);
    }

    @Test
    void zeroAvgAmountProducesOneInAmountVsAvg() {
        FraudRequest req = new FraudRequest(
            "t",
            new TransactionDto(100f, 1, "2026-03-11T12:00:00Z"),
            new CustomerDto(0f, 1, List.of()),
            new MerchantDto("MERC-X", "5411", 100f),
            new TerminalDto(false, true, 0f),
            null
        );
        assertEquals(1.0f, vectorizer.vectorize(req)[2], 0.0f);
    }

    // -----------------------------------------------------------------------
    // Day-of-week
    // -----------------------------------------------------------------------

    @Test
    void mondayProducesZeroDayOfWeek() {
        // 2026-03-09 is a Monday
        FraudRequest req = minimalRequestAt("2026-03-09T12:00:00Z");
        assertEquals(0.0f, vectorizer.vectorize(req)[4], 0.0f);
    }

    @Test
    void sundayProducesOneDayOfWeek() {
        // 2026-03-15 is a Sunday
        FraudRequest req = minimalRequestAt("2026-03-15T12:00:00Z");
        assertEquals(1.0f, vectorizer.vectorize(req)[4], 0.0f);
    }

    // -----------------------------------------------------------------------
    // Known vs unknown merchant
    // -----------------------------------------------------------------------

    @Test
    void knownMerchantProducesZeroInUnknownMerchantDim() {
        FraudRequest req = new FraudRequest(
            "t",
            new TransactionDto(10f, 1, "2026-03-11T12:00:00Z"),
            new CustomerDto(10f, 1, List.of("MERC-A", "MERC-B")),
            new MerchantDto("MERC-A", "5411", 10f),
            new TerminalDto(false, false, 0f),
            null
        );
        assertEquals(0.0f, vectorizer.vectorize(req)[11], 0.0f);
    }

    @Test
    void unknownMerchantProducesOneInUnknownMerchantDim() {
        FraudRequest req = new FraudRequest(
            "t",
            new TransactionDto(10f, 1, "2026-03-11T12:00:00Z"),
            new CustomerDto(10f, 1, List.of("MERC-A")),
            new MerchantDto("MERC-Z", "5411", 10f),
            new TerminalDto(false, false, 0f),
            null
        );
        assertEquals(1.0f, vectorizer.vectorize(req)[11], 0.0f);
    }

    // -----------------------------------------------------------------------
    // Negative time delta
    // -----------------------------------------------------------------------

    @Test
    void negativeDeltaTimeTreatedAsZeroMinutes() {
        // last_transaction is AFTER requested_at → negative delta → clamp to 0
        LastTransactionDto last = new LastTransactionDto("2026-03-11T19:00:00Z", 1.0f);
        FraudRequest req = new FraudRequest(
            "t",
            new TransactionDto(10f, 1, "2026-03-11T18:00:00Z"),
            new CustomerDto(10f, 1, List.of()),
            new MerchantDto("MERC-X", "5411", 10f),
            new TerminalDto(false, false, 0f),
            last
        );
        assertEquals(0.0f, vectorizer.vectorize(req)[5], 0.0f);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static FraudRequest minimalRequest(LastTransactionDto last) {
        return minimalRequestAt("2026-03-11T12:00:00Z", last);
    }

    private static FraudRequest minimalRequestAt(String requestedAt) {
        return minimalRequestAt(requestedAt, null);
    }

    private static FraudRequest minimalRequestAt(String requestedAt, LastTransactionDto last) {
        return new FraudRequest(
            "t",
            new TransactionDto(10f, 1, requestedAt),
            new CustomerDto(10f, 1, List.of()),
            new MerchantDto("MERC-X", "5411", 10f),
            new TerminalDto(false, false, 0f),
            last
        );
    }
}
