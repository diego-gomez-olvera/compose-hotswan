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
# ios-runtime-line-parity.sh: every published iOS runtime line must declare the symbols the compiler
# resolves from it.
#
# The iOS runtime is published once per Kotlin line. If a contract symbol changes and one line is not
# republished, that line's consumers silently lose instant reload. This dumps each published KLIB's ABI and
# requires the contract symbols. Lines, version, symbols and savers are all derived from the sources
# (InterpreterCompilerGradlePlugin.kt, gradle.properties, ReloadableAdapterInjector.kt,
# RememberSaveablePromoter.kt), so nothing here needs editing when they change.
#
# Fails closed with an error code whenever it cannot tell:
#   E1 no lines enumerated          E2 no contract symbols enumerated
#   E3 a line's KLIB is missing     E4 no usable `klib` tool / an empty ABI dump
#   E5 a contract symbol is absent from a line's ABI
#   E6 a line's KLIB carries an abi_version its coordinate does not promise
#
# USAGE
#   scripts/ios-runtime-line-parity.sh                 # checks ~/.m2/repository
#   scripts/ios-runtime-line-parity.sh --repo <dir>    # checks another maven repo layout
#   scripts/ios-runtime-line-parity.sh --version <v>   # checks the lines of base version <v> instead of
#                                                      # VERSION_NAME (e.g. a dev version between releases)
# ---------------------------------------------------------------------------------------------------
set -uo pipefail

REPO="${HOME}/.m2/repository"
BASE_OVERRIDE=""
while [ $# -gt 0 ]; do
  case "$1" in
    --repo) REPO="${2:?--repo needs a directory}"; shift 2 ;;
    --version) BASE_OVERRIDE="${2:?--version needs a base version}"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PLUGIN_KT="$ROOT/interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"
INJECTOR_KT="$ROOT/interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/ReloadableAdapterInjector.kt"
# The promote pass resolves its `Saver` factories from the hotswan-ios runtime by name and silently skips
# promotion when one is missing, so they are checked too (they live in a different artifact).
PROMOTER_KT="$ROOT/interpreter-compiler-pre/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/pre/RememberSaveablePromoter.kt"
GROUP_PATH="com/github/skydoves/compose/hotswan"
# `HotSwanBlocks` lives in :interpreter-runtime-compose; the savers in :interpreter-runtime-ios. Every
# published variant is checked, and listed explicitly so a new variant fails until it is added here.
ARTIFACT_BASE="interpreter-runtime-compose"
SAVER_ARTIFACT_BASE="interpreter-runtime-ios"
VARIANTS="iossimulatorarm64 iosarm64"

fail() { echo "❌ $1" >&2; exit 1; }

[ -f "$PLUGIN_KT" ]   || fail "E1 cannot read $PLUGIN_KT"
[ -f "$INJECTOR_KT" ] || fail "E2 cannot read $INJECTOR_KT"

# ── the base version ────────────────────────────────────────────────────────────────────────────────
BASE="${BASE_OVERRIDE:-$(sed -n 's/^VERSION_NAME=\(.*\)$/\1/p' "$ROOT/gradle.properties" | head -1)}"
[ -n "$BASE" ] || fail "E1 no VERSION_NAME in gradle.properties"

# The Kotlin line the plain coordinate carries.
DEF_MAJOR="$(grep -o 'MIN_IOS_RUNTIME_KOTLIN_MAJOR: Int = [0-9]*' "$PLUGIN_KT" | grep -o '[0-9]*$')"
DEF_MINOR="$(grep -o 'MIN_IOS_RUNTIME_KOTLIN_MINOR: Int = [0-9]*' "$PLUGIN_KT" | grep -o '[0-9]*$')"
[ -n "$DEF_MAJOR" ] && [ -n "$DEF_MINOR" ] || fail "E1 could not read MIN_IOS_RUNTIME_KOTLIN_MAJOR/MINOR from $PLUGIN_KT"

# ── the lines: the plain (default) one, plus every qualifier the plugin will hand an older consumer ──
VERSIONS="$BASE"
QUALIFIERS="$(sed -n 's/.*mapOf(\("2\.[0-9]*" to "-kotlin[0-9.]*"[,[:space:]]*\)*.*/&/p' "$PLUGIN_KT" \
  | grep -o '"-kotlin[0-9.]*"' | tr -d '"' | sort -u)"
for q in $QUALIFIERS; do
  case "$BASE" in
    *-SNAPSHOT) VERSIONS="$VERSIONS ${BASE%-SNAPSHOT}${q}-SNAPSHOT" ;;
    *)          VERSIONS="$VERSIONS ${BASE}${q}" ;;
  esac
done
LINE_COUNT="$(echo "$VERSIONS" | wc -w | tr -d ' ')"
[ "$LINE_COUNT" -ge 2 ] || fail "E1 enumerated only $LINE_COUNT line(s) ($VERSIONS) — the qualifier scan found nothing, so this gate would check nothing"

# ── the contract symbols the injector's `available` gate resolves out of this artifact ───────────────
PKG="$(grep -o 'RELOAD_PKG: FqName = FqName("[^"]*")' "$INJECTOR_KT" | head -1 | sed 's/.*FqName("\([^"]*\)").*/\1/')"
[ -n "$PKG" ] || fail "E2 could not read RELOAD_PKG from $INJECTOR_KT"
BLOCKS_CLASS="$(grep -A2 'HOTSWAN_BLOCKS_CLASS_ID: ClassId' "$INJECTOR_KT" | grep -o 'Name.identifier("[^"]*")' | head -1 | sed 's/.*("\([^"]*\)").*/\1/')"
BLOCK_FOR="$(grep -A4 'BLOCK_FOR_CALLABLE_ID: CallableId' "$INJECTOR_KT" | grep -o 'callableName = Name.identifier("[^"]*")' | head -1 | sed 's/.*("\([^"]*\)").*/\1/')"
[ -n "$BLOCKS_CLASS" ] && [ -n "$BLOCK_FOR" ] || fail "E2 could not read the HotSwanBlocks/blockFor identifiers from $INJECTOR_KT"
# `klib dump-abi` renders a declaration as `<package>/<Class>` and `fun <name>(`.
SYM_CLASS="$PKG/$BLOCKS_CLASS"
SYM_FUN="fun $BLOCK_FOR("

# ── the saver factories the promote pass resolves out of the hotswan-ios artifact ────────────────────
SAVER_PKG="$(grep -o 'HOTSWAN_IOS_PACKAGE = "[^"]*"' "$PROMOTER_KT" | head -1 | sed 's/.*"\([^"]*\)".*/\1/')"
[ -n "$SAVER_PKG" ] || fail "E2 could not read HOTSWAN_IOS_PACKAGE from $PROMOTER_KT"
SAVERS="$(grep -o 'resolveHotswanSaver("[^"]*")' "$PROMOTER_KT" | sed 's/.*("\([^"]*\)").*/\1/' | sort -u)"
SAVER_COUNT="$(printf '%s\n' "$SAVERS" | grep -c .)"
[ "$SAVER_COUNT" -ge 1 ] || fail "E2 enumerated no saver factories from $PROMOTER_KT — this scan would check nothing"

# ── the klib tool: the newest available distribution can read older klibs ───────────────────────────
KLIB_TOOL="$(ls -d "$HOME"/.konan/kotlin-native-prebuilt-*/bin/klib 2>/dev/null | sort -V | tail -1)"
[ -n "${KLIB_TOOL:-}" ] && [ -x "$KLIB_TOOL" ] || fail "E4 no \`klib\` tool under ~/.konan — cannot read any ABI, so this gate cannot tell"

echo "iOS runtime line parity"
echo "  repo      : $REPO"
echo "  artifacts : $ARTIFACT_BASE / $SAVER_ARTIFACT_BASE"
echo "  variants  : $VARIANTS"
echo "  contract  : $SYM_CLASS . $BLOCK_FOR"
echo "  savers    : $SAVER_COUNT factories in $SAVER_PKG (from $SAVER_ARTIFACT_BASE)"
echo "  lines (${LINE_COUNT}): $VERSIONS"
echo

RC=0
for v in $VERSIONS; do
 for variant in $VARIANTS; do
  ARTIFACT="$ARTIFACT_BASE-$variant"
  SAVER_ARTIFACT="$SAVER_ARTIFACT_BASE-$variant"
  KLIB="$REPO/$GROUP_PATH/$ARTIFACT/$v/$ARTIFACT-$v.klib"
  if [ ! -f "$KLIB" ]; then
    echo "  ❌ $v [$variant] — E3 KLIB not published at $KLIB"
    RC=1
    continue
  fi
  ABI="$("$KLIB_TOOL" dump-abi "$KLIB" 2>/dev/null)"
  if [ -z "$ABI" ]; then
    echo "  ❌ $v [$variant] — E4 empty ABI dump (unreadable KLIB?)"
    RC=1
    continue
  fi
  MISSING=""
  # Herestrings, never `echo "$ABI" | grep -q`: under pipefail an early grep match can SIGPIPE `echo` and
  # make a present symbol read as missing.
  grep -qF "$SYM_CLASS" <<< "$ABI" || MISSING="$MISSING $SYM_CLASS"
  grep -qF "$SYM_FUN"   <<< "$ABI" || MISSING="$MISSING ${BLOCK_FOR}()"

  # ── the promote pass's saver factories, in their own artifact ─────────────────────────────────────
  SAVER_KLIB="$REPO/$GROUP_PATH/$SAVER_ARTIFACT/$v/$SAVER_ARTIFACT-$v.klib"
  if [ ! -f "$SAVER_KLIB" ]; then
    MISSING="$MISSING [$SAVER_ARTIFACT@$v not published]"
  else
    SAVER_ABI="$("$KLIB_TOOL" dump-abi "$SAVER_KLIB" 2>/dev/null)"
    if [ -z "$SAVER_ABI" ]; then
      MISSING="$MISSING [$SAVER_ARTIFACT@$v empty ABI]"
    else
      for sv in $SAVERS; do
        # herestring, never a pipe (see above)
        grep -qF "$SAVER_PKG/$sv(" <<< "$SAVER_ABI" || MISSING="$MISSING $sv()"
      done
    fi
  fi

  # ── E6: the coordinate must match the ABI it carries ──────────────────────────────────────────────
  # Only the artifact shows what the bytes carry; a shared build cache can serve one line's output to the
  # other while the build's own switch check passes.
  case "$v" in
    *-kotlin*) WANT_ABI="$(sed -n 's/.*-kotlin\([0-9]*\.[0-9]*\).*/\1/p' <<< "$v").0" ;;
    *)         WANT_ABI="$DEF_MAJOR.$DEF_MINOR.0" ;;
  esac
  GOT_ABI="$(unzip -p "$KLIB" '*manifest' 2>/dev/null | sed -n 's/^abi_version=\(.*\)$/\1/p' | head -1)"
  ABI_PROBLEM=""
  if [ -z "$GOT_ABI" ]; then
    ABI_PROBLEM="the KLIB manifest declares no abi_version"
  elif [ "$GOT_ABI" != "$WANT_ABI" ]; then
    ABI_PROBLEM="carries abi_version=$GOT_ABI, but this coordinate promises $WANT_ABI"
  fi

  if [ -n "$MISSING" ] || [ -n "$ABI_PROBLEM" ]; then
    [ -n "$MISSING" ] && {
      echo "  ❌ $v [$variant] — E5 does NOT declare:$MISSING"
      echo "        this line's consumers get 0 adapters and no instant reload."
    }
    [ -n "$ABI_PROBLEM" ] && {
      echo "  ❌ $v [$variant] — E6 $ABI_PROBLEM"
      echo "        this line's consumers cannot READ it at all — the KLIB resolver refuses before any"
      echo "        HotSwan code runs. A shared build cache serving another line's outputs does this."
    }
    echo "        Republish this line:"
    echo "        (cd hotswan-ios && ./gradlew publishToMavenLocal \\"
    echo "           -PhotswanIosKotlinVersion=<that line's Kotlin> -PVERSION_NAME=$v)"
    RC=1
  else
    echo "  ✅ $v [$variant] — declares the contract, abi_version=$GOT_ABI"
  fi
 done
done

echo
if [ "$RC" -eq 0 ]; then
  echo "✅ all $LINE_COUNT published line(s) × $(wc -w <<< "$VARIANTS" | tr -d ' ') variant(s) carry the runtime contract"
else
  echo "❌ a published line does not carry the runtime contract — see above"
fi
exit "$RC"
