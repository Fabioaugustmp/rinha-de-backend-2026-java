# SPEC-01 — Memory Budget & Quantization Design

## 1. Purpose

Define the exact memory layout for the 3-million-vector reference dataset, the int8 quantization scheme, sentinel value encoding, and the arithmetic required to convert between float32 and int8 representations without loss of correctness.

---

## 2. Raw Dataset Size Analysis

```
Dataset: 3,000,000 vectors × 14 dimensions

float32 layout:  3_000_000 × 14 × 4 bytes = 168,000,000 bytes (160.3 MB)  ← exceeds per-instance budget
float16 layout:  3_000_000 × 14 × 2 bytes =  84,000,000 bytes ( 80.1 MB)  ← marginal
int8   layout:   3_000_000 × 14 × 1 byte  =  42,000,000 bytes ( 40.0 MB)  ← selected
labels layout:   3_000_000 × 1  × 1 byte  =   3,000,000 bytes (  2.9 MB)
```

**Decision: int8 scalar quantization.**

---

## 3. Value Domain Analysis

Before defining the encoding, map every dimension's valid range:

| Dim | Name | Valid Range | Sentinel |
|---|---|---|---|
| 0 | amount | [0.0, 1.0] | none |
| 1 | installments | [0.0, 1.0] | none |
| 2 | amount_vs_avg | [0.0, 1.0] | none |
| 3 | hour_of_day | [0.0, 1.0] | none |
| 4 | day_of_week | [0.0, 1.0] | none |
| 5 | minutes_since_last_tx | [0.0, 1.0] | **-1.0** (null last_tx) |
| 6 | km_from_last_tx | [0.0, 1.0] | **-1.0** (null last_tx) |
| 7 | km_from_home | [0.0, 1.0] | none |
| 8 | tx_count_24h | [0.0, 1.0] | none |
| 9 | is_online | {0.0, 1.0} | none |
| 10 | card_present | {0.0, 1.0} | none |
| 11 | unknown_merchant | {0.0, 1.0} | none |
| 12 | mcc_risk | [0.0, 1.0] | none |
| 13 | merchant_avg_amount | [0.0, 1.0] | none |

Only dimensions 5 and 6 can hold the sentinel value `-1.0`.

---

## 4. int8 Encoding Scheme

```
Encoding map (Java signed byte):

  float  -1.0  →  byte  -128  (Byte.MIN_VALUE)  — SENTINEL only
  float   0.0  →  byte     0
  float   0.5  →  byte    64  (rounded)
  float   1.0  →  byte   127  (Byte.MAX_VALUE)

Constants:
  SENTINEL_BYTE = (byte) -128
  SCALE         = 127.0f            // multiply float to get byte
  SCALE_INV     = 1.0f / 127.0f    // multiply byte to recover float

Encode:
  byte quantize(float f) {
      if (f == -1.0f) return SENTINEL_BYTE;
      return (byte) Math.round(f * SCALE);       // result in [-127, 127] ⊂ valid byte
  }

Decode:
  float dequantize(byte b) {
      if (b == SENTINEL_BYTE) return -1.0f;
      return (b & 0xFF) * SCALE_INV;             // treat as unsigned [0,127] → [0,1]
  }
```

### Why `(b & 0xFF)` in decode?

Java bytes are signed. After quantize, valid values are in `[0, 127]`, so the sign bit is never set for non-sentinel values. The `& 0xFF` is a defensive no-op for valid values but keeps the intent explicit.

---

## 5. Memory Layout in Java

### 5.1 Flat byte array (primary storage)

```java
// In QuantizedDataset.java
byte[] vectors;   // length = N * DIMS = 3_000_000 * 14 = 42_000_000
byte[] labels;    // length = N = 3_000_000; value: 0=legit, 1=fraud

// Access pattern:
// vector i, dimension d  →  vectors[i * DIMS + d]
// label for vector i     →  labels[i]

static final int DIMS    = 14;
static final int N       = 3_000_000;
static final byte LEGIT  = 0;
static final byte FRAUD  = 1;
```

### 5.2 Why flat array vs array-of-arrays

- Array-of-arrays: 3M Java objects + 3M object headers = ~100 MB overhead — forbidden
- Flat byte[]: single object, zero header overhead, cache-friendly sequential access
- JVM array max size: `Integer.MAX_VALUE` = 2.1 billion — 42M is well within limit

### 5.3 Memory alignment

Panama Vector API reads are most efficient when the start offset is aligned to the SIMD width. Since we access `vectors[i * 14]`, and 14 is not a multiple of the SIMD lane count (16 for SPECIES_128, 32 for SPECIES_256), we handle partial vectors explicitly. See SPEC-04 for the exact loop structure.

---

## 6. Quantization Error Budget

```
Max absolute error per dimension:
  ε_max = 0.5 / SCALE = 0.5 / 127.0 ≈ 0.00394

Euclidean distance error (worst case, all 14 dims at max error):
  Δd = sqrt(14 × ε_max²) = sqrt(14 × 0.0000155) ≈ 0.0147

For KNN with k=5, the fraud threshold is 0.6 (3 of 5 frauds).
The distance errors are 2 orders of magnitude smaller than typical
inter-cluster distances, making int8 precision sufficient.
```

---

## 7. Distance Calculation with Sentinel Values

The sentinel represents "unknown" (no prior transaction). Two cases arise:

```
Case A: both query and reference have sentinel (both null last_tx)
  → distance contribution = 0  (identical unknown state)

Case B: one sentinel, one valid value
  → distance contribution = MAX_DIM_DIST_SQ
  → MAX_DIM_DIST_SQ = 127 * 127 = 16129  (in int8 squared units)
  → Rationale: maximum possible dimensional distance, penalizes mismatch

Case C: both valid
  → diff = (qa - qb)  where qa,qb ∈ [0, 127] as unsigned
  → contribution = diff * diff
```

### Implementation in DistanceCalculator:

```java
static int dimDistSq(byte a, byte b) {
    if (a == SENTINEL_BYTE && b == SENTINEL_BYTE) return 0;
    if (a == SENTINEL_BYTE || b == SENTINEL_BYTE) return 16129;  // 127²
    int diff = (a & 0xFF) - (b & 0xFF);
    return diff * diff;
}
```

Total squared distance is computed as `int` (no overflow: max = 14 × 16129 = 225,806 << Integer.MAX_VALUE).

---

## 8. Label Encoding

```
Label in references.json.gz: "legit" | "fraud"
Encoded byte:
  "legit" → 0  (LEGIT)
  "fraud" → 1  (FRAUD)

Fraud score computation:
  int fraudCount = 0;
  for (int neighbor : top5Indices) {
      fraudCount += labels[neighbor];   // adds 1 for fraud, 0 for legit
  }
  float fraudScore = fraudCount / 5.0f;
  boolean approved = fraudScore < 0.6f;
```

---

## 9. IVF Index Memory Overhead

The IVF index stores centroids in float32 (full precision) and inverted list offsets as int32:

```
Centroids:       1024 × 14 × 4 bytes =    57,344 bytes  (~56 KB)
Inverted lists:
  list sizes:    1024 × 4 bytes       =     4,096 bytes  (~4 KB)
  flat index:    3M   × 4 bytes       = 12,000,000 bytes (~11.4 MB)
  ──────────────────────────────────────────────────────
  Total IVF:                          ≈ 11.5 MB
```

**Rationale for int32 index (not int24):** Java has no native int24 type. Packing into int24 would require bit manipulation at each access, adding CPU overhead that exceeds the 1 MB saved.

---

## 10. Heap Budget for Request Processing

Each `/fraud-score` request allocates:

```
FraudRequest DTO:         ~400 bytes
float[14] query vector:    ~80 bytes (incl. header)
int[] top-5 candidates:   ~40 bytes
FraudResponse DTO:        ~60 bytes
Transient GC pressure:   ~600 bytes per request

At 500 concurrent requests: 500 × 600 = ~300 KB  ← negligible
```

Spring WebFlux + Netty handles requests on a fixed pool of event-loop threads (default: 2 × CPU cores). With 0.45 CPU per instance, this is 1 thread. Short-circuit hot paths to avoid allocations in the critical section.

---

## 11. Total Per-Instance Memory Summary

| Component | Bytes | MB |
|---|---|---|
| GraalVM Native baseline | 31,457,280 | 30.0 |
| `vectors` byte array | 42,000,000 | 40.0 |
| `labels` byte array | 3,000,000 | 2.9 |
| IVF centroids (float32) | 57,344 | 0.1 |
| IVF inverted lists | 12,004,096 | 11.4 |
| JVM heap (requests + GC) | 31,457,280 | 30.0 |
| OS/stack/native overhead | 15,728,640 | 15.0 |
| Safety headroom | 43,261,952 | 41.2 |
| **Total** | **178,966,592** | **~170.7 MB** |

The budget fits within the 178 MB allocated per instance (350 MB − 10 MB nginx − 170 MB × 2 = −0 MB, which means we must keep nginx to ≤ 10 MB, verified by nginx:alpine typical RSS).
