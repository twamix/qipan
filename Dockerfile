# 陪练棋盘 Web 版：单容器（Java 后端 + KataGo B10 + Rapfi）
# 首次 build 要从源码编译 KataGo Eigen CPU 版（官方无 linux arm64 预编译），
# 4 核机器预计十几分钟，属正常现象；之后有缓存层，重建很快。
ARG KATAGO_TAG=v1.16.4
ARG UPSTREAM_COMMIT=352b548db156968cbb7c6c270901361e7f2c5166

FROM debian:bookworm-slim AS builder
ARG KATAGO_TAG
ARG UPSTREAM_COMMIT
ARG TARGETARCH
RUN apt-get update && apt-get install -y --no-install-recommends \
      git cmake g++ make libeigen3-dev zlib1g-dev libzip-dev \
      default-jdk-headless curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# --- KataGo Eigen CPU 版（arm64 不加 AVX2，amd64 加） ---
RUN git clone --depth 1 --branch ${KATAGO_TAG} https://github.com/lightvector/KataGo.git /src/katago \
    && cd /src/katago/cpp \
    && if [ "$TARGETARCH" = "amd64" ]; then AVX="-DUSE_AVX2=1"; else AVX=""; fi \
    && cmake -S . -B build -DCMAKE_BUILD_TYPE=Release -DUSE_BACKEND=EIGEN -DNO_GIT_REVISION=1 $AVX \
    && cmake --build build -j"$(nproc)" \
    && cp build/katago /usr/local/bin/katago \
    && /usr/local/bin/katago version

# --- B10 权重（只下这一档，约 14MB）+ Rapfi arm64 二进制（amd64 无则跳过，后端自动降级内置 AI） ---
RUN mkdir -p /engines \
    && curl -fL --retry 3 -o /engines/model_b10c128.txt.gz \
       "https://raw.githubusercontent.com/yezitotempeace/peilian-qipan/${UPSTREAM_COMMIT}/assets/model_b10c128.txt.gz" \
    && test "$(stat -c%s /engines/model_b10c128.txt.gz)" -gt 10000000 \
    && if [ "$TARGETARCH" = "arm64" ]; then \
         curl -fL --retry 3 -o /engines/pbrain-rapfi \
           "https://raw.githubusercontent.com/yezitotempeace/peilian-qipan/${UPSTREAM_COMMIT}/tools/rapfi/pbrain-rapfi-linux-aarch64" \
         && chmod +x /engines/pbrain-rapfi; \
       else echo "非 arm64：跳过 Rapfi，五子棋走内置 AI"; fi

# --- Java 后端（零第三方依赖） ---
WORKDIR /build
COPY src ./src
RUN mkdir -p classes \
    && javac -encoding UTF-8 --release 17 -d classes $(find src -name '*.java') \
    && jar --create --file /app.jar --main-class web.Server -C classes .

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
      default-jre-headless libzip4 zlib1g curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --home /app --shell /usr/sbin/nologin qipan
WORKDIR /app
COPY --from=builder /usr/local/bin/katago /app/engines/katago
COPY --from=builder /engines/ /app/engines/
COPY --from=builder /app.jar /app/app.jar
COPY web ./web
COPY config ./config
COPY LICENSE THIRD-PARTY-NOTICES.md ./
COPY licenses ./licenses
RUN chown -R qipan:qipan /app
USER qipan
ENV PORT=8790 WEB_DIR=/app/web \
    KATAGO_BIN=/app/engines/katago \
    KATAGO_MODEL=/app/engines/model_b10c128.txt.gz \
    KATAGO_CONFIG=/app/config/katago-gtp.cfg \
    RAPFI_BIN=/app/engines/pbrain-rapfi \
    JAVA_TOOL_OPTIONS="-Xmx512m"
EXPOSE 8790
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s \
  CMD curl -fs http://127.0.0.1:8790/health || exit 1
CMD ["java", "-jar", "/app/app.jar"]
