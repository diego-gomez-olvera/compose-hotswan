#!/bin/sh
# Installs the HotSwan CLI (`hotswan`) for the current user.
#
#   curl -fsSL https://hotswan.dev/install.sh | sh
#   sh install.sh [--version 2.4.0] [--jar path/to/hotswan-cli-all.jar] [--add-to-path]
#
# Downloads one self-contained jar from Maven Central (or takes --jar), checks it against Central's
# checksum, and writes a small launcher to $HOTSWAN_HOME/bin (default ~/.hotswan/bin). Needs Java 17+,
# which Android Studio already ships; nothing else.
set -eu

HOTSWAN_HOME="${HOTSWAN_HOME:-$HOME/.hotswan}"
GROUP_PATH="com/github/skydoves/compose/hotswan"
ARTIFACT="hotswan-cli"
REPO="${HOTSWAN_MAVEN_REPO:-https://repo1.maven.org/maven2}"
VERSION=""
LOCAL_JAR=""
ADD_TO_PATH=0

say() { printf '%s\n' "$*"; }
die() { printf 'hotswan install: %s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --version) VERSION="${2:-}"; shift 2 ;;
    --version=*) VERSION="${1#*=}"; shift ;;
    --jar) LOCAL_JAR="${2:-}"; shift 2 ;;
    --jar=*) LOCAL_JAR="${1#*=}"; shift ;;
    --add-to-path) ADD_TO_PATH=1; shift ;;
    -h|--help) sed -n '2,10p' "$0" 2>/dev/null || true; exit 0 ;;
    *) die "unknown option $1" ;;
  esac
done

# ── Java 17+ ─────────────────────────────────────────────────────────────────────
java_major() {
  "$1" -version 2>&1 | awk -F'"' '/version/ { split($2, v, "."); if (v[1] == "1") print v[2]; else print v[1]; exit }'
}

find_java() {
  for candidate in \
    "${HOTSWAN_JAVA:-}" \
    "${JAVA_HOME:+$JAVA_HOME/bin/java}" \
    "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" \
    "/Applications/Android Studio Preview.app/Contents/jbr/Contents/Home/bin/java" \
    "$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" \
    "/opt/android-studio/jbr/bin/java" \
    "$HOME/android-studio/jbr/bin/java"; do
    [ -n "$candidate" ] && [ -x "$candidate" ] || continue
    major="$(java_major "$candidate" 2>/dev/null || true)"
    if [ -n "$major" ] && [ "$major" -ge 17 ] 2>/dev/null; then printf '%s' "$candidate"; return 0; fi
  done
  if [ -x /usr/libexec/java_home ]; then
    home="$(/usr/libexec/java_home -v 17+ 2>/dev/null || true)"
    if [ -n "$home" ] && [ -x "$home/bin/java" ]; then printf '%s' "$home/bin/java"; return 0; fi
  fi
  if command -v java >/dev/null 2>&1; then
    major="$(java_major "$(command -v java)" 2>/dev/null || true)"
    if [ -n "$major" ] && [ "$major" -ge 17 ] 2>/dev/null; then command -v java; return 0; fi
  fi
  return 1
}

JAVA_BIN="$(find_java)" || die "Java 17 or newer was not found. Install Android Studio (it ships one) or a JDK 17+, or set HOTSWAN_JAVA=/path/to/bin/java."

fetch() {
  if command -v curl >/dev/null 2>&1; then curl -fsSL "$1" -o "$2"
  elif command -v wget >/dev/null 2>&1; then wget -q "$1" -O "$2"
  else die "neither curl nor wget is available"
  fi
}

checksum() {
  if command -v shasum >/dev/null 2>&1; then shasum -a "$1" "$2" | awk '{print $1}'
  else "sha${1}sum" "$2" | awk '{print $1}'
  fi
}

TMP="$(mktemp -d 2>/dev/null || mktemp -d -t hotswan)"
trap 'rm -rf "$TMP"' EXIT INT TERM

if [ -n "$LOCAL_JAR" ]; then
  [ -f "$LOCAL_JAR" ] || die "no such jar: $LOCAL_JAR"
  JAR_SRC="$LOCAL_JAR"
  if [ -z "$VERSION" ]; then
    VERSION="$(unzip -p "$LOCAL_JAR" META-INF/MANIFEST.MF 2>/dev/null | awk -F': ' '/^Implementation-Version/ { gsub("\r", "", $2); print $2 }')"
    [ -n "$VERSION" ] || VERSION="local"
  fi
else
  if [ -z "$VERSION" ]; then
    fetch "$REPO/$GROUP_PATH/$ARTIFACT/maven-metadata.xml" "$TMP/metadata.xml" ||
      die "could not read $REPO/$GROUP_PATH/$ARTIFACT/maven-metadata.xml (no network, or hotswan-cli is not on Maven Central yet; install from a clone with ./gradlew :cli:installCli)"
    VERSION="$(sed -n 's:.*<release>\(.*\)</release>.*:\1:p' "$TMP/metadata.xml" | head -n 1)"
    [ -n "$VERSION" ] || die "could not read the latest version from Maven Central"
  fi
  base="$REPO/$GROUP_PATH/$ARTIFACT/$VERSION/$ARTIFACT-$VERSION-all.jar"
  say "Downloading hotswan ${VERSION}..."
  fetch "$base" "$TMP/hotswan-cli.jar" || die "could not download $base"
  if fetch "$base.sha256" "$TMP/jar.sha" 2>/dev/null; then algo=256
  elif fetch "$base.sha1" "$TMP/jar.sha" 2>/dev/null; then algo=1
  else die "Maven Central has no checksum for $base"
  fi
  want="$(tr -d ' \n\r' < "$TMP/jar.sha" | cut -c1-64)"
  got="$(checksum "$algo" "$TMP/hotswan-cli.jar")"
  [ "$want" = "$got" ] || die "checksum mismatch for $base (expected $want, got $got)"
  JAR_SRC="$TMP/hotswan-cli.jar"
fi

DEST="$HOTSWAN_HOME/cli/$VERSION"
mkdir -p "$DEST" "$HOTSWAN_HOME/bin"
# Copied beside and renamed over, so a CLI running from the old jar never reads a half-written one.
cp "$JAR_SRC" "$DEST/hotswan-cli.jar.new"
mv -f "$DEST/hotswan-cli.jar.new" "$DEST/hotswan-cli.jar"
printf '%s\n' "$JAVA_BIN" > "$HOTSWAN_HOME/cli/java"
printf '%s\n' "$VERSION" > "$HOTSWAN_HOME/cli/current"

# The launcher re-checks the recorded Java on every run, so an uninstalled JDK falls back to discovery
# instead of failing with "no such file".
cat > "$HOTSWAN_HOME/bin/hotswan" <<'LAUNCHER'
#!/bin/sh
# The install root is where this launcher lives (bin/..), following symlinks, so a link on PATH or a
# different $HOME still finds the jar.
self="$0"
while [ -L "$self" ]; do
  link="$(readlink "$self")"
  case "$link" in /*) self="$link" ;; *) self="$(dirname "$self")/$link" ;; esac
done
HOTSWAN_HOME="${HOTSWAN_HOME:-$(cd "$(dirname "$self")/.." && pwd)}"

# A failure before the JVM starts still answers in the caller's format: one JSON object with --json.
fail() {
  for a in "$@"; do
    if [ "$a" = "--json" ]; then
      printf '{"schema":1,"command":"hotswan","ok":false,"exitCode":3,"message":"%s","remedy":"%s"}\n' "$FAIL_MESSAGE" "$FAIL_REMEDY"
      exit 3
    fi
  done
  printf 'hotswan: %s\n  -> %s\n' "$FAIL_MESSAGE" "$FAIL_REMEDY" >&2
  exit 3
}

version="$(cat "$HOTSWAN_HOME/cli/current" 2>/dev/null)"
jar="$HOTSWAN_HOME/cli/$version/hotswan-cli.jar"
if [ ! -f "$jar" ]; then
  FAIL_MESSAGE="the CLI jar is missing from $HOTSWAN_HOME/cli"
  FAIL_REMEDY="reinstall the CLI: curl -fsSL https://hotswan.dev/install.sh | sh"
  fail "$@"
fi

java_major() {
  "$1" -version 2>&1 | awk -F'"' '/version/ { split($2, v, "."); if (v[1] == "1") print v[2]; else print v[1]; exit }'
}
usable() {
  [ -n "$1" ] && [ -x "$1" ] || return 1
  m="$(java_major "$1" 2>/dev/null)"
  [ -n "$m" ] && [ "$m" -ge 17 ] 2>/dev/null
}
java=""
for c in "${HOTSWAN_JAVA:-}" "$(cat "$HOTSWAN_HOME/cli/java" 2>/dev/null)" "${JAVA_HOME:+$JAVA_HOME/bin/java}" \
  "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" \
  "/Applications/Android Studio Preview.app/Contents/jbr/Contents/Home/bin/java" \
  "$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java" \
  "/opt/android-studio/jbr/bin/java" "$HOME/android-studio/jbr/bin/java"; do
  if usable "$c"; then java="$c"; break; fi
done
if [ -z "$java" ] && [ -x /usr/libexec/java_home ]; then
  h="$(/usr/libexec/java_home -v 17+ 2>/dev/null)"
  if usable "$h/bin/java"; then java="$h/bin/java"; fi
fi
if [ -z "$java" ] && command -v java >/dev/null 2>&1 && usable "$(command -v java)"; then java="$(command -v java)"; fi
if [ -z "$java" ]; then
  FAIL_MESSAGE="no Java 17 or newer was found"
  FAIL_REMEDY="install Android Studio (it ships one) or a JDK 17+, or set HOTSWAN_JAVA=/path/to/bin/java"
  fail "$@"
fi
# The serial GC starts fastest for a short-lived command. JVM warnings go to stderr, never stdout, where they
# would corrupt `--json`; for the same reason there are no class-data-sharing flags (Android Studio's JBR
# prints a warning for them on stdout).
case "$self" in /*) ;; *) self="$(cd "$(dirname "$self")" && pwd)/$(basename "$self")" ;; esac
exec "$java" -XX:+UseSerialGC -Xlog:disable -Xlog:all=warning:stderr -Djava.awt.headless=true -Dhotswan.launcher="$self" -jar "$jar" "$@"
LAUNCHER
chmod +x "$HOTSWAN_HOME/bin/hotswan"

say "Installed hotswan $VERSION to $HOTSWAN_HOME/bin/hotswan (Java: $JAVA_BIN)"

case ":$PATH:" in
  *":$HOTSWAN_HOME/bin:"*) ;;
  *)
    line="export PATH=\"$HOTSWAN_HOME/bin:\$PATH\""
    if [ "$ADD_TO_PATH" = 1 ]; then
      # The rc file of the user's login shell; created when missing (a fresh macOS account has none), and on
      # macOS bash reads ~/.bash_profile, not ~/.bashrc.
      case "${SHELL:-}" in
        */fish)
          rc="$HOME/.config/fish/config.fish"
          line="fish_add_path \"$HOTSWAN_HOME/bin\""
          mkdir -p "$(dirname "$rc")"
          ;;
        */zsh) rc="$HOME/.zshrc" ;;
        */bash) if [ "$(uname -s)" = Darwin ]; then rc="$HOME/.bash_profile"; else rc="$HOME/.bashrc"; fi ;;
        *) rc="$HOME/.profile" ;;
      esac
      if grep -qs "$HOTSWAN_HOME/bin" "$rc"; then
        say "$rc already puts $HOTSWAN_HOME/bin on PATH (open a new shell)."
      else
        printf '\n# HotSwan CLI\n%s\n' "$line" >> "$rc"
        say "Added $HOTSWAN_HOME/bin to PATH in $rc (open a new shell)."
      fi
    else
      say "Add it to your PATH (or rerun with --add-to-path):"
      say "  $line"
    fi
    ;;
esac
say "Then, inside your project: hotswan doctor"
