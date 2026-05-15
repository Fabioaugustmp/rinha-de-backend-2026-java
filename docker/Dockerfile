# Stage 1: Build the GraalVM Native Image
FROM ghcr.io/graalvm/graalvm-community:25 AS builder

WORKDIR /build

# Install native-image tool (already included in graalvm-community:25, but ensure it's present)
RUN gu install native-image 2>/dev/null || true

# Copy Gradle wrapper and build files first for dependency caching
COPY fraud-detection-module/gradlew fraud-detection-module/gradlew.bat ./
COPY fraud-detection-module/gradle/ gradle/
COPY fraud-detection-module/build.gradle fraud-detection-module/settings.gradle ./

RUN chmod +x gradlew

RUN --mount=type=cache,target=/root/.gradle/caches \
    ./gradlew dependencies -q --no-daemon

# Copy source code
COPY fraud-detection-module/src/ src/

# Run Spring AOT + Native Image compilation
RUN --mount=type=cache,target=/root/.gradle/caches \
    ./gradlew nativeCompile -x test --no-daemon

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

# The binary is the entrypoint; heap configured via JAVA_TOOL_OPTIONS or env
ENTRYPOINT ["./rinha-fraud"]
