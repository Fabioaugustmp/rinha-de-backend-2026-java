package com.rinha.fraud.domain.vectorization;

import com.rinha.fraud.api.dto.CustomerDto;
import com.rinha.fraud.api.dto.FraudRequest;
import com.rinha.fraud.api.dto.LastTransactionDto;
import com.rinha.fraud.api.dto.MerchantDto;
import com.rinha.fraud.api.dto.TerminalDto;
import com.rinha.fraud.api.dto.TransactionDto;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * Stateless (except for injected config) converter:
 *   FraudRequest → float[14] normalized feature vector.
 *
 * Dimension index reference (SPEC-03):
 *   [0]  amount
 *   [1]  installments
 *   [2]  amount_vs_avg
 *   [3]  hour_of_day
 *   [4]  day_of_week (Mon=0, Sun=6)
 *   [5]  minutes_since_last_tx  (sentinel -1.0 when no lastTransaction)
 *   [6]  km_from_last_tx        (sentinel -1.0 when no lastTransaction)
 *   [7]  km_from_home
 *   [8]  tx_count_24h
 *   [9]  is_online
 *   [10] card_present
 *   [11] unknown_merchant
 *   [12] mcc_risk
 *   [13] merchant_avg_amount
 */
@Component
public class Vectorizer {

    private final NormalizationConfig norm;
    private final MccRiskTable        mccRisk;

    public Vectorizer(NormalizationConfig norm, MccRiskTable mccRisk) {
        this.norm    = norm;
        this.mccRisk = mccRisk;
    }

    /**
     * Convert a fraud detection request into a 14-dimensional float vector.
     *
     * Postconditions:
     *  - result.length == 14
     *  - result[0..4], result[7..13] ∈ [0.0, 1.0]
     *  - result[5], result[6] ∈ [0.0, 1.0] OR == -1.0f (sentinel)
     *  - no NaN, no ±Infinity in result
     *
     * @param request validated FraudRequest (non-null, all required sub-objects non-null)
     * @return float[14] feature vector
     */
    public float[] vectorize(FraudRequest request) {
        float[] v = new float[14];

        TransactionDto     tx   = request.transaction();
        CustomerDto        cust = request.customer();
        MerchantDto        merch = request.merchant();
        TerminalDto        term  = request.terminal();
        LastTransactionDto last  = request.lastTransaction();

        // [0] amount: clamp(amount / maxAmount)
        v[0] = clamp(tx.amount() / norm.maxAmount());

        // [1] installments: clamp(installments / maxInstallments)
        v[1] = clamp(tx.installments() / norm.maxInstallments());

        // [2] amount_vs_avg: clamp((amount / avgAmount) / amountVsAvgRatio)
        //     Special case: avgAmount == 0 → 1.0f
        float avgAmt = cust.avgAmount();
        v[2] = (avgAmt == 0.0f)
            ? 1.0f
            : clamp((tx.amount() / avgAmt) / norm.amountVsAvgRatio());

        // [3] hour_of_day: UTC hour / 23
        ZonedDateTime zdt = Instant.parse(tx.requestedAt()).atZone(ZoneOffset.UTC);
        v[3] = zdt.getHour() / 23.0f;

        // [4] day_of_week: Mon=0 … Sun=6  (ISO: Mon=1…Sun=7, subtract 1)
        v[4] = (zdt.getDayOfWeek().getValue() - 1) / 6.0f;

        // [5] minutes_since_last_tx
        if (last == null) {
            v[5] = -1.0f;
        } else {
            long mins = Math.max(0L, Duration.between(
                Instant.parse(last.timestamp()),
                Instant.parse(tx.requestedAt())
            ).toMinutes());
            v[5] = clamp(mins / norm.maxMinutes());
        }

        // [6] km_from_last_tx
        v[6] = (last == null) ? -1.0f : clamp(last.kmFromCurrent() / norm.maxKm());

        // [7] km_from_home
        v[7] = clamp(term.kmFromHome() / norm.maxKm());

        // [8] tx_count_24h
        v[8] = clamp(cust.txCount24h() / norm.maxTxCount24h());

        // [9] is_online
        v[9] = term.isOnline() ? 1.0f : 0.0f;

        // [10] card_present
        v[10] = term.cardPresent() ? 1.0f : 0.0f;

        // [11] unknown_merchant: 0.0 if known, 1.0 if unknown
        v[11] = cust.knownMerchants().contains(merch.id()) ? 0.0f : 1.0f;

        // [12] mcc_risk
        v[12] = mccRisk.getRisk(merch.mcc());

        // [13] merchant_avg_amount
        v[13] = clamp(merch.avgAmount() / norm.maxMerchantAvgAmount());

        return v;
    }

    private static float clamp(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }
}
