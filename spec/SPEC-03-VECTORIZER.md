# SPEC-03 — Vectorizer: Transaction → float[14]

## 1. Purpose

Define the exact computation that transforms a `FraudRequest` DTO into a normalized `float[14]` vector ready for quantization and KNN search. This is the most safety-critical component: any deviation from the reference formulas produces incorrect fraud scores, directly harming `score_det`.

---

## 2. Class: `Vectorizer`

### Location
`com.rinha.fraud.domain.vectorization.Vectorizer`

### Responsibility
Stateless (except for injected config), deterministic conversion of a payment transaction into a 14-dimensional feature vector per the official `DETECTION_RULES.md` specification.

### Interface

```java
@Component
public class Vectorizer {

    private final NormalizationConfig norm;
    private final MccRiskTable        mccRisk;

    public Vectorizer(NormalizationConfig norm, MccRiskTable mccRisk);

    /**
     * Convert a fraud detection request into a 14-dimensional float vector.
     *
     * Preconditions:
     *   - request is non-null
     *   - request.transaction() is non-null
     *   - request.customer() is non-null
     *   - request.merchant() is non-null
     *   - request.terminal() is non-null
     *   - request.lastTransaction() may be null
     *
     * Postconditions:
     *   - returned array has exactly 14 elements
     *   - elements at index 0–4, 7–13 are in [0.0, 1.0]
     *   - elements at index 5–6 are in [0.0, 1.0] OR exactly -1.0f
     *   - no NaN, no ±Infinity in result
     *
     * @param request validated FraudRequest
     * @return float[14] feature vector
     */
    public float[] vectorize(FraudRequest request);
}
```

---

## 3. Dimension Definitions

The 14 dimensions must be computed **in index order** as follows:

### Index 0 — `amount`

```
value = clamp(transaction.amount / norm.maxAmount())
      = clamp(transaction.amount / 10000.0f)
```

### Index 1 — `installments`

```
value = clamp(transaction.installments / norm.maxInstallments())
      = clamp(transaction.installments / 12.0f)
```

### Index 2 — `amount_vs_avg`

```
value = clamp((transaction.amount / customer.avgAmount) / norm.amountVsAvgRatio())
      = clamp((transaction.amount / customer.avgAmount) / 10.0f)

Special case: if customer.avgAmount == 0.0f → value = 1.0f (clamp output of Infinity)
```

### Index 3 — `hour_of_day`

```
UTC hour = hour component of transaction.requestedAt parsed in UTC timezone
value    = utcHour / 23.0f

Examples:
  "2026-03-11T20:23:35Z" → utcHour=20 → 20/23 ≈ 0.8696
  "2026-03-11T00:00:00Z" → utcHour=0  → 0.0
  "2026-03-11T23:59:59Z" → utcHour=23 → 1.0
```

### Index 4 — `day_of_week`

```
day = day-of-week of transaction.requestedAt in UTC timezone
      using ISO convention: Monday=0, Tuesday=1, …, Sunday=6

value = day / 6.0f

Examples:
  Monday    → 0 / 6 = 0.0
  Wednesday → 2 / 6 ≈ 0.3333
  Sunday    → 6 / 6 = 1.0
```

**Critical:** Use Java's `DayOfWeek` enum. `DayOfWeek.MONDAY.getValue()` returns 1 (ISO 8601). Subtract 1 to get 0-based: `dayOfWeek.getValue() - 1`.

### Index 5 — `minutes_since_last_tx`

```
if request.lastTransaction() == null:
    value = -1.0f  ← SENTINEL, do not clamp

else:
    t1    = request.lastTransaction().timestamp()  (ISO 8601 string)
    t2    = request.transaction().requestedAt()    (ISO 8601 string)
    Δ     = Duration.between(Instant.parse(t1), Instant.parse(t2))
    mins  = Δ.toMinutes()                          (may be 0 if same minute)
    value = clamp(mins / norm.maxMinutes())
          = clamp(mins / 1440.0f)
```

**Edge case:** If `Δ` is negative (last_transaction.timestamp > requested_at), treat as 0 minutes: `Math.max(0, Δ.toMinutes())`.

### Index 6 — `km_from_last_tx`

```
if request.lastTransaction() == null:
    value = -1.0f  ← SENTINEL

else:
    value = clamp(request.lastTransaction().kmFromCurrent() / norm.maxKm())
          = clamp(kmFromCurrent / 1000.0f)
```

### Index 7 — `km_from_home`

```
value = clamp(request.terminal().kmFromHome() / norm.maxKm())
      = clamp(kmFromHome / 1000.0f)
```

### Index 8 — `tx_count_24h`

```
value = clamp(request.customer().txCount24h() / norm.maxTxCount24h())
      = clamp(txCount24h / 20.0f)
```

### Index 9 — `is_online`

```
value = request.terminal().isOnline() ? 1.0f : 0.0f
```

### Index 10 — `card_present`

```
value = request.terminal().cardPresent() ? 1.0f : 0.0f
```

### Index 11 — `unknown_merchant`

```
merchantId    = request.merchant().id()
knownMerchants = request.customer().knownMerchants()   // List<String>

value = knownMerchants.contains(merchantId) ? 0.0f : 1.0f
```

**Performance note:** `knownMerchants` is typically a small list (< 20 entries). Linear scan `List.contains()` is fine. Do not create a `HashSet` per request.

### Index 12 — `mcc_risk`

```
value = mccRisk.getRisk(request.merchant().mcc())
```

### Index 13 — `merchant_avg_amount`

```
value = clamp(request.merchant().avgAmount() / norm.maxMerchantAvgAmount())
      = clamp(merchant.avgAmount / 10000.0f)
```

---

## 4. `clamp` Function

```java
private static float clamp(float value) {
    return Math.max(0.0f, Math.min(1.0f, value));
}
```

Applied to all dimensions except 5 and 6 when sentinel. Handles:
- `NaN`: `Math.max(0.0f, NaN)` returns `NaN` — prevent this by guarding division by zero upstream
- `+Infinity`: clamped to 1.0f
- `-Infinity`: clamped to 0.0f (should not occur with valid input)
- Negative values from valid input: clamped to 0.0f

---

## 5. Full Implementation Skeleton

```java
@Component
public class Vectorizer {

    private final NormalizationConfig norm;
    private final MccRiskTable        mccRisk;

    public float[] vectorize(FraudRequest req) {
        float[] v = new float[14];

        TransactionDto  tx   = req.transaction();
        CustomerDto     cust = req.customer();
        MerchantDto     merch= req.merchant();
        TerminalDto     term = req.terminal();
        LastTransactionDto last = req.lastTransaction();

        // [0] amount
        v[0] = clamp(tx.amount() / norm.maxAmount());

        // [1] installments
        v[1] = clamp(tx.installments() / norm.maxInstallments());

        // [2] amount_vs_avg
        float avgAmt = cust.avgAmount();
        v[2] = avgAmt == 0.0f
            ? 1.0f
            : clamp((tx.amount() / avgAmt) / norm.amountVsAvgRatio());

        // [3] hour_of_day
        ZonedDateTime zdt = Instant.parse(tx.requestedAt()).atZone(ZoneOffset.UTC);
        v[3] = zdt.getHour() / 23.0f;

        // [4] day_of_week  (Mon=0, Sun=6)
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

        // [11] unknown_merchant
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
```

---

## 6. DTO Definitions

### `FraudRequest.java`

```java
public record FraudRequest(
    @JsonProperty("id")               String id,
    @JsonProperty("transaction")      TransactionDto transaction,
    @JsonProperty("customer")         CustomerDto customer,
    @JsonProperty("merchant")         MerchantDto merchant,
    @JsonProperty("terminal")         TerminalDto terminal,
    @JsonProperty("last_transaction") @Nullable LastTransactionDto lastTransaction
) {}
```

### `TransactionDto.java`

```java
public record TransactionDto(
    @JsonProperty("amount")       float amount,
    @JsonProperty("installments") int   installments,
    @JsonProperty("requested_at") String requestedAt    // ISO 8601 UTC string
) {}
```

### `CustomerDto.java`

```java
public record CustomerDto(
    @JsonProperty("avg_amount")      float avgAmount,
    @JsonProperty("tx_count_24h")    int   txCount24h,
    @JsonProperty("known_merchants") List<String> knownMerchants
) {}
```

### `MerchantDto.java`

```java
public record MerchantDto(
    @JsonProperty("id")         String id,
    @JsonProperty("mcc")        String mcc,
    @JsonProperty("avg_amount") float  avgAmount
) {}
```

### `TerminalDto.java`

```java
public record TerminalDto(
    @JsonProperty("is_online")    boolean isOnline,
    @JsonProperty("card_present") boolean cardPresent,
    @JsonProperty("km_from_home") float   kmFromHome
) {}
```

### `LastTransactionDto.java`

```java
public record LastTransactionDto(
    @JsonProperty("timestamp")       String timestamp,      // ISO 8601 UTC string
    @JsonProperty("km_from_current") float  kmFromCurrent
) {}
```

### `FraudResponse.java`

```java
public record FraudResponse(
    @JsonProperty("approved")    boolean approved,
    @JsonProperty("fraud_score") float   fraudScore
) {}
```

---

## 7. Timestamp Parsing Performance

`Instant.parse()` on a hot path allocates an `Instant` and parses a string. For ~500 req/s sustained, this is ~1000 parses/s — acceptable for Java string parsing (< 1 µs each).

Do **not** cache `ZonedDateTime` — the input varies per request.

Do **not** pre-compile a `DateTimeFormatter` in the method body — `Instant.parse()` uses the built-in ISO 8601 format internally without reflection.

---

## 8. Reference Test Cases

These are canonical vectors derived from the official examples. Tests must pass exactly:

### Case 1: Legitimate transaction (no last_transaction)

```
Input:
  transaction:  amount=41.12, installments=2, requested_at="2026-03-11T18:00:00Z"
  customer:     avg_amount=82.24, tx_count_24h=3, known_merchants=["MERC-001"]
  merchant:     id="MERC-001", mcc="5912", avg_amount=60.0
  terminal:     is_online=false, card_present=true, km_from_home=29.2
  last_transaction: null

Expected vector[14]:
  [0]  clamp(41.12  / 10000) = 0.004112
  [1]  clamp(2      / 12)    = 0.166667
  [2]  clamp((41.12/82.24)/10) = clamp(0.05) = 0.05
  [3]  18 / 23               = 0.782609
  [4]  (Tuesday=2-1=1) / 6  = 0.166667   ← 2026-03-11 is a Wednesday (3-1=2) / 6 = 0.333333
       Note: verify actual day-of-week for 2026-03-11 (it's a Wednesday)
       → (DayOfWeek.WEDNESDAY.getValue()-1) = 2  → 2/6 = 0.333333
  [5]  -1.0 (sentinel)
  [6]  -1.0 (sentinel)
  [7]  clamp(29.2 / 1000)    = 0.0292
  [8]  clamp(3  / 20)        = 0.15
  [9]  0.0 (not online)
  [10] 1.0 (card present)
  [11] 0.0 (MERC-001 is known)
  [12] mcc_risk["5912"]      = 0.20
  [13] clamp(60.0 / 10000)   = 0.006
```

### Case 2: High-risk transaction (no last_transaction)

```
Input:
  transaction:  amount=9505.97, installments=10, requested_at="2026-03-11T05:00:00Z"
  customer:     avg_amount=9505.97, tx_count_24h=20, known_merchants=["MERC-999"]
  merchant:     id="MERC-001", mcc="5944", avg_amount=55.0
  terminal:     is_online=false, card_present=true, km_from_home=952.27
  last_transaction: null

Expected vector[14]:
  [0]  clamp(9505.97 / 10000) = 0.950597
  [1]  clamp(10 / 12)         = 0.833333
  [2]  clamp((9505.97/9505.97)/10) = clamp(0.1) = 0.1
  [3]  5 / 23                 = 0.217391
  [4]  2 / 6                  = 0.333333  (Wednesday)
  [5]  -1.0
  [6]  -1.0
  [7]  clamp(952.27 / 1000)   = 0.95227
  [8]  clamp(20 / 20)         = 1.0
  [9]  0.0
  [10] 1.0
  [11] 1.0  (MERC-001 NOT in [MERC-999])
  [12] 0.45 (mcc 5944 = Jewelry)
  [13] clamp(55.0 / 10000)    = 0.0055
```

---

## 9. Testing Specification

### Unit: `VectorizerTest`

- **Test canonical cases** from Section 8 with tolerance `delta = 0.0001f`
- **Test sentinel dimensions:** assert `v[5] == -1.0f` and `v[6] == -1.0f` when `lastTransaction == null`
- **Test clamping:** `amount=99999` → `v[0] == 1.0f`
- **Test zero avgAmount:** `customer.avgAmount=0` → `v[2] == 1.0f`
- **Test day-of-week:** Use fixed known dates to verify Mon=0, Sun=6
- **Test unknown merchant:** merchant not in knownMerchants → `v[11] == 1.0f`
- **Test known merchant:** merchant in knownMerchants → `v[11] == 0.0f`
- **Test negative time delta:** last_transaction.timestamp > requested_at → `v[5] == 0.0f`
