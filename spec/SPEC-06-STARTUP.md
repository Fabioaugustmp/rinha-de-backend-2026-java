# SPEC-06 — Startup Sequence & Readiness Gate

## 1. Purpose

Define the exact order of operations from container start to the moment the API begins accepting traffic. Correctness and safety of this sequence are critical: returning `/ready` 200 before the IVF index is fully built would expose the API during a partially-initialized state, causing HTTP 500s (the highest-penalty error type at weight=5).

---

## 2. Startup Timeline

```
T+0s    Container starts
        └─ JVM (or native image) process starts

T+0s    GraalVM Native Image: main() executes immediately (no JVM warmup)
        └─ Spring ApplicationContext begins loading beans

T+0.1s  Beans initialized in dependency order:
        1. NormalizationConfig  ← reads normalization.json (tiny, instant)
        2. MccRiskTable         ← reads mcc_risk.json (tiny, instant)
        3. QuantizedDataset     ← DatasetLoader.load() called here
           └─ Streams and quantizes references.json.gz
           └─ ~20-30 seconds

T+25s   QuantizedDataset ready (3M vectors, 45 MB)
        4. IvfIndex             ← IvfIndex.build() called here
           └─ k-means sampling + clustering
           └─ Full 3M vector assignment
           └─ ~40-60 seconds

T+75s   IvfIndex.isReady() = true
        └─ Spring Boot HTTP server starts accepting connections
        └─ /ready begins returning HTTP 200

T+75s   Competition test driver receives first 200 from /ready
        └─ Begins sending POST /fraud-score requests
```

**Total startup target:** < 90 seconds on the Mac Mini Late 2014 (2.6 GHz, Ubuntu 24.04).

---

## 3. Bean Initialization Order

Spring Boot resolves initialization order from `@Bean` dependency declarations in `AppConfig`:

```java
@Configuration
public class AppConfig {

    // Step 1 & 2: tiny, synchronous, instant
    @Bean NormalizationConfig normalizationConfig() { ... }
    @Bean MccRiskTable mccRiskTable() { ... }

    // Step 3: ~25s blocking call inside @Bean method
    @Bean QuantizedDataset quantizedDataset(DatasetLoader loader) {
        log.info("Loading reference dataset...");
        long t0 = System.currentTimeMillis();
        QuantizedDataset ds = loader.load("references.json.gz");
        log.info("Dataset loaded: {} vectors in {}ms", ds.size(), System.currentTimeMillis() - t0);
        return ds;
    }

    // Step 4: ~50s blocking call; depends on QuantizedDataset
    @Bean IvfIndex ivfIndex(QuantizedDataset dataset) {
        log.info("Building IVF index...");
        long t0 = System.currentTimeMillis();
        IvfIndex index = new IvfIndex();
        index.build(dataset);
        log.info("IVF index ready in {}ms", System.currentTimeMillis() - t0);
        return index;
    }
}
```

Spring will call `quantizedDataset()` before `ivfIndex()` because `ivfIndex()` declares it as a parameter. This guarantees correct ordering without `@DependsOn`.

---

## 4. Readiness Gate

The `/ready` endpoint returns HTTP 200 **only** when `IvfIndex.isReady() == true`.

`IvfIndex.isReady()` returns `true` only after `build()` completes and sets `volatile boolean ready = true`.

The Spring HTTP server starts accepting connections as soon as the ApplicationContext finishes loading. During the `quantizedDataset()` and `ivfIndex()` bean creation (which are synchronous blocking calls), the ApplicationContext has NOT finished loading, so the HTTP server is NOT yet accepting connections.

**Sequence:**

```
Spring: creating beans (blocking)
  → quantizedDataset() runs for 25s  ← HTTP server NOT yet started
  → ivfIndex() runs for 50s          ← HTTP server NOT yet started
Spring: all beans created
  → HTTP server starts               ← NOW accepts connections
  → /ready called → isReady() == true → returns 200 immediately
```

This means the `ready` flag in `IvfIndex` is technically redundant for the normal path. However, it is **still required** as a defensive guard because:
1. The test harness may probe `/ready` before the context finishes loading (race condition in some Spring Boot versions)
2. Future refactoring might introduce async bean initialization
3. Correct-by-construction is always preferred

---

## 5. Progress Logging

Add detailed startup logging so timing can be monitored in `docker logs`:

```java
// In DatasetLoader.load():
log.info("[STARTUP] Opening references.json.gz...");
log.info("[STARTUP] Parsed {}K vectors...", idx / 1000);  // every 100K vectors
log.info("[STARTUP] Dataset quantization complete: {} vectors", idx);

// In IvfIndex.build():
log.info("[STARTUP] Starting k-means sampling ({} vectors)...", sampleSize);
log.info("[STARTUP] k-means iteration {}/{}", iter, maxIter);
log.info("[STARTUP] Assigning all {} vectors to clusters...", dataset.size());
log.info("[STARTUP] IVF index built: {} clusters, avg size {}",
    K, dataset.size() / K);
```

---

## 6. JVM / Native Image Tuning

### Heap Configuration (GraalVM Native Image)

Set the heap limits via environment variables in `docker-compose.yml`:

```yaml
environment:
  JAVA_TOOL_OPTIONS: >-
    -Xms60m
    -Xmx120m
    -XX:+UseSerialGC
```

| Flag | Value | Rationale |
|---|---|---|
| `-Xms60m` | 60 MB | Pre-commit initial heap; avoids incremental expansion pauses |
| `-Xmx120m` | 120 MB | Hard ceiling; prevents OOM from spilling into OS budget |
| `-XX:+UseSerialGC` | — | SerialGC has lowest overhead at < 200 MB heap; no GC threads |

**Why SerialGC?** With only 0.45 CPU per instance and a heap < 120 MB, the concurrent GC overhead of G1 or ZGC exceeds its benefit. SerialGC is stop-the-world but pauses are < 5 ms at this heap size — well within the p99 budget.

### Panama Vector API Flag

Panama Vector API is in `jdk.incubator.vector` module. For Native Image, add:

```
--add-modules jdk.incubator.vector
```

In GraalVM Native Image build arguments (build.gradle plugin config). See SPEC-07.

---

## 7. Dual-Instance Startup Isolation

Both `api-1` and `api-2` containers start independently and build their own IVF index. They do not coordinate — each loads the shared dataset files from the Docker volume independently.

```
api-1                     api-2
  │                         │
  ├─ load dataset           ├─ load dataset
  ├─ build index            ├─ build index
  └─ ready: 200             └─ ready: 200
                 ↑                 ↑
            nginx polls /ready on both
            adds to upstream when 200
```

nginx with `upstream` health checks (`proxy_next_upstream` + retry logic) handles this gracefully. A request routed to an instance that returns 503 will be retried on the other instance. See SPEC-08 for nginx configuration.

---

## 8. Failure Modes & Recovery

| Failure | Behavior | Consequence |
|---|---|---|
| `references.json.gz` missing | `DatasetLoadException` → Spring context fails → container exits with code 1 | Docker Compose restarts container |
| Out of memory during load | `OutOfMemoryError` → container exits | Indicates wrong heap setting; fix `-Xmx` |
| k-means fails to converge | Logs warning, uses last iteration's centroids | Slightly lower recall, not a crash |
| k-means cluster is empty | Skip empty clusters during build; query skips them | Safe; reduces effective search space slightly |
| HTTP 500 during startup | Impossible: HTTP server not yet started | N/A |

**No restart logic needed in the application.** Docker Compose `restart: unless-stopped` handles container-level failures.

---

## 9. Startup Validation

Before setting `ready = true`, `IvfIndex.build()` must validate:

```java
// Postconditions to assert before marking ready:
assert dataset.size() > 0 : "Empty dataset";
assert centroids.length == K * DIMS : "Wrong centroid array size";
assert flatLists.length == dataset.size() : "Wrong inverted list size";

// Sanity query: run one test query and verify we get 5 results
byte[] testQuery = new byte[DIMS];  // all-zero query
int[] testResult = queryInternal(testQuery, 5);
assert testResult.length == 5 : "Sanity query returned wrong count";

ready = true;
log.info("[STARTUP] Readiness gate opened. System ready.");
```

---

## 10. Testing Specification

### Integration: `StartupTest`

- Boot the full application context with the 100-vector test dataset
- Assert that `/ready` returns 503 before `IvfIndex.build()` is called
- Assert that `/ready` returns 200 after context fully loads
- Assert total startup time < 5 seconds (for the 100-vector test fixture)

### Smoke Test: `StartupSmokeTest`

- Trigger application startup
- Wait for `/ready` to return 200 (poll with 1s interval, timeout after 120s)
- Send one POST to `/fraud-score` with a canonical request
- Assert HTTP 200 and valid response body
- This test is suitable for CI/CD gate validation
