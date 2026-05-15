# Implementation Guide — Order of Work

This document defines the recommended implementation order and the exact acceptance criteria for each step. Follow this sequence to avoid building on unverified foundations.

---

## Phase 1: Project Skeleton (Day 1)

### Step 1.1 — Gradle project + module declarations

**Do:**
- Create `build.gradle` per SPEC-07 Section 3
- Verify `--add-modules=jdk.incubator.vector` compiles a Hello World
- Add `native` Gradle task configuration

**Done when:** `./gradlew compileJava` succeeds with zero warnings about the incubator module.

---

### Step 1.2 — DTO records

**Do:**
- Create all 7 DTO records (SPEC-03, Section 6)
- Add `@JsonProperty` annotations
- Add `@RegisterReflectionForBinding` to `FraudApplication`

**Done when:** A Jackson `ObjectMapper` can deserialize the example payload from `resources/example-payloads.json` into `FraudRequest` without errors.

---

### Step 1.3 — NormalizationConfig + MccRiskTable

**Do:**
- Implement `NormalizationConfig.fromClasspath()` reading `normalization.json`
- Implement `MccRiskTable.fromClasspath()` reading `mcc_risk.json`
- Write unit tests for both

**Done when:** Unit tests pass; `MccRiskTable.getRisk("5999")` returns `0.5f`, `getRisk("7995")` returns `0.85f`, `getRisk("UNKNOWN")` returns `0.5f`.

---

## Phase 2: Core Domain (Day 2–3)

### Step 2.1 — VectorQuantizer

**Do:**
- Implement `VectorQuantizer.quantize()` and `dequantize()`
- Write all unit tests from SPEC-02, Section 10

**Done when:** All unit tests in `VectorQuantizerTest` pass, including round-trip error < 0.004.

---

### Step 2.2 — Vectorizer

**Do:**
- Implement `Vectorizer.vectorize()` with all 14 dimensions
- Implement `clamp()` helper
- Write unit tests using canonical cases from SPEC-03, Section 8

**Done when:** Both canonical test cases pass with `delta = 0.0001f`. Sentinel test cases pass exactly (`== -1.0f`).

---

### Step 2.3 — DatasetLoader (with small test fixture)

**Do:**
- Implement streaming Jackson parser in `DatasetLoader.load()`
- Test against a 100-vector fixture (not the full 3M dataset)
- Verify `QuantizedDataset.size() == 100`
- Verify first vector matches expected quantization

**Done when:** `DatasetLoaderTest` passes. Heap allocated during load (beyond the 42-byte-per-vector storage) is < 60 MB additional.

---

## Phase 3: Vector Index (Day 3–5)

### Step 3.1 — DistanceCalculator (scalar + SIMD)

**Do:**
- Implement `DistanceCalculator.int8DistSq()` (scalar)
- Implement `DistanceCalculator.floatDistSq()` with Panama Vector API SIMD
- Write tests verifying SIMD == scalar for random inputs

**Done when:** All `DistanceCalculatorTest` cases pass. SIMD result matches scalar within `1e-5f` for 1000 random vector pairs.

---

### Step 3.2 — IvfIndex (build + query)

**Do:**
- Implement k-means++ initialization
- Implement k-means iteration
- Implement full 3M vector assignment
- Implement `query()` with max-heap
- Write unit tests with synthetic 1000-vector dataset (K=8, nprobe=4)

**Done when:** `IvfIndexTest` passes. Sanity query returns 5 distinct valid indices. Known nearest neighbor appears in results.

---

### Step 3.3 — Full pipeline integration test

**Do:**
- Load 100-vector test fixture
- Build IVF with K=10, nprobe=5
- Vectorize canonical requests → quantize → query → score
- Compare approved/fraud_score to expected values

**Done when:** `FraudPipelineTest` passes end-to-end.

---

## Phase 4: API Layer (Day 5–6)

### Step 4.1 — Controllers

**Do:**
- Implement `ReadyController`
- Implement `FraudController`
- Implement `GlobalExceptionHandler`
- Write unit tests (SPEC-05, Section 9)

**Done when:** `FraudControllerTest` and `ReadyControllerTest` pass. 400 on invalid JSON. 503 when not ready.

---

### Step 4.2 — AppConfig wiring

**Do:**
- Wire all beans in `AppConfig`
- Verify initialization order: dataset before index
- Write `StartupTest` (100-vector fixture, fast build)

**Done when:** Full SpringBootTest starts, `/ready` returns 200, one canonical POST returns correct response.

---

## Phase 5: Native Image (Day 6–7)

### Step 5.1 — Compile to Native Image (JVM mode first)

**Do:**
- Run `./gradlew bootRun` with the full 3M dataset
- Confirm startup completes in < 120 seconds
- Confirm `/ready` returns 200
- Run 100 POSTs and verify all return 200

**Done when:** Zero 5xx errors in JVM mode with full dataset.

---

### Step 5.2 — Compile to Native Image

**Do:**
- Run `./gradlew nativeCompile`
- Fix any reflection errors (add to `reflect-config.json`)
- Fix any class initialization errors (add `--initialize-at-run-time`)
- Run the binary locally with full dataset

**Done when:** `./target/rinha-fraud` starts, loads dataset, `/ready` returns 200, canonical POST returns correct response.

---

### Step 5.3 — Docker image

**Do:**
- Write multi-stage Dockerfile (SPEC-08, Section 3)
- Build: `docker buildx build --platform linux/amd64 ...`
- Push to Docker Hub / GHCR (public repository)
- Verify: `docker pull` from a clean machine succeeds

**Done when:** `docker manifest inspect your-image:latest` shows `linux/amd64` platform.

---

## Phase 6: Deployment (Day 7–8)

### Step 6.1 — docker-compose + nginx

**Do:**
- Write `docker-compose.yml` per SPEC-08, Section 4
- Write `nginx.conf` per SPEC-08, Section 5
- Run `docker compose up` locally
- Verify resource limits: `docker stats --no-stream`

**Done when:** Total RSS ≤ 350 MB. Both API instances show 200 on `/ready`. nginx proxies correctly.

---

### Step 6.2 — Submission branch

**Do:**
- Create `submission` branch with only deployment artifacts
- Add `info.json`
- Add `resources/` with dataset files
- Push to GitHub (public repo)

**Done when:** Checklist in SPEC-08, Section 10 is fully checked.

---

### Step 6.3 — Preview test

**Do:**
- Open a GitHub issue in `rinha-de-backend-2026` with `rinha/test` in description
- Wait for automated test results
- Analyze score breakdown: p99, FP/FN/Err counts

**Done when:** Score is positive (> 0). Then tune `nprobe` and `K` parameters based on observed p99 and detection quality.

---

## Tuning Parameters

After the first preview test, tune these parameters based on results:

| Parameter | Default | Increase if | Decrease if |
|---|---|---|---|
| `K` (clusters) | 1024 | FP/FN too high (poor recall) | Startup too slow |
| `nprobe` | 32 | FP/FN too high | p99 too high |
| `-Xmx` | 115m | OOMkilled | Too much memory used |
| k-means iterations | 20 | Poor recall | Startup too slow |
| k-means sample size | 500K | Poor recall | Startup too slow |

**Recall vs Latency tradeoff:**
- More `nprobe` → better recall (fewer FN/FP) → higher latency
- Fewer `nprobe` → faster queries → more approximation error
- Target: nprobe where p99 < 30 ms (leaves 1970 ms margin from 2000 ms timeout)

---

## Critical Invariants (Never Break These)

1. `/ready` MUST return 503 until the full IVF index is built
2. `/fraud-score` MUST return 200 (not 5xx) for any valid JSON request
3. `fraud_score` MUST be exactly one of: 0.0, 0.2, 0.4, 0.6, 0.8, 1.0
4. `approved` MUST be `fraud_score < 0.6f` — not `<=`
5. Sentinel value `-1.0f` for null `last_transaction` MUST be preserved through quantization as `SENTINEL_BYTE = -128`
6. The Docker image MUST be `linux/amd64` — not `arm64`
7. Total resource usage MUST stay under 1.0 CPU and 350 MB across all containers
