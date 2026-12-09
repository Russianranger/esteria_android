# syntax=docker/dockerfile:1
# AzeRRothMulti build environment. Build on a native ARM64 host with the build context set to
# runtime/ (so the server runtime's pinned apt inputs are shared, not copied):
#   docker build --target build-environment -f runtime/build-environment/Dockerfile runtime
#
# It is the server runtime's exact base image and Ubuntu snapshot (runtime/server/Dockerfile,
# runtime/server/sources.lock.json) plus the compiler and the development packages of the same
# libraries, so a server compiled on the device links against what the runtime ships. The image
# is exported, normalized and shipped as a build kit; it is never run on the device as a
# container, only as a PRoot root.
FROM docker.io/library/ubuntu@sha256:19cad59657037cffa0ac9a48107019b768900ff1071140965827513ac866bd5e AS build-environment
ENV DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8
# The server runtime's snapshot and suites, binary packages only (no source indexes to fetch).
COPY build-environment/ubuntu.sources /etc/apt/sources.list.d/ubuntu.sources
COPY server/inrelease.SHA256SUMS server/mysql-binaries.SHA256SUMS build-environment/packages.txt build-environment/azm-nonet.c \
     build-environment/prefetch.sh build-environment/fetch-one.sh /opt/azm-build-environment/
RUN --mount=type=secret,id=build_ca,required=true,mode=0444 \
    test "$(dpkg --print-architecture)" = arm64 \
    && printf '%s\n' '#!/bin/sh' 'exit 101' > /usr/sbin/policy-rc.d \
    && chmod 755 /usr/sbin/policy-rc.d \
    && ok=0 \
    && for attempt in 1 2 3 4 5; do \
         apt-get -o Acquire::Retries=5 -o Acquire::Languages=none -o Acquire::PDiffs=false \
           -o Acquire::https::CaInfo=/run/secrets/build_ca update \
         && (cd /var/lib/apt/lists && sha256sum --check /opt/azm-build-environment/inrelease.SHA256SUMS) \
         && { ok=1; break; }; \
         echo "Snapshot indexes incomplete (attempt $attempt); retrying"; sleep 30; \
       done \
    && test "$ok" = 1 \
    && sh /opt/azm-build-environment/prefetch.sh /run/secrets/build_ca $(grep -v '^#' /opt/azm-build-environment/packages.txt) \
    && (cd /var/cache/apt/archives && grep ' libmysqlclient21_' /opt/azm-build-environment/mysql-binaries.SHA256SUMS | sha256sum --check) \
    && apt-get -o Acquire::Retries=5 -o Acquire::https::CaInfo=/run/secrets/build_ca dist-upgrade -y --no-install-recommends \
    && apt-get -o Acquire::Retries=5 -o Acquire::https::CaInfo=/run/secrets/build_ca install -y --no-install-recommends \
       $(grep -v '^#' /opt/azm-build-environment/packages.txt) \
    && test "$(dpkg-query -W -f '${Version}' libmysqlclient21)" = 8.0.46-0ubuntu0.24.04.4 \
    && test "$(dpkg-query -W -f '${Version}' libmysqlclient-dev)" = 8.0.46-0ubuntu0.24.04.4 \
    && for tool in flock patch cmake ninja gcc g++ readelf sha256sum tar sed find; do command -v "$tool" || exit 1; done \
    && mkdir -p /usr/lib/azm /usr/share/doc/azm-nonet \
    && gcc -shared -fPIC -O2 -Wall -Wextra -Werror -o /usr/lib/azm/azm-nonet.so /opt/azm-build-environment/azm-nonet.c -ldl \
    && cp /opt/azm-build-environment/azm-nonet.c /usr/share/doc/azm-nonet/ \
    && mkdir -p /etc/azerrothmulti \
    && printf '%s\n' '{"formatVersion": 1, "scope": "azerrothmulti-build-environment", "architecture": "arm64",' \
       ' "baseImage": "docker.io/library/ubuntu@sha256:19cad59657037cffa0ac9a48107019b768900ff1071140965827513ac866bd5e",' \
       ' "snapshot": "20261029T000000Z", "networkDuringBuilds": false}' > /etc/azerrothmulti/build-environment.json \
    && apt-get clean \
    && rm -rf /var/lib/apt/lists/* /opt/azm-build-environment
CMD ["/usr/bin/cmake", "--version"]
