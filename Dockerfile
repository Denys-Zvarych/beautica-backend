# ─── Stage 1: build ───────────────────────────────────────────────────────────
# Gradle is preinstalled in the image so the build never downloads the wrapper distribution:
# services.gradle.org redirects to GitHub release assets, and a slow GitHub first byte (up to 27s)
# blew the wrapper's networkTimeout=10000 and failed Railway deploys. The tag's Gradle version
# MUST match distributionUrl in gradle/wrapper/gradle-wrapper.properties (guarded by RailwayConfigTest).
# Digest pinned on purpose (multi-arch index, so linux/amd64 resolves): update it TOGETHER with the wrapper version.
FROM gradle:8.14.9-jdk21-alpine@sha256:86055155d352a434da0de8dd7705536fc7c56a27929a11ffbf70f257f1a3af61 AS builder

WORKDIR /app

# Copy build files first for layer caching (no wrapper: gradle/ holds only the wrapper, no version catalog)
COPY settings.gradle.kts build.gradle.kts ./

# Download dependencies (cached unless build files change)
RUN gradle dependencies --no-daemon --quiet

# Copy source and build
COPY src ./src
RUN gradle bootJar --no-daemon -x test

# ─── Stage 2: runtime ─────────────────────────────────────────────────────────
# Digest (multi-arch index) is compared with the tag at every backend release (phase 707 D3).
FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS runtime

WORKDIR /app

# Non-root user for security
RUN addgroup -S beautica && adduser -S beautica -G beautica
USER beautica

COPY --from=builder /app/build/libs/*.jar app.jar

EXPOSE 8080

# IMPORTANT: Do NOT change the GC flags below without a Railway plan upgrade.
# History: ZGC was tried twice (Phase 9 and Phase 12 audit) and caused a silent OOM crash-loop
# on a 512 MB Railway container in both cases — fixed by 32a3799, re-introduced by Phase 12.
# SerialGC + explicit heap cap proved stable under that old 512 MB assumption and is kept; the
# Phase 367 memory budget below supersedes the 512 MB premise (Hobby has no 512 MB cap).
# Memory budget (phase 757 D13): heap 512m + metaspace <=256m + code cache <=64m + about 40m for thread
# stacks = about 870 MB, about 1 030 MB with every thread stack full, plus direct buffers and GC/native
# overhead. The ceilings are MAXIMA, not reservations; Railway has no 512 MB cap on this plan
# (docs.railway.com/pricing/plans) and bills the memory really used.
# Why 512m: with 256m, two dated and two cold undated searches at the candidate cap filled the heap
# (20 to 23 full collections). -Xms512m equals -Xmx512m, so the young generation has its full size from the
# start and the heap never resizes (with -Xms256m one of 12 load rounds missed its time limit). The process
# therefore stays near that level when idle too.
# Metaspace (measured 2026-12-29 on Boot 4.2.1 after load: 155 MiB used, 159 MiB committed; R2, Sentry and
# FCM not included) has ample headroom. MaxMetaspaceSize is deliberately NOT lowered; do not go below 192m
# without a new measurement. The service needs a memory limit of 1.5 GB or more.
ENTRYPOINT ["java", \
  "-XX:+UseSerialGC", \
  "-XX:+ExitOnOutOfMemoryError", \
  "-Xms512m", \
  "-Xmx512m", \
  "-XX:MaxMetaspaceSize=256m", \
  "-XX:ReservedCodeCacheSize=64m", \
  "-Djava.security.egd=file:/dev/./urandom", \
  "-jar", "app.jar"]
