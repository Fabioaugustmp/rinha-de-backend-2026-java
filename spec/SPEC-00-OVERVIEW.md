# SPEC-00 — Project Overview & Technical Decisions

## 1. Purpose

Build a fraud detection REST API for the Rinha de Backend 2026 competition. The system receives card transaction payloads, transforms each into a 14-dimensional float vector, searches for the 5 nearest neighbors in a reference dataset of 3 million pre-labeled vectors, and returns an approval decision with a fraud score.

---

## 2. Competition Constraints (Hard Limits)

| Constraint | Value | Impact |
|---|---|---|
| Total CPU | 1.0 unit across all containers | Every cycle matters; no background GC storms |
| Total Memory | 350 MB across all containers | Dictates quantization strategy |
| HTTP timeout | 2001 ms | p99 > 2000 ms = instant -3000 score |
| API port | 9999 | External, non-negotiable |
| Network mode | `bridge` | No host networking shortcut |
| Architecture | linux/amd64 | Build must cross-compile from macOS/Windows |
| Minimum topology | 1 load balancer + 2 API instances | Must distribute requests |

---

## 3. Scoring Model

```
final_score = score_p99 + score_det       (range: -6000 to +6000)

score_p99:
  if p99 > 2000ms  → -3000  (hard floor)
  else             → 1000 × log₁₀(1000 / max(p99, 1))
  ceiling at p99 ≤ 1ms → +3000

score_det:
  E = 1·FP + 3·FN + 5·HTTP_Error
  ε = E / N
  failure_rate = (FP + FN + Err) / N
  if failure_rate > 15%  → -3000  (hard floor)
  else → 1000·log₁₀(1/max(ε, 0.001)) − 300·log₁₀(1 + E)
```

### Priority order derived from scoring:

1. **Never return HTTP 5xx** — weight=5, contributes to 15% cutoff (instant -3000)
2. **Keep p99 < 100 ms** — logarithmic, each 10× improvement = +1000 pts
3. **Minimize false negatives (FN)** — missed fraud, weight=3
4. **Minimize false positives (FP)** — blocked legit, weight=1

---

## 4. Technology Stack

| Layer | Technology | Rationale |
|---|---|---|
| Language | Java 25 | Value types (Valhalla preview), Vector API stable |
| Runtime | GraalVM Native Image 25 | Eliminates JVM overhead (~60 MB baseline → ~30 MB) |
| Framework | Spring Boot 3.5 + WebFlux | AOT-ready, reactive for high concurrency |
| HTTP server | Netty (via WebFlux) | Non-blocking, low-overhead |
| JSON | Jackson + Spring AOT hints | Native Image compatible with compile-time processing |
| Vector search | Custom IVF index | Tunable recall/speed, fits memory budget |
| SIMD | Panama Vector API (`jdk.incubator.vector`) | Hardware-accelerated distance calculation |
| Quantization | int8 scalar quantization | 4× memory vs float32; 42 MB for 3M×14 vectors |
| Load balancer | nginx:alpine | ~8 MB, round-robin only |
| Build | Multi-stage Dockerfile with GraalVM | linux/amd64 cross-platform |

---

## 5. Memory Budget

```
Total: 350 MB
  nginx:                 10 MB
  api-1:                170 MB
  api-2:                170 MB

Per API instance (170 MB):
  GraalVM Native baseline:  30 MB
  int8 quantized vectors:   42 MB   (3M × 14 × 1 byte)
  vector labels:             3 MB   (3M × 1 byte)
  IVF centroids (float32):   1 MB   (1024 centroids × 14 × 4 bytes)
  IVF inverted lists:       12 MB   (3M × 4 bytes index, compressed)
  JVM heap (requests):      30 MB
  OS/stack overhead:        15 MB
  Safety headroom:          37 MB
  ─────────────────────────────
  Total:                   170 MB ✓
```

---

## 6. Project Module Structure

```
rinha-fraud/
├── specs/                         ← you are here
├── src/
│   ├── main/
│   │   ├── java/com/rinha/fraud/
│   │   │   ├── FraudApplication.java
│   │   │   ├── api/
│   │   │   │   ├── FraudController.java
│   │   │   │   ├── ReadyController.java
│   │   │   │   └── dto/
│   │   │   │       ├── FraudRequest.java
│   │   │   │       ├── FraudResponse.java
│   │   │   │       ├── TransactionDto.java
│   │   │   │       ├── CustomerDto.java
│   │   │   │       ├── MerchantDto.java
│   │   │   │       ├── TerminalDto.java
│   │   │   │       └── LastTransactionDto.java
│   │   │   ├── domain/
│   │   │   │   ├── vectorization/
│   │   │   │   │   ├── Vectorizer.java
│   │   │   │   │   ├── NormalizationConfig.java
│   │   │   │   │   └── MccRiskTable.java
│   │   │   │   └── search/
│   │   │   │       ├── VectorIndex.java
│   │   │   │       ├── IvfIndex.java
│   │   │   │       ├── QuantizedDataset.java
│   │   │   │       └── DistanceCalculator.java
│   │   │   └── infra/
│   │   │       ├── dataset/
│   │   │       │   ├── DatasetLoader.java
│   │   │       │   └── VectorQuantizer.java
│   │   │       └── config/
│   │   │           ├── AppConfig.java
│   │   │           └── NativeImageHints.java
│   │   └── resources/
│   │       ├── application.yml
│   │       ├── references.json.gz
│   │       ├── mcc_risk.json
│   │       └── normalization.json
│   └── test/
├── docker/
│   ├── Dockerfile
│   └── nginx.conf
├── docker-compose.yml
├── build.gradle
├── settings.gradle
└── info.json
```

---

## 7. Spec Index

| File | Component | Reads After |
|---|---|---|
| SPEC-01-MEMORY-BUDGET.md | Memory layout, quantization math | This file |
| SPEC-02-DATA-PIPELINE.md | Dataset loading and quantization | SPEC-01 |
| SPEC-03-VECTORIZER.md | Transaction → float[14] | SPEC-01 |
| SPEC-04-IVF-INDEX.md | Index build, query, SIMD | SPEC-01, SPEC-02 |
| SPEC-05-API.md | REST endpoints, DTOs, validation | SPEC-03, SPEC-04 |
| SPEC-06-STARTUP.md | Boot sequence, readiness gate | SPEC-02, SPEC-04 |
| SPEC-07-GRAALVM-NATIVE.md | Native Image hints, build config | All |
| SPEC-08-DEPLOYMENT.md | Dockerfile, docker-compose, nginx | SPEC-07 |
