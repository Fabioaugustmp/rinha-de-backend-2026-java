# SPEC-08 — Deployment: Dockerfile, docker-compose & nginx

## 1. Purpose

Define all deployment artifacts required for the `submission` branch: the multi-stage `Dockerfile` that produces a minimal linux/amd64 native binary image, the `docker-compose.yml` that orchestrates the full topology, and the `nginx.conf` for the load balancer.

---

## 2. Repository Branch Strategy

```
main branch:
  └─ Full source code (src/, build.gradle, settings.gradle, specs/, etc.)
  └─ info.json
  └─ docker/ (Dockerfile, nginx.conf)

submission branch:
  └─ docker-compose.yml          ← required at root
  └─ nginx.conf                  ← referenced by docker-compose
  └─ info.json                   ← required
  └─ resources/                  ← dataset files (or pulled from main)
      ├── references.json.gz
      ├── mcc_risk.json
      └── normalization.json
```

**Do NOT include source code in the submission branch.** The competition only runs `docker-compose up` from the submission branch — source code is irrelevant there.

---

## 3. Dockerfile (Multi-Stage)

```dockerfile
# Stage 1: Build the GraalVM Native Image
FROM ghcr.io/graalvm/graalvm-community:25 AS builder

WORKDIR /build

# Install native-image tool
RUN gu install native-image 2>/dev/null || true

# Copy Gradle wrapper and build files first for dependency caching
COPY gradlew gradlew.bat ./
COPY gradle/ gradle/
COPY build.gradle settings.gradle ./
RUN --mount=type=cache,target=/root/.gradle/caches \
    ./gradlew dependencies -q --no-daemon

# Copy source code
COPY src/ src/

# Copy dataset resources (needed at runtime via volume, not build-time baking)
# References.json.gz is NOT baked into the binary (see SPEC-07, Section 5)
COPY resources/mcc_risk.json      src/main/resources/
COPY resources/normalization.json src/main/resources/

# Run Spring AOT + Native Image compilation
RUN --mount=type=cache,target=/root/.gradle/caches \
    ./gradlew nativeCompile -x test \
        --no-daemon

# Stage 2: Minimal runtime image
FROM debian:bookworm-slim AS runtime

# Install only what's needed for the native binary
RUN apt-get update && apt-get install -y --no-install-recommends \
        libstdc++6 \
        libz1 \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# Copy the native binary
COPY --from=builder /build/build/native/nativeCompile/rinha-fraud ./rinha-fraud

# Create resources directory (dataset will be mounted here)
RUN mkdir -p /app/resources

# The binary is the entrypoint; heap configured via JAVA_TOOL_OPTIONS
ENTRYPOINT ["./rinha-fraud"]
```

### Stage 1 Notes

- `graalvm-community:25` is the official GraalVM Community Edition image for JDK 25
- Gradle wrapper (`gradlew`) is used instead of system Gradle — no Gradle installation required in the image
- `--no-transfer-progress` reduces log noise in CI
- `gu install native-image` is needed for some GraalVM base images (already included in others)

### Stage 2 Notes

- `debian:bookworm-slim` provides glibc (required by GraalVM Native Image by default)
- Native Image with `--static` would allow `FROM scratch` but requires musl libc and additional toolchain setup — not worth the complexity
- `libstdc++6` and `libz1` are the only dynamic dependencies of a typical Native Image binary
- Final image size: ~80-100 MB (binary ~50 MB + OS ~30 MB)

---

## 4. `docker-compose.yml`

```yaml
version: "3.9"

services:

  nginx:
    image: nginx:1.27-alpine
    container_name: rinha-nginx
    volumes:
      - ./nginx.conf:/etc/nginx/nginx.conf:ro
    ports:
      - "9999:9999"
    networks:
      - rinha-net
    depends_on:
      - api-1
      - api-2
    deploy:
      resources:
        limits:
          cpus: "0.10"
          memory: "25MB"

  api-1:
    image: your-dockerhub-username/rinha-fraud:latest
    container_name: rinha-api-1
    hostname: api-1
    environment:
      JAVA_TOOL_OPTIONS: >-
        -Xms60m
        -Xmx115m
        -XX:+UseSerialGC
        -Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0
    volumes:
      - ./resources:/app/resources:ro
    networks:
      - rinha-net
    deploy:
      resources:
        limits:
          cpus: "0.45"
          memory: "162MB"

  api-2:
    image: your-dockerhub-username/rinha-fraud:latest
    container_name: rinha-api-2
    hostname: api-2
    environment:
      JAVA_TOOL_OPTIONS: >-
        -Xms60m
        -Xmx115m
        -XX:+UseSerialGC
        -Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0
    volumes:
      - ./resources:/app/resources:ro
    networks:
      - rinha-net
    deploy:
      resources:
        limits:
          cpus: "0.45"
          memory: "162MB"

networks:
  rinha-net:
    driver: bridge
```

### Resource Distribution

```
Total CPU:    0.10 + 0.45 + 0.45 = 1.00 ✓
Total Memory: 25 + 162 + 162     = 349 MB ✓  (< 350 MB)
```

### Volume Mount Strategy

The `./resources` directory on the host (in the submission branch) contains:
- `references.json.gz` (~16 MB)
- `mcc_risk.json`
- `normalization.json`

Mounted read-only at `/app/resources/` in each API container. This avoids baking the large dataset into the Docker image and simplifies updates.

### Why `JAVA_TOOL_OPTIONS` and not `-Xmx` in ENTRYPOINT?

`JAVA_TOOL_OPTIONS` is read by the JVM/Native Image runtime and allows the competition organizer (or testing environment) to override without rebuilding. For GraalVM Native Image, the heap flags are also readable from this env var.

---

## 5. `nginx.conf`

```nginx
worker_processes 1;
worker_rlimit_nofile 65535;

error_log /dev/stderr warn;
pid       /tmp/nginx.pid;

events {
    worker_connections 1024;
    use epoll;
    multi_accept on;
}

http {
    access_log off;

    sendfile    on;
    tcp_nopush  on;
    tcp_nodelay on;

    keepalive_timeout  65;
    keepalive_requests 1000;

    # Upstream pool with health checks
    upstream fraud_api {
        server api-1:8080;
        server api-2:8080;
        keepalive 64;
    }

    server {
        listen 9999;

        location /ready {
            proxy_pass         http://fraud_api;
            proxy_http_version 1.1;
            proxy_set_header   Connection "";
            proxy_connect_timeout 100ms;
            proxy_read_timeout    2000ms;

            # If one instance is not ready, try the other
            proxy_next_upstream error timeout http_503;
            proxy_next_upstream_tries 2;
        }

        location /fraud-score {
            proxy_pass         http://fraud_api;
            proxy_http_version 1.1;
            proxy_set_header   Connection "";
            proxy_set_header   Host $host;

            # Must not exceed competition timeout (2001ms)
            proxy_connect_timeout 100ms;
            proxy_send_timeout    1900ms;
            proxy_read_timeout    1900ms;

            # Do NOT retry on 5xx — retry would double latency on error
            proxy_next_upstream error timeout;
            proxy_next_upstream_tries 1;
        }
    }
}
```

### nginx Configuration Notes

| Setting | Value | Reason |
|---|---|---|
| `worker_processes 1` | 1 | 0.10 CPU; single worker is optimal |
| `access_log off` | off | Eliminates I/O overhead per request |
| `keepalive 64` | 64 | Reuses connections to backend; avoids TCP handshake per request |
| `proxy_http_version 1.1` | 1.1 | Required for keepalive with HTTP/1.1 backends |
| `proxy_next_upstream` on `/fraud-score` | `error timeout` only | Only retry on network errors, NOT on application errors (no retry on 5xx to avoid double-posting) |
| `proxy_read_timeout 1900ms` | 1900 ms | 100ms margin below competition's 2001ms timeout |

---

## 6. `info.json`

Required in both branches:

```json
{
    "participants": ["Your Full Name"],
    "social": [
        "https://github.com/yourusername",
        "https://linkedin.com/in/yourprofile"
    ],
    "source-code-repo": "https://github.com/yourusername/rinha-fraud-2026",
    "stack": ["Java 25", "GraalVM Native Image", "Spring Boot WebFlux", "IVF KNN", "nginx"],
    "open_to_work": false
}
```

---

## 7. Cross-Platform Build (macOS/Windows → linux/amd64)

Building GraalVM Native Images for linux/amd64 from macOS (Apple Silicon) or Windows requires Docker buildx:

```bash
# One-time setup: create a buildx builder
docker buildx create --name multiarch --use

# Build for linux/amd64 and push to registry
docker buildx build \
    --platform linux/amd64 \
    --file docker/Dockerfile \
    --tag yourusername/rinha-fraud:latest \
    --push \
    .
```

**Why push is required for cross-platform builds:** `docker buildx build --load` only works for the native platform. For linux/amd64 cross-compilation from macOS, the image must be pushed to a registry.

### CI/CD Alternative (Recommended)

Use GitHub Actions to build on linux/amd64 natively — avoids cross-compilation entirely:

```yaml
# .github/workflows/build.yml
name: Build Native Image

on:
  push:
    branches: [main]

jobs:
  build:
    runs-on: ubuntu-latest          # linux/amd64 natively
    steps:
      - uses: actions/checkout@v4

      - name: Set up GraalVM 25
        uses: graalvm/setup-graalvm@v1
        with:
          java-version: '25'
          distribution: 'graalvm-community'
          native-image-job-reports: 'true'

      - name: Build Native Image
        run: ./gradlew nativeCompile -x test --no-daemon

      - name: Build and push Docker image
        uses: docker/build-push-action@v5
        with:
          context: .
          file: docker/Dockerfile
          platforms: linux/amd64
          push: true
          tags: yourusername/rinha-fraud:latest
```

---

## 8. Submission Branch Preparation

```bash
# Switch to submission branch
git checkout submission   # or: git checkout -b submission

# Ensure only deployment artifacts are present
git rm -rf src/ build.gradle settings.gradle gradle/ gradlew gradlew.bat specs/ .github/

# Add deployment files
cp docker-compose.yml .
cp nginx.conf .
cp info.json .
mkdir -p resources
cp resources/references.json.gz resources/
cp resources/mcc_risk.json resources/
cp resources/normalization.json resources/

git add .
git commit -m "submission: Java 25 GraalVM Native Image + IVF KNN"
git push origin submission
```

---

## 9. Local Test Run

Before submitting, test the full stack locally:

```bash
# Pull the published image (or use local build)
docker compose pull

# Start the stack
docker compose up -d

# Watch for readiness (poll /ready)
until curl -sf http://localhost:9999/ready; do
    echo "Waiting for API..."
    sleep 5
done
echo "API is ready!"

# Test fraud-score endpoint
curl -s -X POST http://localhost:9999/fraud-score \
    -H "Content-Type: application/json" \
    -d '{
        "id": "test-001",
        "transaction": {"amount": 100.0, "installments": 1, "requested_at": "2026-03-11T12:00:00Z"},
        "customer": {"avg_amount": 100.0, "tx_count_24h": 1, "known_merchants": ["MERC-001"]},
        "merchant": {"id": "MERC-001", "mcc": "5411", "avg_amount": 100.0},
        "terminal": {"is_online": false, "card_present": true, "km_from_home": 1.0},
        "last_transaction": null
    }' | jq .

# Expected: {"approved": true|false, "fraud_score": 0.0-1.0}

# Check memory usage
docker stats --no-stream

# Stop
docker compose down
```

---

## 10. Deployment Checklist

- [ ] Docker image published and **public** on Docker Hub or GHCR
- [ ] Image tag is `linux/amd64` (verify: `docker manifest inspect yourusername/rinha-fraud:latest`)
- [ ] `docker-compose.yml` at root of `submission` branch
- [ ] `info.json` present in `submission` branch
- [ ] Total CPU ≤ 1.0, Total Memory ≤ 350 MB in docker-compose
- [ ] Port 9999 exposed
- [ ] Network mode is `bridge` (default; no `network_mode: host`)
- [ ] `resources/` directory with all three dataset files in submission branch
- [ ] `/ready` returns 503 during startup, 200 when ready
- [ ] `/fraud-score` returns correct JSON on valid input
- [ ] No hardcoded test-payload lookups (rules violation)
