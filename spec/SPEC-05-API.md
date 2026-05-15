# SPEC-05 — REST API: Endpoints, Validation & Error Handling

## 1. Purpose

Define the two HTTP endpoints (`GET /ready`, `POST /fraud-score`), their request/response contracts, validation rules, error behavior, and the Spring WebFlux wiring. This spec is the boundary between external traffic and internal domain logic.

---

## 2. Endpoint: `GET /ready`

### Contract

```
Method:  GET
Path:    /ready
Purpose: Health check. Competition load test will NOT send fraud requests
         until this returns 2xx. Returning 2xx prematurely risks HTTP errors
         (score weight=5) during startup.

Response (ready):
  HTTP 200 OK
  Body: empty or any 2xx body

Response (not ready):
  HTTP 503 Service Unavailable
  Body: {"status":"loading"}
```

### Class: `ReadyController`

```java
@RestController
public class ReadyController {

    private final IvfIndex index;

    @GetMapping("/ready")
    public ResponseEntity<Void> ready() {
        return index.isReady()
            ? ResponseEntity.ok().build()
            : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }
}
```

**Critical invariant:** `index.isReady()` must return `true` only after:
1. `QuantizedDataset` is fully loaded (all 3M vectors)
2. IVF index is fully built (all centroids assigned, inverted lists populated)

The `volatile boolean ready` in `IvfIndex` ensures memory visibility (see SPEC-04).

---

## 3. Endpoint: `POST /fraud-score`

### Contract

```
Method:       POST
Path:         /fraud-score
Content-Type: application/json
Accept:       application/json

Request body: FraudRequest (see SPEC-03, Section 6)
Response:     FraudResponse

Success:
  HTTP 200 OK
  Content-Type: application/json
  Body: {"approved": true|false, "fraud_score": 0.0-1.0}

Client error (malformed JSON, missing required field):
  HTTP 400 Bad Request
  Body: {"error": "<message>"}

Server error (unexpected exception):
  HTTP 500 Internal Server Error   ← AVOID: costs 5 points per occurrence
  Body: {"error": "internal error"}
```

### Class: `FraudController`

```java
@RestController
public class FraudController {

    private final Vectorizer      vectorizer;
    private final VectorQuantizer quantizer;
    private final IvfIndex        index;
    private final QuantizedDataset dataset;

    @PostMapping(
        path    = "/fraud-score",
        consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public Mono<ResponseEntity<FraudResponse>> fraudScore(
            @RequestBody Mono<FraudRequest> requestMono) {

        return requestMono
            .map(req -> {
                float[] floatVec  = vectorizer.vectorize(req);
                byte[]  queryVec  = VectorQuantizer.quantizeVector(floatVec);
                int[]   neighbors = index.query(queryVec, 5);
                return score(neighbors);
            })
            .map(ResponseEntity::ok)
            .onErrorResume(WebExchangeBindException.class, ex ->
                Mono.just(ResponseEntity.badRequest()
                    .<FraudResponse>build()))
            .onErrorResume(Exception.class, ex ->
                Mono.just(ResponseEntity.internalServerError()
                    .<FraudResponse>build()));
    }

    private FraudResponse score(int[] neighbors) {
        int fraudCount = 0;
        for (int idx : neighbors) {
            if (dataset.isFraud(idx)) fraudCount++;
        }
        float fraudScore = fraudCount / 5.0f;
        return new FraudResponse(fraudScore < 0.6f, fraudScore);
    }
}
```

**Why `Mono<FraudRequest>` and not direct `FraudRequest`?** Spring WebFlux with Netty is non-blocking. Accepting `Mono<FraudRequest>` allows Netty to deserialize the body without blocking an event-loop thread. The `.map()` lambda runs on the same event-loop thread since all operations inside are non-blocking and CPU-bound (< 5 ms).

---

## 4. Request Validation Rules

### Required Fields (Jackson deserialization handles null → 400)

All top-level fields except `last_transaction` are **required**. Jackson throws `HttpMessageNotReadableException` (mapped to 400) if they are missing.

| Field | Type | Required | Constraint |
|---|---|---|---|
| `id` | String | Yes | Non-null |
| `transaction` | Object | Yes | Non-null |
| `transaction.amount` | float | Yes | ≥ 0 |
| `transaction.installments` | int | Yes | ≥ 0 |
| `transaction.requested_at` | String | Yes | ISO 8601 UTC |
| `customer` | Object | Yes | Non-null |
| `customer.avg_amount` | float | Yes | ≥ 0 |
| `customer.tx_count_24h` | int | Yes | ≥ 0 |
| `customer.known_merchants` | String[] | Yes | Non-null (may be empty) |
| `merchant` | Object | Yes | Non-null |
| `merchant.id` | String | Yes | Non-null |
| `merchant.mcc` | String | Yes | Non-null |
| `merchant.avg_amount` | float | Yes | ≥ 0 |
| `terminal` | Object | Yes | Non-null |
| `terminal.is_online` | boolean | Yes | — |
| `terminal.card_present` | boolean | Yes | — |
| `terminal.km_from_home` | float | Yes | ≥ 0 |
| `last_transaction` | Object | **No** | May be null/absent |
| `last_transaction.timestamp` | String | Conditional | Required if object present |
| `last_transaction.km_from_current` | float | Conditional | Required if object present |

### Validation Strategy

Do **not** use `@Valid` + Bean Validation for the hot path — it adds 0.2-0.5 ms per request due to reflection. Let Jackson's strict deserialization handle structural validation.

For values that Vectorizer must handle defensively (division by zero, negative values), clamp in `Vectorizer.vectorize()` as specified in SPEC-03. Do not reject semantically odd-but-parseable values (e.g., `amount=0.0`).

---

## 5. Exception Mapping

```java
@ControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleBadJson(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest()
            .body(new ErrorResponse("invalid request: " + ex.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception ex) {
        // Log the exception for diagnostics — do NOT include stack trace in response
        log.error("Unexpected error in fraud-score handler", ex);
        return ResponseEntity.internalServerError()
            .body(new ErrorResponse("internal error"));
    }
}

public record ErrorResponse(@JsonProperty("error") String error) {}
```

**Goal:** The `Exception.class` handler must never be reached in production. All expected code paths are covered by defensive coding in Vectorizer and IvfIndex.

---

## 6. Spring WebFlux Configuration

### `application.yml`

```yaml
spring:
  application:
    name: rinha-fraud
  jackson:
    deserialization:
      fail-on-unknown-properties: false    # ignore extra fields gracefully
      fail-on-null-for-primitives: false   # let domain handle null float/int
    serialization:
      write-dates-as-timestamps: false

server:
  port: 8080                               # internal port; nginx maps 9999 → 8080
  netty:
    connection-timeout: 2000ms
    idle-timeout: 5000ms

# Disable default actuator endpoints (save memory)
management:
  endpoints:
    enabled-by-default: false
```

**Why port 8080 internally?** Nginx listens on 9999 and proxies to `api-1:8080` and `api-2:8080`. Running the app on 8080 avoids requiring root privileges for port < 1024 binding in the container.

### `AppConfig.java`

```java
@Configuration
public class AppConfig {

    @Bean
    public NormalizationConfig normalizationConfig() {
        return NormalizationConfig.fromClasspath("normalization.json");
    }

    @Bean
    public MccRiskTable mccRiskTable() {
        return MccRiskTable.fromClasspath("mcc_risk.json");
    }

    @Bean
    public QuantizedDataset quantizedDataset(DatasetLoader loader) {
        return loader.load("references.json.gz");
    }

    @Bean
    public IvfIndex ivfIndex(QuantizedDataset dataset) {
        IvfIndex index = new IvfIndex();
        index.build(dataset);     // blocking — called on startup thread, before HTTP server starts
        return index;
    }
}
```

**Important:** Spring Boot starts the HTTP server **after** all `@Bean` methods complete. Because `ivfIndex()` calls `index.build()` synchronously, HTTP traffic will not be accepted until the full index is built. This is the correct behavior — no separate readiness gate needed at the bean level; the `ready` flag in `IvfIndex` is still needed because `/ready` may be polled by the orchestrator before the bean is initialized.

Actually, to be safe: the HTTP server starts before all beans complete in some Spring Boot versions. Therefore, the `volatile boolean ready` flag in `IvfIndex` is the authoritative gate. The `IvfIndex` bean must be initialized in the application context before `ReadyController` can return 200.

---

## 7. Jackson Native Image Configuration

In `NativeImageHints.java`, register all DTOs for reflection (required for Jackson in GraalVM Native Image):

```java
@Configuration
@ImportRuntimeHints(NativeImageHints.Registrar.class)
public class NativeImageHints {

    static class Registrar implements RuntimeHintsRegistrar {

        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            // Register all DTO records for Jackson reflection
            Stream.of(
                FraudRequest.class,
                FraudResponse.class,
                TransactionDto.class,
                CustomerDto.class,
                MerchantDto.class,
                TerminalDto.class,
                LastTransactionDto.class,
                ErrorResponse.class
            ).forEach(c -> hints.reflection().registerType(c,
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                MemberCategory.PUBLIC_FIELDS));
        }
    }
}
```

Alternatively, annotate each record with `@RegisterReflectionForBinding` (Spring Boot 3.x AOT):

```java
@RegisterReflectionForBinding({
    FraudRequest.class, FraudResponse.class, TransactionDto.class,
    CustomerDto.class, MerchantDto.class, TerminalDto.class,
    LastTransactionDto.class, ErrorResponse.class
})
@SpringBootApplication
public class FraudApplication { ... }
```

---

## 8. Hot Path Analysis

```
POST /fraud-score critical path:
  1. Netty receives bytes → Jackson deserializes to FraudRequest    ~0.1 ms
  2. Vectorizer.vectorize()                                          ~0.01 ms
  3. VectorQuantizer.quantizeVector()                                ~0.001 ms
  4. IvfIndex.query()
     a. dequantize query vector (float[14])                         ~0.001 ms
     b. SIMD centroid scan (1024 × 14 float ops)                    ~0.02 ms
     c. partialArgSort for nprobe=32                                ~0.01 ms
     d. int8 distance scan (~32 × 2929 vectors × 14 ops)            ~1-3 ms
     e. max-heap maintenance                                         ~0.1 ms
  5. Score fraud count from labels                                   ~0.001 ms
  6. Jackson serialize FraudResponse                                 ~0.05 ms
  7. Netty write response                                            ~0.05 ms
  ──────────────────────────────────────────────────────────────
  Total estimated p50:                                              ~1.5-3 ms
  Total estimated p99 (GC pause + scheduling):                      ~5-15 ms
```

---

## 9. Testing Specification

### Unit: `FraudControllerTest`

- POST with valid JSON → HTTP 200 + valid FraudResponse
- POST with missing `transaction` field → HTTP 400
- POST with malformed JSON → HTTP 400
- POST when `index.isReady() == false` → index.query() throws → HTTP 500 (test that the 500 handler fires; in production this path should not occur)

### Unit: `ReadyControllerTest`

- When `index.isReady() == false` → GET /ready returns HTTP 503
- When `index.isReady() == true`  → GET /ready returns HTTP 200

### Integration: `ApiIntegrationTest` (SpringBootTest + WebTestClient)

- Full stack: load 100-vector dataset, build IVF, POST canonical request → verify approved/fraudScore values
- Concurrency: 10 threads, 100 requests each → all return 200, no 500s
- Verify p99 < 50 ms (measure with JUnit 5 timing extension)
