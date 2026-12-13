#!/usr/bin/env bash
# Builds what the desktop app bundles: the backend jar and a trimmed Java runtime to run it with,
# so people don't need Java installed. Run from anywhere; `npm run build` runs it before `tauri build`.
#
#   desktop/src-tauri/resources/backend/
#   ├── price-watch.jar      the same jar the server runs
#   └── runtime/             a Java runtime with only the modules the app needs (jlink)
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
out="$repo/desktop/src-tauri/resources/backend"

# The runtime made here ships to people, so it comes from a release that still gets security fixes:
# 25 is supported until 2030. JAVA_HOME wins if set.
if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then
  JAVA_HOME="$(/usr/libexec/java_home -F -v 25 2>/dev/null || true)"
fi
if [ -n "${JAVA_HOME:-}" ]; then export JAVA_HOME; export PATH="$JAVA_HOME/bin:$PATH"; fi
major="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/.*java.specification.version = //p')"
if [ "$major" != 25 ]; then
  echo "The desktop app ships Java 25, and this is Java ${major:-unknown}. Install a JDK 25 (such as Temurin) or set JAVA_HOME to one." >&2
  exit 1
fi
echo "==> Using $(java -version 2>&1 | sed -n 2p)"

echo "==> Building the backend jar"
(cd "$repo" && ./mvnw -q -DskipTests package)
jar="$(ls "$repo"/target/price-watch-*.jar | grep -v original | head -1)"

# The modules Spring Boot, Tomcat, JDBC and the embedded Postgres actually use. Keeping this list
# explicit (rather than shipping a whole JDK) takes the runtime from ~300MB to ~60MB. If the app
# ever fails with NoClassDefFoundError for a java.* or jdk.* class, its module is missing here.
modules=java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,\
java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,\
java.transaction.xa,java.xml,jdk.jfr,jdk.management,jdk.naming.dns,jdk.net,jdk.unsupported,jdk.zipfs
# Elliptic-curve keys, which many https sites use. Java 22 moved them into java.base and a later
# version drops this module, so add it only where it exists.
if java --list-modules | grep -q '^jdk.crypto.ec@'; then modules="$modules,jdk.crypto.ec"; fi

echo "==> Making a trimmed Java runtime"
rm -rf "$out"
mkdir -p "$out"
jlink --add-modules "$modules" \
      --strip-debug --no-man-pages --no-header-files --compress=zip-6 \
      --output "$out/runtime"
cp "$jar" "$out/price-watch.jar"
# Homebrew's JDK uses libraries from /opt/homebrew, which other people's Macs don't have.
if command -v otool > /dev/null && otool -L "$out"/runtime/lib/*.dylib 2>/dev/null | grep -q -e /opt/homebrew -e /usr/local/opt; then
  echo "This JDK depends on Homebrew's libraries, so the app wouldn't run on another Mac. Use a self-contained one, such as Temurin." >&2
  exit 1
fi
# jlink writes some files read-only; Tauri copies resources into its build folder on every build
# and couldn't overwrite those copies the second time ("Permission denied").
chmod -R u+w "$out"
for stale in "$repo"/desktop/src-tauri/target/*/backend; do [ -d "$stale" ] && chmod -R u+w "$stale"; done

echo "==> Checking the trimmed runtime can start the backend"
probe="$(mktemp -d)"
port=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')
SERVER_PORT=$port PRICEWATCH_DESKTOP_TOKEN=probe PRICEWATCH_DATA_DIR="$probe/db" \
  "$out/runtime/bin/java" -jar "$out/price-watch.jar" --spring.profiles.active=desktop > "$probe/log" 2>&1 &
pid=$!
ok=no
for _ in $(seq 1 120); do
  if curl -s -m 1 "http://127.0.0.1:$port/actuator/health" | grep -q '"UP"'; then ok=yes; break; fi
  kill -0 $pid 2>/dev/null || break
  sleep 0.5
done
curl -s -m 3 -X POST -H "X-PriceWatch-Token: probe" "http://127.0.0.1:$port/desktop/quit" > /dev/null || true
for _ in $(seq 1 30); do kill -0 $pid 2>/dev/null || break; sleep 0.5; done
kill $pid 2>/dev/null || true
if [ "$ok" != yes ]; then
  echo "The backend didn't start on the trimmed runtime. Last lines of its log:" >&2
  tail -20 "$probe/log" >&2
  exit 1
fi
rm -rf "$probe"

echo "==> Bundled backend: $(du -sh "$out" | cut -f1) (runtime $(du -sh "$out/runtime" | cut -f1), jar $(du -sh "$out/price-watch.jar" | cut -f1))"
