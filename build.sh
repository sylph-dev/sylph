#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="${ROOT_DIR}/build"
CLASSES_DIR="${BUILD_DIR}/classes"
TEST_CLASSES_DIR="${BUILD_DIR}/test-classes"
JAR_FILE="${BUILD_DIR}/sylph.jar"
CORE_JAR_FILE="${BUILD_DIR}/sylph-core.jar"
API_JAR_FILE="${BUILD_DIR}/sylph-plugin-api.jar"
TEST_JAR_FILE="${BUILD_DIR}/sylph-tests.jar"
SYLPH_JAVA_RELEASE="${SYLPH_JAVA_RELEASE:-17}"

rm -rf "${CLASSES_DIR}" "${TEST_CLASSES_DIR}"
mkdir -p "${CLASSES_DIR}" "${TEST_CLASSES_DIR}"

echo "[sylph] Compiling Java sources across runtime modules (--release ${SYLPH_JAVA_RELEASE})..."
MAIN_SOURCES=(
  "${ROOT_DIR}"/sylph-plugin-api/src/main/java/sylph/plugin/*.java
  "${ROOT_DIR}"/sylph-core/src/main/java/sylph/core/*.java
  "${ROOT_DIR}"/sylph-debug/src/main/java/sylph/debug/*.java
  "${ROOT_DIR}"/sylph-debug/src/main/java/sylph/debug/exec/*.java
  "${ROOT_DIR}"/homebrew/src/main/java/sylph/homebrew/*.java
  "${ROOT_DIR}"/sylph-discovery/src/main/java/sylph/discovery/*.java
  "${ROOT_DIR}"/sylph-agent/src/main/java/sylph/agent/*.java
  "${ROOT_DIR}"/sylph-agent/src/main/java/sylph/harness/*.java
  "${ROOT_DIR}"/sylph-web/src/main/java/sylph/web/*.java
  "${ROOT_DIR}"/tools/probe/src/main/java/sylph/tools/*.java
)

TEST_SOURCES=(
  "${ROOT_DIR}"/tests/src/test/java/sylph/test/*.java
)

javac --release "${SYLPH_JAVA_RELEASE}" -encoding UTF-8 -Xlint:all -d "${CLASSES_DIR}" "${MAIN_SOURCES[@]}"

if [ -d "${ROOT_DIR}/sylph-web/src/main/resources" ]; then
  cp -r "${ROOT_DIR}/sylph-web/src/main/resources/"* "${CLASSES_DIR}/"
fi
if [ -f "${ROOT_DIR}/VERSION" ]; then
  mkdir -p "${CLASSES_DIR}/sylph"
  cp -f "${ROOT_DIR}/VERSION" "${CLASSES_DIR}/sylph/VERSION"
fi

echo "[sylph] Compiling test suite (--release ${SYLPH_JAVA_RELEASE})..."
javac --release "${SYLPH_JAVA_RELEASE}" -encoding UTF-8 -Xlint:all -cp "${CLASSES_DIR}" -d "${TEST_CLASSES_DIR}" "${TEST_SOURCES[@]}"

echo "[sylph] Packaging ${JAR_FILE}..."
JAR_TMP="${JAR_FILE}.tmp.$$"
CORE_JAR_TMP="${CORE_JAR_FILE}.tmp.$$"
API_JAR_TMP="${API_JAR_FILE}.tmp.$$"
TEST_JAR_TMP="${TEST_JAR_FILE}.tmp.$$"
CORE_CHECK_DIR="${BUILD_DIR}/core-check.$$"
trap 'rm -rf "${JAR_TMP}" "${CORE_JAR_TMP}" "${API_JAR_TMP}" "${TEST_JAR_TMP}" "${CORE_CHECK_DIR}"' EXIT

# Verify sylph-core stays strictly headless (java.base only, zero desktop/HTTP/plugin dependencies).
mkdir -p "${CORE_CHECK_DIR}"
javac --limit-modules java.base -encoding UTF-8 -d "${CORE_CHECK_DIR}" \
  "${ROOT_DIR}"/sylph-core/src/main/java/sylph/core/*.java

# Runtime jar (excludes sylph/test/* so the local and published Maven jars match).
jar --create --file "${JAR_TMP}" --main-class sylph.tools.SylphMain -C "${CLASSES_DIR}" .
mv -f "${JAR_TMP}" "${JAR_FILE}"

# Standalone headless core jar (sylph.core.* + embedded VERSION; java.base only).
jar --create --file "${CORE_JAR_TMP}" -C "${CLASSES_DIR}" sylph/core -C "${CLASSES_DIR}" sylph/VERSION
mv -f "${CORE_JAR_TMP}" "${CORE_JAR_FILE}"

# API-only jar that plugins compile against (sylph.plugin.* — nothing else is visible at runtime).
jar --create --file "${API_JAR_TMP}" -C "${CLASSES_DIR}" sylph/plugin
mv -f "${API_JAR_TMP}" "${API_JAR_FILE}"

# Separate test jar used by `./sylph test` (not published).
jar --create --file "${TEST_JAR_TMP}" -C "${TEST_CLASSES_DIR}" .
mv -f "${TEST_JAR_TMP}" "${TEST_JAR_FILE}"

echo "[sylph] Build complete -> ${JAR_FILE}, ${CORE_JAR_FILE}, ${API_JAR_FILE}"
