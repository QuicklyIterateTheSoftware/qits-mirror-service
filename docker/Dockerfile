# qits-platform-mirror as a GraalVM-native container IMAGE — the same shape as qits-artifacts',
# qits-platform-dns' and qits-gateway's docker/Dockerfile: a Mandrel builder stage compiles the
# binary, a minimal runtime stage carries only it.
#
# This file is not how the binary is built; it is how the binary is SHIPPED. `.sdkmanrc` names a
# GraalVM (25.0.2-graalce), so `sdk env && ./mvnw verify -Dnative` produces
# `target/qits-platform-mirror` locally with no container involved. What this adds is the image
# around it — and a way for a machine with no GraalVM (a CI runner, a laptop on a plain OpenJDK) to
# get a binary at all, since the builder stage brings its own native-image.
#
# Build from the repo root:
#
#     docker build \
#       --build-arg QITS_DOMAIN=wohlben.eu \
#       --secret id=qits-client-id,env=QITS_MAVEN_AUTH_USR \
#       --secret id=qits-client-secret,env=QITS_MAVEN_AUTH_PSW \
#       -t qits/platform-mirror:latest -f docker/Dockerfile .
#
# A CREDENTIAL IS REQUIRED and neither host has a workable anonymous default. This repository is ONE
# application over two library repositories: qits-blobstore and
# qits-registries-{common,npm,maven,oci} are jars published to the platform's own Maven repository
# (registry.qits.$QITS_DOMAIN) and available from nowhere else — not Maven Central, and not the
# builder container's empty ~/.m2. The registry is a public host, reachable from a RUN step like any
# other address, but it answers 401 without the commissioned client.
#
# A MIRROR MUST NOT BUILD THROUGH ITSELF. Every registry address in this file is qits-artifacts' —
# the Maven repository above, and the two FROM lines below — so this service's first deploy, and
# every later one, is independent of whether this service is up. Maven Central is dialled directly
# (QITS_MAVEN_CENTRAL_URL stays empty, below) for the same reason: this service IS the Central cache,
# so a deployment being replaced must not be asked to proxy its own replacement's build. Do not
# repoint either address at this deployment's own published port when the cutover moves the
# third-party namespaces here.
#
# --- this image does NOT run with an empty environment, and that is not a packaging bug ------------
# `docker run --rm qits/platform-mirror:latest` dies before the HTTP listener, at Flyway, because
# this service ships its datasource as the platform's generic resource contract and nothing resolves
# it:
#
#   quarkus.datasource.mirror.jdbc.url=${QITS_RESOURCE_DB_URL}
#   quarkus.datasource.mirror.username=${QITS_RESOURCE_DB_USERNAME}
#   quarkus.datasource.mirror.password=${QITS_RESOURCE_DB_PASSWORD}
#
# THAT IS THE DESIGN AND A FALLBACK IS NOT A FIX. A cache that invented an empty store would answer
# every lookup as a miss and refetch the internet on every build, healthily, forever. The refusal is
# what turns that into a visible failure.
#
# ON THE PLATFORM NOBODY SETS THESE BY HAND. This repository's .config/qits/deployments.yml carries
# `resources: postgresql:db`; qits-deployments creates the role and the database `qits_platform_mirror`
# on the tier's postgres before the successor container starts and injects all three variables.
#
# THAT DATABASE IS THE WHOLE OF THIS CONTAINER'S STATE. Cached tarballs, jars and layers are chunk
# rows beside the identity rows that name them (V2__blob_tables.sql, and
# qits.artifacts.blobs-datasource=mirror), so there is NO blobs directory and NO volume to mount. A
# restart loses only whatever fetch was in flight; the cache re-warms itself on the next miss,
# because re-fetching from upstream is what a pull-through cache does.
#
#   docker run -p 127.0.0.1:8082:8080 \
#     -e QITS_RESOURCE_DB_URL=jdbc:postgresql://some-postgres:5432/qits_platform_mirror \
#     -e QITS_RESOURCE_DB_USERNAME=... -e QITS_RESOURCE_DB_PASSWORD=... \
#     qits/platform-mirror:latest
#
# THE PUBLISHED HOST PORT IS NOT OPTIONAL FOR THIS SERVICE, unlike its siblings. Its clients are not
# on qits-net: dockerd resolves no qits-net name, so a `registry-mirrors` entry has to be a host
# address, and `/v2` behind the gateway is already qits-artifacts' entry. The loopback bind is
# deliberate — this is an unauthenticated cache and nothing outside the host should reach it.
#
# --- stage `build`: native-compile ----------------------------------------------------------------
# The builder JDK MUST be 25: native-image cannot read bytecode newer than its own JDK, and this
# project targets release 25.
#
# `mirror.qits.$QITS_DOMAIN/quay/…` is the platform's pull-through mirror of quay.io: the first
# build fetches the image from upstream and caches it, every later build is served from local disk.
# The tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when quay
# moves it.
#
# QITS_DOMAIN is the platform's public domain; release recipes pass --opt build-arg:QITS_DOMAIN.
# Declared globally (above the first FROM) so every FROM line in this file can read it.
ARG QITS_DOMAIN=wohlben.eu
FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
USER root
WORKDIR /src

# Fetch the Maven distribution first, keyed only on the wrapper files, so a source-only change does
# not re-download it.
COPY mvnw .
COPY .mvn/ .mvn/
RUN ./mvnw --version

# One module, so this is the module. `.dockerignore` is what keeps the copy cheap and stops a stale
# target/ shadowing what this stage compiles.
COPY . .

# -Dnative flips quarkus.native.enabled through the `native` profile in pom.xml. Cap native-image RAM
# so the build is deterministic on small machines.
#
# Tests are skipped because `./mvnw verify` on a clone is their gate (README.md) and re-running them
# here proves the same thing more slowly — they spawn a real postgres child process, which this stage
# is not the right place to arrange.
#
# `-s .qits-maven-settings.xml` is what lets the `qits-maven` repository be resolved at all: an
# exact repository-id mirror is how the derived URL below reaches the pom's `qits-maven` repository.
#
# The platform's hosted Maven, https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven, derived
# below from one ARG — the public domain. `.qits-maven-settings.xml` mirrors it onto the pom's
# `qits-maven` repository id.
ARG QITS_DOMAIN=wohlben.eu
ARG QITS_MAVEN_REPOSITORY_URL
ARG QITS_MAVEN_CENTRAL_URL
#
# --- and where Maven Central is mirrored, when it is ----------------------------------------------
# A MIRROR MUST NOT BUILD THROUGH ITSELF (see the header): this service IS the Central cache, so
# unlike every other repository's Dockerfile this one does NOT derive QITS_MAVEN_CENTRAL_URL from
# QITS_DOMAIN. It stays its own ARG, EMPTY by default, which means direct Maven Central.
# `.qits-maven-settings.xml` activates its central-proxy profile only on a non-empty value, so a
# bootstrap or hand build that passes nothing resolves exactly as it always did, and the release
# recipe passes a literal empty string for the same reason.
ARG QITS_MAVEN_CENTRAL_URL=
ENV QITS_MAVEN_CENTRAL_URL=$QITS_MAVEN_CENTRAL_URL
#
# --- and how Maven authenticates ------------------------------------------------------------------
# The hosted registry answers 401 anonymously, so every build that resolves through it needs a
# credential. The two secret mounts put the CI run's commissioned client into THIS `RUN`'s
# environment and nowhere else — not a layer, not the image history. That is why they are not build
# args: this image is pullable, and a build arg is recorded where anyone who pulls it can read it.
# `.qits-maven-settings.xml` reads the two variables as the `qits-maven-network` server.
#
# Absent secrets leave both variables empty — so a hand build without them still starts, and fails
# at the first 401 with Maven naming the host. Pass your own client to build by hand:
# `--secret id=qits-client-id,env=… --secret id=qits-client-secret,env=…`.
#
# FILE FORM (`/run/secrets/<id>`, read into the command's own environment below), never the `env=`
# mount form these two lines used to carry. `env=` needs a dockerfile frontend the BUILDER chooses,
# and since the builds moved to the platform's buildkitd the frontend is the builder's to pick, not
# this file's; the bare file mount is served identically by every frontend version.
#
# --- the Maven cache (qits-3025) ------------------------------------------------------------------
# Downloads are kept between builds in a cache mount, so a build fetches only what is new. The local
# repository is SPLIT: downloads go to `repository/cached/` (the mount, shared by every build on the
# node) and anything this build installs goes to `repository/installed/`, which is not mounted and
# is thrown away with the layer. So nothing a build installs can reach the shared cache.
# Builds on one node use the mount at the same time, so the resolver takes file locks, kept inside
# the mount so that all builds see the same lock files. Timeouts are in `.mvn/maven.config`.
# Temporary: the shared cache goes when the node Maven mirror lands (qits-3004); removal is qits-3027.
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    --mount=type=cache,id=qits-maven-cached,target=/root/.m2/repository/cached \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven}"; \
    export QITS_MAVEN_CENTRAL_URL="${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$QITS_DOMAIN/mirror/maven/central}"; \
    for url in "$QITS_MAVEN_REPOSITORY_URL" "$QITS_MAVEN_CENTRAL_URL"; do \
      host=; \
      case "$url" in https://*) host=${url#https://}; host=${host%%/*}; host=${host%:[0-9]*} ;; esac; \
      case "$host" in \
        *[!A-Za-z0-9.-]* | "") QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
        *.qits."$QITS_DOMAIN") ;; \
        *) QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
      esac; \
    done; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false \
      package -Dnative -DskipTests \
      -Dqits.maven.repository.url="$QITS_MAVEN_REPOSITORY_URL" \
      -Daether.enhancedLocalRepository.split=true \
      -Daether.enhancedLocalRepository.splitRemoteRepository=true \
      -Daether.syncContext.named.factory=file-lock \
      -Daether.syncContext.named.nameMapper=file-gav \
      -Daether.syncContext.named.basedir.locksDir=/root/.m2/repository/cached/.locks \
      -Dquarkus.native.native-image-xmx=4g
# cyclonedx.skipNotDeployed=false is LOAD-BEARING, measured on qits-artifacts-service's first SBOM
# release (2026.902.45658): a module that skips maven-deploy — this one does, it ships as this image
# and not as a jar — is SKIPPED by the plugin by default, with a green build and one INFO line. The
# sbom stage's COPY then fails on a file nothing wrote. The property spelling matters too: the bare
# -DskipNotDeployed=false is silently ignored; only the cyclonedx.-prefixed one reaches the plugin.

# --- sbom -----------------------------------------------------------------------------------------
# This repository's CycloneDX document, exported so the release step can PUT it to the platform's
# SBOM store. One module, so it is at target/ and not service/target/, the same asymmetry the
# binary's COPY below carries. A stage rather than a layer of the runtime image, and BEFORE the
# runtime stage on purpose: the last stage is what a plain `docker build` builds, and that must stay
# the image. The release step reaches this one with `--target sbom --output type=local` using the
# SAME args and secrets as the image build, so every layer above is a cache hit and the export costs
# seconds. `makeBom` rides on the mvnw invocation above rather than a second one, for the same cache
# reason — one RUN, one layer, one truth.
FROM scratch AS sbom
COPY --from=build /src/target/sbom.json /sbom.json

# --- runtime --------------------------------------------------------------------------------------
# `mirror.qits.$QITS_DOMAIN/redhat/…` is the same mirror, pointed at registry.access.redhat.com.
FROM mirror.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
WORKDIR /work

# Nothing is installed here. This service fetches over HTTP, hashes bytes and writes rows; it shells
# out to nothing at all. A package added here is a package on a host serving anonymous reads.
#
# `quarkus.package.output-name` names the binary `qits-platform-mirror` (no -runner suffix), so the
# process is identifiable in `ps` / `docker top`. One module, so it is at target/ and not
# service/target/.
COPY --from=build --chown=1001:root /src/target/qits-platform-mirror /work/qits-platform-mirror
RUN chmod +x /work/qits-platform-mirror

# NO /data AND NO VOLUME. This image used to own a mount point for the blob files; blob bytes are
# PostgreSQL rows now, so the container writes nothing it needs to keep and there is nothing to
# mount. A deployment that still mounts the old volume is carrying dead bytes.
#
# Nothing is named here either: no QUARKUS_DATASOURCE_*. The database belongs to the deployment, and
# this image refuses to start until a deployment says where it is.

# One port for all of it — /artifacts/npm/**, /artifacts/maven/**, /v2/**, /mirror/api/** and
# /mirror/q/** are five route stacks in one process, not five listeners. 443 serves the same routes
# over TLS, only with `tls: wildcard` (qits-3259). uid 1001 can bind it: Docker sets
# net.ipv4.ip_unprivileged_port_start=0 in the container's network namespace.
EXPOSE 8080 443
USER 1001

# Quarkus binds 127.0.0.1 outside dev mode, which inside a container means nothing can reach it —
# not the published host port, not a peer on qits-net.
ENTRYPOINT ["/work/qits-platform-mirror", "-Dquarkus.http.host=0.0.0.0"]
