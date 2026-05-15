# SPEC-07 — GraalVM Native Image Configuration

## 1. Purpose

Define all configuration required to successfully compile the Spring Boot application to a GraalVM Native Image: build tooling, Native Image arguments, reflection hints, resource inclusions, serialization hints, and known pitfalls with their resolutions.

---

## 2. Toolchain Requirements

| Tool | Version | Notes |
|---|---|---|
| GraalVM JDK | 25 (Community Edition) | `graalvm-community-25` |
| `native-image` | bundled with GraalVM 25 | No separate install |
| Spring Boot | 3.5.x | Full AOT + Native Image support |
| Gradle | 8.x | Uses `org.graalvm.buildtools.native` plugin |
| Docker | 27+ | Multi-stage build |
| Platform | linux/amd64 | Must cross-compile from macOS/Windows |

---

## 3. `build.gradle` Configuration

### `settings.gradle`

```groovy
rootProject.name = 'rinha-fraud'
```

### `build.gradle` — Plugins, Dependencies & Compiler

```groovy
plugins {
    id 'java'
    id 'org.springframework.boot' version '3.5.0'
    id 'io.spring.dependency-management' version '1.1.7'
    id 'org.graalvm.buildtools.native' version '0.10.6'
}

group = 'com.rinha.fraud'
version = '1.0.0'

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

repositories {
    mavenCentral()
}

dependencies {
    implementation 'org.springframework.boot:spring-boot-starter-webflux'
    implementation 'com.fasterxml.jackson.core:jackson-databind'
    testImplementation 'org.springframework.boot:spring-boot-starter-test'
    testImplementation 'io.projectreactor:reactor-test'
}

// Panama Vector API module + preview features at compile time
tasks.withType(JavaCompile).configureEach {
    options.compilerArgs += [
        '--add-modules=jdk.incubator.vector',
        '--enable-preview'
    ]
}

// Panama module + preview features also needed at test runtime
tasks.withType(Test).configureEach {
    useJUnitPlatform()
    jvmArgs '--add-modules=jdk.incubator.vector', '--enable-preview'
}
```

### GraalVM Native Image Plugin Configuration

```groovy
graalvmNative {
    binaries {
        main {
            imageName = 'rinha-fraud'
            mainClass = 'com.rinha.fraud.FraudApplication'
            buildArgs.addAll([
                // Panama Vector API module
                '--add-modules=jdk.incubator.vector',
                // Enable preview (for Java 25 value types if used)
                '--enable-preview',
                // Optimize for performance
                '-O2',
                // Fail hard — no JVM fallback
                '--no-fallback',
                // Initialize only explicitly listed classes at build time
                '--initialize-at-build-time=',
                '--initialize-at-run-time=com.rinha.fraud.infra.dataset.DatasetLoader',
                // Verbose output for debugging builds
                '-H:+ReportExceptionStackTraces',
                // Target linux/amd64 for Docker
                '-march=compatibility',
                // GC: use Serial GC for smallest footprint
                '--gc=serial',
                // Heap settings
                '-R:MinHeapSize=60m',
                '-R:MaxHeapSize=120m'
            ])
        }
    }
}
```

---

## 4. Reflection Configuration

### `src/main/resources/META-INF/native-image/reflect-config.json`

This file registers classes that Jackson uses at runtime via reflection. Spring AOT generates most of this automatically, but explicit registration is safer:

```json
[
  {
    "name": "com.rinha.fraud.api.dto.FraudRequest",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.FraudResponse",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.TransactionDto",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.CustomerDto",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.MerchantDto",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.TerminalDto",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.LastTransactionDto",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  },
  {
    "name": "com.rinha.fraud.api.dto.ErrorResponse",
    "allPublicConstructors": true,
    "allPublicMethods": true,
    "allPublicFields": true
  }
]
```

### `src/main/resources/META-INF/native-image/native-image.properties`

```properties
Args = --add-modules=jdk.incubator.vector \
       --initialize-at-run-time=com.rinha.fraud.infra.dataset.DatasetLoader \
       --enable-preview
```

---

## 5. Resource Inclusion

### `src/main/resources/META-INF/native-image/resource-config.json`

The dataset files must be bundled into the native image and accessible at runtime via `ClassLoader.getResourceAsStream()`:

```json
{
  "resources": {
    "includes": [
      { "pattern": "references\\.json\\.gz" },
      { "pattern": "mcc_risk\\.json" },
      { "pattern": "normalization\\.json" },
      { "pattern": "application\\.yml" }
    ]
  }
}
```

**Warning:** Embedding `references.json.gz` (~16 MB compressed) into the native binary produces a large executable (~50-60 MB). This is acceptable. The alternative (mounting via Docker volume) introduces deployment complexity.

**Alternatively**, use a Docker volume mount and read from `/app/resources/` at runtime:

```java
// In DatasetLoader, prefer classpath resource, fallback to filesystem:
InputStream openDataset(String name) {
    InputStream cp = getClass().getClassLoader().getResourceAsStream(name);
    if (cp != null) return cp;
    return new FileInputStream("/app/resources/" + name);
}
```

This allows the native image to be smaller and the dataset to be mounted from the Docker volume. **Recommended approach** — avoids bloating the image and allows dataset updates without rebuilding.

---

## 6. Serialization Configuration

### `src/main/resources/META-INF/native-image/serialization-config.json`

Java records used as Jackson DTOs may require serialization hints if GraalVM cannot infer them from reflection config. With Spring Boot 3.x AOT, this is typically auto-generated. Add explicitly if build fails:

```json
{
  "types": [
    { "name": "com.rinha.fraud.api.dto.FraudResponse" },
    { "name": "com.rinha.fraud.api.dto.ErrorResponse" }
  ]
}
```

---

## 7. `FraudApplication.java`

```java
@SpringBootApplication
@RegisterReflectionForBinding({
    FraudRequest.class,
    FraudResponse.class,
    TransactionDto.class,
    CustomerDto.class,
    MerchantDto.class,
    TerminalDto.class,
    LastTransactionDto.class,
    ErrorResponse.class
})
public class FraudApplication {

    public static void main(String[] args) {
        // Required for Panama Vector API in Native Image
        System.setProperty("jdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK", "0");
        SpringApplication.run(FraudApplication.class, args);
    }
}
```

---

## 8. Known GraalVM Native Image Issues & Resolutions

### Issue 1: Panama Vector API `VectorSpecies` not initialized at build time

**Symptom:** `NullPointerException` in `FloatVector.fromArray()` at runtime.

**Resolution:** Ensure `FloatVector.SPECIES_256` is initialized at **run time**, not build time. Do not declare it as a `static final` field initialized with a native image build-time value:

```java
// WRONG - may be initialized at build time
static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_256;

// CORRECT - lazy initialization (or verified to run at runtime)
// Use @Fold or verify with -H:+PrintClassInitialization
```

Actually, `FloatVector.SPECIES_256` is a runtime constant in GraalVM 25 — it should work as a static field. Verify with a Native Image test build first.

### Issue 2: GZIPInputStream not available in Native Image

**Symptom:** `ClassNotFoundException: java.util.zip.GZIPInputStream`

**Resolution:** This class is part of the JDK standard library and is available in Native Image. No special configuration needed. If the build fails, ensure `--initialize-at-run-time=java.util.zip.GZIPInputStream` is NOT set (it should be build-time by default).

### Issue 3: Jackson `ObjectMapper` cannot find type

**Symptom:** `InvalidDefinitionException: No serializer found for class X`

**Resolution:** Ensure all DTO classes are in `reflect-config.json` AND annotated with `@JsonProperty` on each field. Records with canonical constructors work with Jackson 2.13+ without additional config when reflection is registered.

### Issue 4: `Instant.parse()` format issues

**Symptom:** `DateTimeParseException` in native image where JVM worked fine.

**Resolution:** `Instant.parse()` uses `DateTimeFormatter.ISO_INSTANT` which is in the core JDK. No special config needed. Ensure the input strings are strictly ISO 8601 UTC (ending in `Z`).

### Issue 5: Large static initializers exceed build-time limits

**Symptom:** Build fails with "Static initializer exceeded max allowed size"

**Resolution:** Move large array initializations (like the centroid table) to run-time: annotate with `@RuntimeInit` or use `--initialize-at-run-time=com.rinha.fraud.domain.search.IvfIndex`.

### Issue 6: `Math.round()` behavior in Native Image

**Symptom:** Slightly different rounding than JVM for edge cases.

**Resolution:** `Math.round(0.5f)` returns 1 in both JVM and Native Image (standard IEEE 754). No issue expected. Covered by unit tests in SPEC-02.

---

## 9. Build Verification Checklist

Before tagging the `submission` branch, verify:

- [ ] `./gradlew nativeCompile` completes without error
- [ ] Output binary: `build/native/nativeCompile/rinha-fraud` exists and is executable
- [ ] Binary runs on linux/amd64: `docker run --platform linux/amd64 ... ./rinha-fraud`
- [ ] `/ready` returns 503 during startup, then 200 after index builds
- [ ] POST `/fraud-score` with canonical request returns correct response
- [ ] Docker image is public on Docker Hub or GHCR
- [ ] Image manifest includes `linux/amd64` platform

---

## 10. AOT Processing (Spring Boot 3.x)

Spring Boot 3.x generates AOT artifacts during `./gradlew processAot`. These include:
- Pre-computed bean factory code (no reflection needed at startup)
- Generated `reflect-config.json` additions
- Proxy class registrations

The generated code goes into `target/spring-aot/`. Do not edit these files; they are regenerated on each build.

**Important:** Run `./gradlew processAot` before `./gradlew nativeCompile` in CI. The `org.graalvm.buildtools.native` plugin's `nativeCompile` task triggers AOT processing automatically via its dependency on `processAot`.

---

## 11. Native Image Build Time Estimate

```
Environment: GitHub Actions (2-core, 7 GB RAM)

  Gradle compile + test:   ~2-3 min
  Spring AOT processing:   ~1 min
  Native Image compilation: ~8-12 min
  Total CI build:          ~12-16 min

Local (developer machine, M3 Mac, Rosetta cross-compile):
  Native Image: ~6-8 min
```

Use Docker BuildKit cache mounts to cache Gradle dependencies between builds:
```dockerfile
RUN --mount=type=cache,target=/root/.gradle/caches \
    ./gradlew nativeCompile -x test --no-daemon
```
