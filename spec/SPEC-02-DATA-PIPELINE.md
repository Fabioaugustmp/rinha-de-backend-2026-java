# SPEC-02 — Data Pipeline: Loading & Quantization

## 1. Purpose

Define how the application loads `references.json.gz`, quantizes each vector to int8, encodes labels, and produces the `QuantizedDataset` and `IvfIndex` ready for query. This entire pipeline runs **once at startup** before the `/ready` endpoint returns 200.

---

## 2. Input Files

All three files are bundled inside the Docker image under `/app/resources/`:

| File | Format | Size | Content |
|---|---|---|---|
| `references.json.gz` | gzipped JSON array | ~16 MB compressed / ~284 MB uncompressed | `[{"vector":[f,…,f],"label":"fraud"\|"legit"}, …]` |
| `mcc_risk.json` | JSON object | 175 bytes | MCC string → float risk score |
| `normalization.json` | JSON object | 193 bytes | Named float constants |

The dataset files do **not change during tests**. They may be preprocessed at build time or at startup. This spec uses **startup-time** loading (simpler, no multi-stage artifact complexity).

---

## 3. Class: `DatasetLoader`

### Location
`com.rinha.fraud.infra.dataset.DatasetLoader`

### Responsibility
Read `references.json.gz` and produce a `QuantizedDataset`.

### Interface

```java
@Component
public class DatasetLoader {

    /**
     * Loads and quantizes the full reference dataset.
     * Blocking call; must complete before readiness gate opens.
     *
     * @param resourcePath classpath path to references.json.gz
     * @return fully populated QuantizedDataset
     * @throws DatasetLoadException if file is missing, corrupt, or wrong size
     */
    public QuantizedDataset load(String resourcePath);
}
```

### Loading Strategy: Streaming Jackson Parser

Do **not** deserialize into a `List<ReferenceEntry>` — that would create 3 million Java objects (~600 MB peak). Use Jackson's `JsonParser` in streaming mode:

```java
public QuantizedDataset load(String resourcePath) {
    byte[] vectors = new byte[N * DIMS];
    byte[] labels  = new byte[N];
    int idx = 0;

    try (InputStream gz = openGzip(resourcePath);
         JsonParser p  = objectMapper.getFactory().createParser(gz)) {

        p.nextToken();  // START_ARRAY
        while (p.nextToken() != JsonToken.END_ARRAY) {
            // p is at START_OBJECT
            float[] vec   = parseVector(p);   // reads "vector" array
            String  label = parseLabel(p);    // reads "label" string
            p.nextToken();  // END_OBJECT

            // quantize and store
            int base = idx * DIMS;
            for (int d = 0; d < DIMS; d++) {
                vectors[base + d] = VectorQuantizer.quantize(vec[d]);
            }
            labels[idx] = "fraud".equals(label) ? FRAUD : LEGIT;
            idx++;
        }
    }
    return new QuantizedDataset(vectors, labels, idx);
}
```

### Performance Requirements

| Metric | Target |
|---|---|
| Peak heap during load | < 50 MB above steady state |
| Wall-clock time | < 30 seconds on 0.45 CPU |
| GC pressure | No major GC during startup (pre-size heap) |

### Reuse of float[] buffer

Allocate a **single** `float[14]` scratch buffer before the loop. Each iteration overwrites it. This avoids 3M small allocations:

```java
float[] scratchVec = new float[DIMS];   // reused each iteration
// inside loop: populate scratchVec from JSON parser, then quantize in-place
```

---

## 4. Class: `VectorQuantizer`

### Location
`com.rinha.fraud.infra.dataset.VectorQuantizer`

### Responsibility
Stateless utility for float32 ↔ int8 conversion per SPEC-01 encoding scheme.

### Interface

```java
public final class VectorQuantizer {

    public static final byte  SENTINEL_BYTE = Byte.MIN_VALUE;   // -128
    public static final float SCALE         = 127.0f;
    public static final float SCALE_INV     = 1.0f / 127.0f;

    /** Encode float in {-1.0} ∪ [0.0, 1.0] to int8. */
    public static byte quantize(float value);

    /** Decode int8 to float in {-1.0} ∪ [0.0, 1.0]. */
    public static float dequantize(byte value);

    /**
     * Quantize a full float[14] query vector in-place into a new byte[14].
     * Caller provides the query vector already computed by Vectorizer.
     */
    public static byte[] quantizeVector(float[] floatVec);
}
```

### Implementation

```java
public static byte quantize(float value) {
    if (value == -1.0f) return SENTINEL_BYTE;
    // clamp defensively: float arithmetic may produce values slightly outside [0,1]
    float clamped = Math.max(0.0f, Math.min(1.0f, value));
    return (byte) Math.round(clamped * SCALE);
}

public static float dequantize(byte value) {
    if (value == SENTINEL_BYTE) return -1.0f;
    return (value & 0xFF) * SCALE_INV;
}

public static byte[] quantizeVector(float[] floatVec) {
    byte[] result = new byte[floatVec.length];
    for (int i = 0; i < floatVec.length; i++) {
        result[i] = quantize(floatVec[i]);
    }
    return result;
}
```

### Correctness Constraints

- `quantize(0.0f)` must return `0`
- `quantize(1.0f)` must return `127`
- `quantize(-1.0f)` must return `-128`
- `quantize(0.5f)` must return `64` (Math.round(63.5) = 64)
- For any `f` in [0.0, 1.0]: `Math.abs(dequantize(quantize(f)) - f) <= 0.00394`
- `quantize` must never return `-128` for any non-sentinel input

---

## 5. Class: `QuantizedDataset`

### Location
`com.rinha.fraud.domain.search.QuantizedDataset`

### Responsibility
Immutable value holder for the quantized vectors and labels. Acts as the single source of truth for all KNN queries.

### Interface

```java
public final class QuantizedDataset {

    public static final int DIMS = 14;

    private final byte[] vectors;   // [N * DIMS]; layout: vectors[i*DIMS .. i*DIMS+DIMS-1]
    private final byte[] labels;    // [N]; LEGIT=0, FRAUD=1
    private final int    size;      // actual N (should be 3_000_000)

    public QuantizedDataset(byte[] vectors, byte[] labels, int size);

    /** Raw access for index builder — do not use in hot query path. */
    public byte[] rawVectors();
    public byte[] rawLabels();

    /** Vector for entry i: returns view slice [i*DIMS, i*DIMS+DIMS). */
    public int vectorOffset(int i);   // returns i * DIMS

    public int size();
    public boolean isFraud(int i);    // labels[i] == FRAUD
}
```

### Thread Safety

`QuantizedDataset` is **read-only after construction**. Multiple threads may call any method concurrently without synchronization.

---

## 6. Class: `NormalizationConfig`

### Location
`com.rinha.fraud.domain.vectorization.NormalizationConfig`

### Responsibility
Typed holder for `normalization.json` constants. Loaded once at startup via Spring's `@ConfigurationProperties` or manual Jackson read.

### Interface

```java
public record NormalizationConfig(
    float maxAmount,             // 10000
    float maxInstallments,       // 12
    float amountVsAvgRatio,      // 10
    float maxMinutes,            // 1440
    float maxKm,                 // 1000
    float maxTxCount24h,         // 20
    float maxMerchantAvgAmount   // 10000
) {
    /** Load from classpath resource. */
    public static NormalizationConfig fromClasspath(String path);
}
```

### JSON field mapping

| JSON key | Java field |
|---|---|
| `max_amount` | `maxAmount` |
| `max_installments` | `maxInstallments` |
| `amount_vs_avg_ratio` | `amountVsAvgRatio` |
| `max_minutes` | `maxMinutes` |
| `max_km` | `maxKm` |
| `max_tx_count_24h` | `maxTxCount24h` |
| `max_merchant_avg_amount` | `maxMerchantAvgAmount` |

---

## 7. Class: `MccRiskTable`

### Location
`com.rinha.fraud.domain.vectorization.MccRiskTable`

### Responsibility
Map MCC string codes to float risk scores. Provide a default of `0.5` for unknown MCCs.

### Interface

```java
public final class MccRiskTable {

    public static final float DEFAULT_RISK = 0.5f;

    /** Build from classpath resource mcc_risk.json. */
    public static MccRiskTable fromClasspath(String path);

    /** Returns risk score for given MCC, or DEFAULT_RISK if not found. */
    public float getRisk(String mcc);
}
```

### Implementation Detail

Store as a `HashMap<String, Float>` initialized at construction. The table has exactly 10 entries; `HashMap` with initial capacity 16 (no resize ever) is sufficient.

```
Known MCC → risk:
  "5411" → 0.15  (Supermarkets)
  "5812" → 0.30  (Restaurants)
  "5912" → 0.20  (Drug stores)
  "5944" → 0.45  (Jewelry)
  "7801" → 0.80  (Rental car)
  "7802" → 0.75  (Hotel)
  "7995" → 0.85  (Gambling)
  "4511" → 0.35  (Airlines)
  "5311" → 0.25  (Department stores)
  "5999" → 0.50  (General merchandise)
```

---

## 8. Pipeline Execution Order

```
Application startup
│
├── 1. Load normalization.json        →  NormalizationConfig (in-memory record)
├── 2. Load mcc_risk.json             →  MccRiskTable (in-memory HashMap)
├── 3. Open references.json.gz        →  GZIPInputStream
├── 4. Stream-parse JSON              →  streaming Jackson parser
├── 5. Quantize each float[14]        →  VectorQuantizer.quantize()
├── 6. Store in flat byte[]           →  QuantizedDataset.vectors / .labels
├── 7. Build IVF index                →  IvfIndex (see SPEC-04)
├── 8. Signal readiness               →  ReadinessGate.markReady()
│
└── /ready returns HTTP 200           ← competition test starts
```

---

## 9. Error Handling

| Error Condition | Behavior |
|---|---|
| File not found | Throw `DatasetLoadException` (extends `RuntimeException`); Spring Boot exits |
| Corrupt gzip | IOException propagates → Spring Boot exits with non-zero code |
| Wrong vector dimension | Throw `DatasetLoadException("Expected 14 dimensions, got N at index I")` |
| Unknown label string | Throw `DatasetLoadException("Unknown label: X at index I")` |
| N ≠ 3,000,000 | Log warning but continue (do not fail; dataset may vary in tests) |

**Never** start serving traffic (return 200 from `/ready`) with a partially-loaded dataset.

---

## 10. Testing Specification

### Unit: `VectorQuantizerTest`
- `quantize(0.0f) == 0`
- `quantize(1.0f) == 127`
- `quantize(-1.0f) == -128`
- `quantize(0.5f) == 64`
- For 1000 random `f ∈ [0,1]`: `|dequantize(quantize(f)) - f| <= 0.004`
- `quantize` never returns `-128` for `f ∈ [0.0, 1.0]`

### Integration: `DatasetLoaderTest`
- Load a test fixture of 100 vectors (not the full 3M dataset)
- Verify `QuantizedDataset.size() == 100`
- Verify first vector matches expected quantization
- Verify fraud/legit label encoding
- Verify that loading does not allocate more than 60 MB additional heap (use `-verbose:gc` or JMX)
