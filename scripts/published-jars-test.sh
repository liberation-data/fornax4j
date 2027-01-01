#!/usr/bin/env bash
# PublishedJars.java against jars made up here (#1261): a clean jar passes; the tests' account-home services file, a
# class a test's services file names (and one nested in it), the same in a jar inside a distribution's zip, and in a
# folder of jars each fail it, naming the entry; arguments it can't take are a usage error.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
java=${JAVA:-java}
jar=${JAR:-jar}
fail() { echo "FAILED: $*"; exit 1; }
# expect STATUS TEXT ARGS...: PublishedJars.java --root $d/repo ARGS exits STATUS and says TEXT
expect() {
  local want=$1 text=$2 got=0 out; shift 2
  out=$("$java" "$here/PublishedJars.java" --root "$d/repo" "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || fail "PublishedJars $*: expected $want and '$text', got $got: $out"
}
# mkjar NAME ENTRY...: $d/NAME, a jar of the entries (each an empty file)
mkjar() {
  local name=$1 e; shift
  rm -rf "$d/content"; mkdir -p "$d/content"
  for e in "$@"; do mkdir -p "$d/content/$(dirname "$e")"; : > "$d/content/$e"; done
  "$jar" --create --file "$d/$name" -C "$d/content" .
}

# a repository whose module declares test providers, one of them nested
mkdir -p "$d/repo/fornax-x/src/test/resources/META-INF/services"
printf 'org.fornax4j.x.TestHome\n' > "$d/repo/fornax-x/src/test/resources/META-INF/services/org.fornax4j.api.internal.AccountHome\$Source"
printf '# a comment\norg.fornax4j.x.Fake$Factory\n' > "$d/repo/fornax-x/src/test/resources/META-INF/services/org.fornax4j.api.spi.LocalProvider\$Factory"

mkjar clean.jar org/fornax4j/x/Home.class 'META-INF/services/org.fornax4j.api.spi.LocalProvider$Factory'
expect 0 "1 archives, none with a test-only entry" "$d/clean.jar"

mkjar service.jar org/fornax4j/x/Home.class 'META-INF/services/org.fornax4j.api.internal.AccountHome$Source'
expect 1 "service.jar: META-INF/services/org.fornax4j.api.internal.AccountHome\$Source, the tests' account-home services file" "$d/service.jar"

mkjar provider.jar org/fornax4j/x/TestHome.class
expect 1 "provider.jar: org/fornax4j/x/TestHome.class, a test's provider class" "$d/provider.jar"

mkjar nested.jar 'org/fornax4j/x/Fake$Factory.class' 'org/fornax4j/x/Fake.class'
expect 1 "nested.jar: org/fornax4j/x/Fake\$Factory.class, a test's provider class" "$d/nested.jar"
expect 1 "nested.jar: org/fornax4j/x/Fake.class, a test's provider class" "$d/nested.jar"

# a distribution's zip with the provider's jar in its lib/
mkdir -p "$d/dist/fornax-cli-1/lib"; cp "$d/provider.jar" "$d/dist/fornax-cli-1/lib/x.jar"
"$jar" --create --file "$d/dist.zip" -C "$d/dist" .
expect 1 "dist.zip!fornax-cli-1/lib/x.jar: org/fornax4j/x/TestHome.class" "$d/dist.zip"

# an installed lib/ folder
expect 1 "dist/fornax-cli-1/lib/x.jar: org/fornax4j/x/TestHome.class" "$d/dist" "$d/clean.jar"
expect 0 "2 archives" "$d/clean.jar" "$d/clean.jar"

got=0; out=$("$java" "$here/PublishedJars.java" "$d/clean.jar" 2>&1) || got=$?
[ "$got" = 2 ] && [[ $out == *"usage:"* ]] || fail "PublishedJars without --root: expected 2 and usage, got $got: $out"
expect 2 "no $d/missing.jar" "$d/missing.jar"
echo "published-jars-test: all passed"
