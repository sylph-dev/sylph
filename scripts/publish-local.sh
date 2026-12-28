#!/usr/bin/env bash
# Stage Maven artifacts for Sylph and optionally install them into the local
# Maven repository (~/.m2/repository) using only bash, JDK `jar`, and standard
# checksum tools (no `mvn` binary required).
#
# Usage:
#   ./scripts/publish-local.sh [options] [version]
#
# Options:
#   --no-build          Skip invoking ./build.sh before staging.
#   --stage-only <dir>  Write .jar, -sources.jar, and .pom into <dir> only.
#   --repo <dir>        Target Maven repo (default: $M2_REPO or ~/.m2/repository).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GROUP_ID="io.github.sylph-dev"
GROUP_PATH="${GROUP_ID//.//}"
REPO_URL="https://github.com/sylph-dev/sylph"

DO_BUILD=1
STAGE_ONLY_DIR=""
M2_REPO="${M2_REPO:-${HOME}/.m2/repository}"
VERSION=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-build)
      DO_BUILD=0
      shift
      ;;
    --stage-only)
      STAGE_ONLY_DIR="${2:?missing directory for --stage-only}"
      shift 2
      ;;
    --repo)
      M2_REPO="${2:?missing directory for --repo}"
      shift 2
      ;;
    -h|--help)
      sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    -*)
      echo "[sylph] Unknown option: $1" >&2
      exit 2
      ;;
    *)
      if [[ -n "${VERSION}" ]]; then
        echo "[sylph] Unexpected extra argument: $1" >&2
        exit 2
      fi
      VERSION="$1"
      shift
      ;;
  esac
done

if [[ -z "${VERSION}" ]]; then
  VERSION="$(tr -d '[:space:]' < "${ROOT_DIR}/VERSION")"
fi
if [[ ! "${VERSION}" =~ ^[0-9A-Za-z._-]+$ ]]; then
  echo "[sylph] Invalid version: '${VERSION}'" >&2
  exit 2
fi

if [[ "${DO_BUILD}" -eq 1 ]]; then
  SYLPH_JAVA_RELEASE="${SYLPH_JAVA_RELEASE:-17}" "${ROOT_DIR}/build.sh"
fi

RUNTIME_JAR="${ROOT_DIR}/build/sylph.jar"
CORE_JAR="${ROOT_DIR}/build/sylph-core.jar"
API_JAR="${ROOT_DIR}/build/sylph-plugin-api.jar"
for f in "${RUNTIME_JAR}" "${CORE_JAR}" "${API_JAR}"; do
  if [[ ! -f "${f}" ]]; then
    echo "[sylph] Missing build artifact: ${f} (run ./build.sh first)" >&2
    exit 1
  fi
done

if [[ -n "$(jar tf "${RUNTIME_JAR}" | grep '^sylph/test/' || true)" ]]; then
  echo "[sylph] Refusing to stage ${RUNTIME_JAR}: contains sylph/test/ classes" >&2
  exit 1
fi

TMP_STAGE=""
SRC_TMP=""
if [[ -n "${STAGE_ONLY_DIR}" ]]; then
  STAGE_DIR="${STAGE_ONLY_DIR}"
  mkdir -p "${STAGE_DIR}"
else
  TMP_STAGE="$(mktemp -d "${TMPDIR:-/tmp}/sylph-maven-stage.XXXXXX")"
  STAGE_DIR="${TMP_STAGE}"
fi
trap '[[ -n "${TMP_STAGE}" ]] && rm -rf "${TMP_STAGE}"; [[ -n "${SRC_TMP}" ]] && rm -rf "${SRC_TMP}"' EXIT

write_pom() {
  local out="$1"
  local artifact_id="$2"
  local name="$3"
  local desc="$4"
  cat > "${out}" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>${GROUP_ID}</groupId>
  <artifactId>${artifact_id}</artifactId>
  <version>${VERSION}</version>
  <packaging>jar</packaging>
  <name>${name}</name>
  <description>${desc}</description>
  <url>${REPO_URL}</url>
  <properties>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <maven.compiler.release>17</maven.compiler.release>
  </properties>
  <developers>
    <developer>
      <id>sylph-dev</id>
      <url>https://github.com/sylph-dev</url>
    </developer>
  </developers>
  <scm>
    <connection>scm:git:${REPO_URL}.git</connection>
    <developerConnection>scm:git:ssh://git@github.com/sylph-dev/sylph.git</developerConnection>
    <url>${REPO_URL}</url>
  </scm>
  <dependencies/>
</project>
EOF
}

write_checksums() {
  local file="$1"
  if command -v md5sum >/dev/null 2>&1; then
    md5sum "${file}" | awk '{printf "%s", $1}' > "${file}.md5"
  else
    md5 -q "${file}" | tr -d '\n' > "${file}.md5"
  fi
  if command -v sha1sum >/dev/null 2>&1; then
    sha1sum "${file}" | awk '{printf "%s", $1}' > "${file}.sha1"
    sha256sum "${file}" | awk '{printf "%s", $1}' > "${file}.sha256"
  else
    shasum -a 1 "${file}" | awk '{printf "%s", $1}' > "${file}.sha1"
    shasum -a 256 "${file}" | awk '{printf "%s", $1}' > "${file}.sha256"
  fi
}

update_metadata() {
  local artifact_id="$1"
  local meta_file="${M2_REPO}/${GROUP_PATH}/${artifact_id}/maven-metadata-local.xml"
  local updated
  updated="$(date -u +%Y%m%d%H%M%S)"
  local versions=("${VERSION}")
  if [[ -f "${meta_file}" ]]; then
    while IFS= read -r v; do
      [[ -n "${v}" ]] && versions+=("${v}")
    done < <(sed -n 's/.*<version>\([^<]*\)<\/version>.*/\1/p' "${meta_file}")
  fi
  {
    echo '<?xml version="1.0" encoding="UTF-8"?>'
    echo '<metadata>'
    echo "  <groupId>${GROUP_ID}</groupId>"
    echo "  <artifactId>${artifact_id}</artifactId>"
    echo '  <versioning>'
    echo "    <release>${VERSION}</release>"
    echo '    <versions>'
    printf '%s\n' "${versions[@]}" | sort -u | while IFS= read -r v; do
      echo "      <version>${v}</version>"
    done
    echo '    </versions>'
    echo "    <lastUpdated>${updated}</lastUpdated>"
    echo '  </versioning>'
    echo '</metadata>'
  } > "${meta_file}"
}

install_artifact() {
  local artifact_id="$1"
  local dest="${M2_REPO}/${GROUP_PATH}/${artifact_id}/${VERSION}"
  mkdir -p "${dest}"
  for suffix in ".jar" "-sources.jar" ".pom"; do
    local src="${STAGE_DIR}/${artifact_id}-${VERSION}${suffix}"
    local dst="${dest}/${artifact_id}-${VERSION}${suffix}"
    cp -f "${src}" "${dst}"
    write_checksums "${dst}"
  done
  update_metadata "${artifact_id}"
  echo "[sylph] Installed ${GROUP_ID}:${artifact_id}:${VERSION} -> ${dest}"
}

# Stage main runtime artifact (sylph).
cp -f "${RUNTIME_JAR}" "${STAGE_DIR}/sylph-${VERSION}.jar"
SRC_TMP="${STAGE_DIR}/src-runtime.$$"
mkdir -p "${SRC_TMP}"
for mod in sylph-plugin-api sylph-core sylph-debug homebrew sylph-discovery sylph-agent sylph-web tools/probe; do
  cp -r "${ROOT_DIR}/${mod}/src/main/java/"* "${SRC_TMP}/"
done
if [[ -d "${ROOT_DIR}/sylph-web/src/main/resources" ]]; then
  cp -r "${ROOT_DIR}/sylph-web/src/main/resources/"* "${SRC_TMP}/"
fi
jar --create --file "${STAGE_DIR}/sylph-${VERSION}-sources.jar" -C "${SRC_TMP}" .
rm -rf "${SRC_TMP}"
write_pom "${STAGE_DIR}/sylph-${VERSION}.pom" \
  "sylph" \
  "Sylph" \
  "Deterministic pure-Java SNES emulator, agent harness, and game discovery suite."

# Stage standalone headless core artifact (sylph-core).
cp -f "${CORE_JAR}" "${STAGE_DIR}/sylph-core-${VERSION}.jar"
jar --create --file "${STAGE_DIR}/sylph-core-${VERSION}-sources.jar" \
  -C "${ROOT_DIR}/sylph-core/src/main/java" sylph/core
write_pom "${STAGE_DIR}/sylph-core-${VERSION}.pom" \
  "sylph-core" \
  "Sylph Core" \
  "Standalone headless deterministic pure-Java 17 SNES emulation core (java.base only)."

# Stage plugin API artifact (sylph-plugin-api).
cp -f "${API_JAR}" "${STAGE_DIR}/sylph-plugin-api-${VERSION}.jar"
jar --create --file "${STAGE_DIR}/sylph-plugin-api-${VERSION}-sources.jar" \
  -C "${ROOT_DIR}/sylph-plugin-api/src/main/java" sylph/plugin
write_pom "${STAGE_DIR}/sylph-plugin-api-${VERSION}.pom" \
  "sylph-plugin-api" \
  "Sylph Plugin API" \
  "Public plugin API contracts (sylph.plugin.*) for compiling Sylph plugins."

if [[ -n "${STAGE_ONLY_DIR}" ]]; then
  echo "[sylph] Staged ${GROUP_ID}:{sylph,sylph-core,sylph-plugin-api}:${VERSION} -> ${STAGE_DIR}"
  exit 0
fi

install_artifact "sylph"
install_artifact "sylph-core"
install_artifact "sylph-plugin-api"
