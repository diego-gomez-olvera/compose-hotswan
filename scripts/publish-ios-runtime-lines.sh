#!/usr/bin/env bash
#
# Designed and developed by 2026 skydoves (Jaewoong Eum)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# ---------------------------------------------------------------------------------------------------
# publish-ios-runtime-lines.sh: publish the iOS runtime for every Kotlin line, then verify it.
#
# The runtime ships once per Kotlin line (an older compiler refuses a newer klib `abi_version`), and a
# partial publish looks like a complete one. So this publishes every line or fails, then runs
# `ios-runtime-line-parity.sh`, which enumerates the lines from the plugin's own constant. Extra lines come
# from `hotswanIosExtraKotlinLines` in hotswan-ios/gradle.properties; their version qualifiers are derived.
#
# USAGE
#   scripts/publish-ios-runtime-lines.sh                    # publishToMavenLocal, every line
#   scripts/publish-ios-runtime-lines.sh --task publish     # any other publishing task
#   scripts/publish-ios-runtime-lines.sh --task publishAllPublicationsToMavenCentral \
#       -- -PRELEASE_SIGNING_ENABLED=true --no-configuration-cache      # everything after `--` is
#                                                                       # passed to every gradle call
# ---------------------------------------------------------------------------------------------------
set -uo pipefail

TASK="publishToMavenLocal"
# bash 3.2 (macOS) treats an empty "${arr[@]}" as unbound under `set -u`, hence the ${arr[@]+...} guards.
GRADLE_ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --task) TASK="${2:?--task needs a task name}"; shift 2 ;;
    --) shift; GRADLE_ARGS=("$@"); break ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IOS="$ROOT/hotswan-ios"
PROPS="$IOS/gradle.properties"

fail() { echo "❌ $1" >&2; exit 1; }

[ -x "$IOS/gradlew" ] || fail "P1 no gradlew in $IOS"
[ -f "$PROPS" ]       || fail "P1 no gradle.properties in $IOS"

BASE="$(sed -n 's/^VERSION_NAME=\(.*\)$/\1/p' "$PROPS" | head -1)"
[ -n "$BASE" ] || fail "P1 no VERSION_NAME in $PROPS"

# The plugin requests the root build's version, so both builds must agree.
ROOT_BASE="$(sed -n 's/^VERSION_NAME=\(.*\)$/\1/p' "$ROOT/gradle.properties" | head -1)"
[ "$BASE" = "$ROOT_BASE" ] || fail "P2 VERSION_NAME disagrees: hotswan-ios '$BASE' vs root '$ROOT_BASE' — the plugin would request a coordinate this publish never writes"

EXTRA="$(sed -n 's/^hotswanIosExtraKotlinLines=\(.*\)$/\1/p' "$PROPS" | head -1 | tr ',' ' ')"

echo "publishing the iOS runtime for every Kotlin line"
echo "  task    : $TASK"
echo "  version : $BASE"
echo "  extra   : ${EXTRA:-<none>}"
echo

# ── assert the bytes this line just built ─────────────────────────────────────────────────────────────
# A shared build cache can ship one line's klib under the other's coordinate. Only the published modules'
# per-target manifests are checked (`build/libs` mixes lines, and transformed metadata holds third-party
# klibs).
assert_line_abi() {
  want_abi="$1"; label="$2"; n=0
  for man in $(find "$IOS" -path '*/build/classes/kotlin/*/main/klib/*/default/manifest' 2>/dev/null); do
    mod="$(basename "$(dirname "$(dirname "$man")")")"
    case " interpreter-runtime-ios interpreter-runtime-native interpreter-runtime-compose " in
      *" $mod "*) ;; *) continue ;;
    esac
    got="$(sed -n 's/^abi_version=//p' "$man")"
    [ "$got" = "$want_abi" ] || fail "P6 $label: $mod carries abi_version='$got', expected $want_abi ($man)"
    n=$((n + 1))
  done
  # Fail closed: an empty glob would otherwise pass through the loop and report success.
  [ "$n" -ge 6 ] || fail "P6 $label: found only $n published-module klib manifests (expected >= 6)"
  echo "  ✅ abi_version=$want_abi on $n published-module klibs"
}

# ── the qualified lines go first, and the default line last ─────────────────────────────────────────
# A Maven Central publish cannot be withdrawn, so the riskier, less-exercised lines go first and abort
# before the default line is published. publish.yml uses the same order.
for KV in $EXTRA; do
  MAJOR="${KV%%.*}"; REST="${KV#*.}"; MINOR="${REST%%.*}"
  case "$MAJOR$MINOR" in
    *[!0-9]*|"") fail "P4 '$KV' in hotswanIosExtraKotlinLines is not a major.minor.patch Kotlin version" ;;
  esac
  QUAL="-kotlin$MAJOR.$MINOR"
  case "$BASE" in
    *-SNAPSHOT) LINE_VERSION="${BASE%-SNAPSHOT}${QUAL}-SNAPSHOT" ;;
    *)          LINE_VERSION="${BASE}${QUAL}" ;;
  esac
  echo
  echo "── line $MAJOR.$MINOR (built with Kotlin $KV, published as $LINE_VERSION) ──"
  ( cd "$IOS" && ./gradlew "$TASK" -PhotswanIosKotlinVersion="$KV" -PVERSION_NAME="$LINE_VERSION" \
      ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"} --console=plain ) \
    || fail "P3 the $MAJOR.$MINOR line failed to publish"
  assert_line_abi "$MAJOR.$MINOR.0" "line $MAJOR.$MINOR"
done

# ── the default line, last ────────────────────────────────────────────────────────────────────────
echo
echo "── default line (plain coordinate) ───────────────────────────────────────"
( cd "$IOS" && ./gradlew "$TASK" ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"} --console=plain ) \
  || fail "P3 the default line failed to publish"
DEF_KV="$(sed -n 's/^hotswanIosKotlinVersion=\(.*\)$/\1/p' "$PROPS" | head -1)"
DEF_MAJOR="${DEF_KV%%.*}"; DEF_REST="${DEF_KV#*.}"; DEF_MINOR="${DEF_REST%%.*}"
[ -n "$DEF_MAJOR" ] && [ -n "$DEF_MINOR" ] || fail "P4 could not read hotswanIosKotlinVersion from $PROPS"
assert_line_abi "$DEF_MAJOR.$DEF_MINOR.0" "default line"

# ── verify: the gate enumerates the lines from the plugin's constant ─────────────────────────────────
echo
echo "── parity gate ───────────────────────────────────────────────────────────"
if [ "$TASK" = "publishToMavenLocal" ]; then
  "$ROOT/scripts/ios-runtime-line-parity.sh" || fail "P5 a published line does not carry the runtime contract (see above)"
else
  echo "  skipped — the gate reads a local maven repository, and --task '$TASK' did not write one."
  echo "  Run scripts/ios-runtime-line-parity.sh --repo <dir> against wherever this published."
fi

echo
echo "✅ every Kotlin line published and verified"
