# syntax=docker/dockerfile:1.4
# Multi-stage Dockerfile for Fukuii Ethereum Client
# Stage 0: fukuii's native library (native/crypto), for the platform the image is built on. bookworm's glibc is older than
# the runtime image's, so the library loads there. The version is the one in native/crypto/rust-toolchain.toml.
FROM rust:1.93.0-bookworm AS native-crypto
WORKDIR /native
COPY native/crypto/ ./
RUN cargo build --release --locked && \
    mkdir -p "/out/linux-$(uname -m)" && \
    cp target/release/libfukuii_crypto.so "/out/linux-$(uname -m)/"

# Stage 1: Build stage using full JDK
FROM eclipse-temurin:25.0.5.1_2-jdk-noble AS builder

# Install required build tools (gnupg2 is for the sbt apt fallback below)
RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    apt-get update && \
    apt-get install -y --no-install-recommends \
        curl \
        git \
        gnupg2 \
        ca-certificates \
        unzip

# sbt (B-927): the GitHub release tarball of the version in project/build.properties, as
# .github/actions/setup-sbt and release.yml install it. The 1.x tarball bundles bin/sbt-launch.jar, so sbt never
# downloads its launcher. The apt package (repo.scala-sbt.org, runner 2.x) does not bundle it: on a cache miss its
# runner fetches sbt-launch and its .sha1 from repo1.maven.org once, with no retry and an unchecked status, and a
# Maven Central 429 fails the build as "shasum mismatch". apt is the fallback for a GitHub outage only, and then that
# risk is back. project/build.properties is bind-mounted, not copied: this layer is rebuilt when the file changes (an
# sbt bump) and the file stays out of the image. The build context must be the repository root.
RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    --mount=type=bind,source=project/build.properties,target=/tmp/sbt-build.properties \
    set -eu; \
    v="$(sed -n 's/^[[:space:]]*sbt\.version[[:space:]]*=[[:space:]]*\([0-9A-Za-z.-]*\)[[:space:]]*$/\1/p' /tmp/sbt-build.properties)"; \
    test -n "$v" || { echo "no sbt.version in project/build.properties" >&2; exit 1; }; \
    if curl -L --fail --retry 5 --retry-delay 5 --retry-all-errors \
            -o /tmp/sbt.tgz "https://github.com/sbt/sbt/releases/download/v${v}/sbt-${v}.tgz" \
        && tar xzf /tmp/sbt.tgz --no-same-owner -C /opt \
        && test -f /opt/sbt/bin/sbt-launch.jar; then \
        rm -f /opt/sbt/bin/sbt.bat /opt/sbt/bin/sbtn-*-apple-darwin /opt/sbt/bin/sbtn-*-win32.exe; \
        ln -sf /opt/sbt/bin/sbt /usr/local/bin/sbt; \
        echo "sbt ${v} installed from the GitHub release"; \
    else \
        echo "WARNING: GitHub release download of sbt ${v} failed; falling back to repo.scala-sbt.org" >&2; \
        rm -rf /opt/sbt; \
        curl -fsSL --retry 3 -o /tmp/sbt-archive-key.asc \
            "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x2EE0EA64E40A89B84B2DF73499E82A75642AC823"; \
        gpg --batch --yes --dearmor -o /usr/share/keyrings/sbt-archive-keyring.gpg /tmp/sbt-archive-key.asc; \
        echo "deb [signed-by=/usr/share/keyrings/sbt-archive-keyring.gpg] https://repo.scala-sbt.org/scalasbt/debian all main" \
            > /etc/apt/sources.list.d/sbt.list; \
        apt-get update -o Acquire::Retries=3; \
        apt-get install -y sbt; \
    fi; \
    rm -f /tmp/sbt.tgz /tmp/sbt-archive-key.asc; \
    command -v sbt; \
    sbt --script-version

# Set up build environment
WORKDIR /build

# Create SBT cache directories with proper permissions
# Also set HOME explicitly to ensure SBT uses the correct paths
RUN mkdir -p /root/.cache/sbt /root/.ivy2 /root/.sbt && \
    chmod -R 755 /root/.cache /root/.ivy2 /root/.sbt
ENV HOME=/root
ENV SBT_OPTS="-Dsbt.global.base=/root/.sbt -Dsbt.ivy.home=/root/.ivy2 -Dsbt.boot.directory=/root/.sbt/boot"

# Copy dependency files first for better caching
COPY build.sbt version.sbt .jvmopts ./
COPY project/ ./project/

# Pre-download dependencies (cached layer)
# sbt-retry (scripts/ci/sbt-retry.sh, bind-mounted, not copied into the image) runs sbt again only when it failed to
# download something: Maven Central's 429s failed image builds on a cold cache (B-990). A compile or test failure is not
# retried. The build context must be the repository root.
RUN --mount=type=cache,target=/root/.ivy2 \
    --mount=type=cache,target=/root/.sbt \
    --mount=type=cache,target=/root/.cache \
    --mount=type=bind,source=scripts/ci/sbt-retry.sh,target=/usr/local/bin/sbt-retry \
    sbt-retry update

# Copy source code
COPY . /build
# sbt puts what is in dist into the jar (build.sbt)
COPY --from=native-crypto /out/ ./native/crypto/dist/

# Build distribution AND fat assembly JAR in a single sbt invocation so they
# share the compile cache and JVM startup. The dist gives us the launcher
# script + dependency JARs; the assembly JAR is what compose files and the
# hive adapter run via `java -jar`.
# Note: Submodules are already initialized by the GitHub Actions checkout step
# or should be initialized manually before building (git submodule update --init --recursive)
RUN --mount=type=cache,target=/root/.ivy2 \
    --mount=type=cache,target=/root/.sbt \
    --mount=type=cache,target=/root/.cache \
    --mount=type=bind,source=scripts/ci/sbt-retry.sh,target=/usr/local/bin/sbt-retry \
    sbt-retry "assembly; dist"

# The version comes from git (scripts/version/version.sh), so the context needs .git with full history. A workflow that
# publishes passes the version it announces, and an image that turned out as another one is not built.
ARG EXPECTED_VERSION=
RUN if [ -n "$EXPECTED_VERSION" ] && [ ! -f "target/universal/fukuii-$EXPECTED_VERSION.zip" ]; then \
        echo "ERROR: this build is not fukuii $EXPECTED_VERSION:" >&2; ls target/universal >&2; exit 1; \
    fi

# Extract the distribution zip and drop the assembly JAR alongside the dist
# libs so the runtime stage has both layouts available under /fukuii-dist.
RUN cd target/universal && \
    DIST_FILE=$(ls fukuii-*.zip | head -1) && \
    unzip "$DIST_FILE" && \
    DIST_DIR=$(ls -d fukuii-*/ | head -1) && \
    mv "$DIST_DIR" /fukuii-dist && \
    cp /build/target/scala-*/fukuii-assembly-*.jar /fukuii-dist/lib/

# Stage 2: Runtime stage using slim JRE
FROM eclipse-temurin:25.0.5.1_2-jre-noble

# OCI labels for container metadata
LABEL org.opencontainers.image.title="Fukuii Ethereum Client"
LABEL org.opencontainers.image.description="Fukuii - A Scala-based Ethereum Classic client"
LABEL org.opencontainers.image.vendor="Chippr Robotics LLC"
LABEL org.opencontainers.image.licenses="Apache-2.0"
LABEL org.opencontainers.image.source="https://github.com/chippr-robotics/fukuii"
LABEL org.opencontainers.image.documentation="https://github.com/chippr-robotics/fukuii/blob/main/docs/deployment/docker.md"

# Create non-root user without hard-coding uid/gid (base image may already use 1000)
RUN groupadd -r fukuii && \
    useradd -r -g fukuii --home-dir=/home/fukuii --shell=/bin/bash fukuii && \
    mkdir -p /home/fukuii /app/data /app/conf && \
    chown -R fukuii:fukuii /home/fukuii /app

# Copy application from builder
COPY --from=builder --chown=fukuii:fukuii /fukuii-dist /app/fukuii

# Copy default configuration files to /app/conf for easy user override
# Users can mount their own config files at /app/conf to override defaults
COPY --from=builder --chown=fukuii:fukuii /fukuii-dist/conf /app/conf

# Stable, version-agnostic symlink for the assembly JAR. Compose files,
# hive adapters, and any other consumer should reference this path —
# never the versioned filename — so a version bump doesn't require a
# coordinated edit across every downstream config.
RUN cd /app/fukuii/lib && \
    ln -sf "$(ls fukuii-assembly-*.jar | head -1)" fukuii-assembly.jar && \
    basename "$(readlink -f fukuii-assembly.jar)" \
      | sed -E 's/^fukuii-assembly-(.*)\.jar$/fukuii-\1/' > /version.txt

# Healthcheck: the process, then JSON-RPC at FUKUII_HEALTH_URL, https and a client certificate included
# (docker/scripts/healthcheck.sh; spec 030 S11, B-149)
COPY --chmod=755 docker/scripts/healthcheck.sh /usr/local/bin/healthcheck.sh

# Install curl for healthcheck (minimal overhead)
RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    apt-get update && \
    apt-get install -y --no-install-recommends curl procps

# Switch to non-root user
USER fukuii
WORKDIR /app

# Set up environment
# Read by conf/base/fukuii.conf (datadir). A datadir set in a mounted conf still wins.
# JSON-RPC stays on the container's loopback: a plaintext listener on 0.0.0.0 refuses the start unless it
# has tls.enabled or allow-insecure-bind (spec 030, docs/runbooks/tls-operations.md). To publish RPC, set
# FUKUII_RPC_INTERFACE=0.0.0.0 (read by network.conf) together with one of those in the conf.
ENV FUKUII_DATADIR=/app/data
# Not read by fukuii; kept for scripts that may reference it.
ENV FUKUII_DATA_DIR=/app/data
ENV FUKUII_CONF_DIR=/app/conf
# JDK-8385993: C2 ReduceAllocationMerges can silently miscompile field reads on
# JDK 23+ (fixed in JDK 28). JDK_JAVA_OPTIONS is read by every `java` launch in
# this container, including composes that override the entrypoint, and leaves
# JAVA_TOOL_OPTIONS free for operators. Side effect: java prints
# "NOTE: Picked up JDK_JAVA_OPTIONS: ..." on stderr at startup.
# CVE-2026-114938: the x86-64 Base64 decode intrinsic can be driven to memory
# corruption by crafted input. The pinned base image carries the fix; disabling
# the intrinsic also covers a host or image still on an affected JDK. Remove once
# no supported JDK predates 25.0.5.1 / 21.0.13.1.
# B-125: --sun-misc-unsafe-memory-access=allow stops JDK 24+ printing its
# sun.misc.Unsafe warning (Scala 3 lazy vals) over the TUI's first frame. This
# image's JDK is 25; JDK 22 and older would refuse the flag.
# TrimNativeHeapInterval: every 5 minutes the JVM gives memory that native code (RocksDB, the crypto libraries) has
# freed back to the system. glibc keeps it otherwise, and a node outgrew its container limit by it (B-1291).
ENV JDK_JAVA_OPTIONS="-XX:TrimNativeHeapInterval=300000 -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -XX:DisableIntrinsic=_base64_decodeBlock --sun-misc-unsafe-memory-access=allow"

# Expose default ports (conf/base/network.conf)
# 8546: JSON-RPC HTTP (also /health, /readiness, /buildinfo)
# 8552: JSON-RPC WebSocket (off unless network.rpc.ws.enabled = true)
# 30303: P2P (TCP) and discovery (UDP)
EXPOSE 8546 8552 30303/tcp 30303/udp

# Configure volumes for persistent data
VOLUME ["/app/data", "/app/conf"]

# Add healthcheck
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD ["/usr/local/bin/healthcheck.sh"]

# Set entrypoint to the fukuii binary
# Uses network-specific config file (etc.conf for Ethereum Classic mainnet)
ENTRYPOINT ["/app/fukuii/bin/fukuii"]
CMD ["-Dconfig.file=/app/conf/etc.conf", "-Dlogback.configurationFile=/app/conf/logback.xml"]