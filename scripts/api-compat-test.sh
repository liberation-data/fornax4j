#!/usr/bin/env bash
# ApiCompat.java against jars compiled here (#1315): no change, and changes that break nobody (a package-private
# member removed, an *.internal package changed, a method added), pass; a public method, a public class, a class made
# package-private, a protected field, a nested class's generic method, a constructor, an interface and a whole module
# removed each fail, naming the element (under GitHub Actions, as an error annotation too); an unknown argument or a
# missing jar is a usage error; api-changes.txt (CRLF, blank lines and comments too) allows a listed change, ignores
# entries for another baseline, fails on one that matches nothing, and refuses an entry with no reason, an element
# listed twice, two baseline lines or none. JAPICMP_CLASSPATH is japicmp's jars (./gradlew apiCompatTest passes it).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${JAPICMP_CLASSPATH:?japicmp and its dependencies: run ./gradlew apiCompatTest}"
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
java=${JAVA:-java}
javac=${JAVAC:-javac}
jar=${JAR:-jar}
fail() { echo "FAILED: $*"; exit 1; }

# mkjar NAME: $d/NAME.jar from the sources under $d/src/NAME
mkjar() {
  mkdir -p "$d/classes/$1"
  find "$d/src/$1" -name '*.java' -exec "$javac" -d "$d/classes/$1" {} +
  "$jar" --create --file "$d/$1.jar" -C "$d/classes/$1" .
}
# edit FILE SCRIPT: FILE through sed SCRIPT (no sed -i, which BSD's and GNU's take differently)
edit() { sed "$2" "$1" > "$1.new" && mv "$1.new" "$1"; }
# src NAME FILE: FILE (a path under the source root), from stdin
src() { mkdir -p "$(dirname "$d/src/$1/$2")"; cat > "$d/src/$1/$2"; }
# expect STATUS TEXT NEW [ALLOWED [ARG...]]: the old jar against $d/NEW.jar (and the ARGs) exits STATUS and says TEXT
expect() {
  local want=$1 text=$2 new=$3 allowed=${4:-$d/none.txt} got=0 out
  shift $(($# < 4 ? $# : 4))
  out=$("$java" --class-path "$JAPICMP_CLASSPATH" "$here/ApiCompat.java" --baseline 1.0 --allowed "$allowed" \
    --module m --old "$d/old.jar" --new "$d/$new.jar" --old-classpath "$d/old.jar" --new-classpath "$d/$new.jar" \
    --new-module fresh "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || fail "$new with $(basename "$allowed"): expected $want and '$text', got $got: $out"
}
: > "$d/none.txt"

# The old API, and a copy of it for each new version, changed as named
src old a/Foo.java <<'EOF'
package a;
public class Foo {
    public void bar(String s) {}
    void hidden() {}
    protected int count;
}
EOF
src old a/Outer.java <<'EOF'
package a;
public class Outer { public static class Inner { public void put(java.util.List<String> l, Outer.Inner[] i) {} } }
EOF
src old a/Gone.java <<'EOF'
package a;
public class Gone {}
EOF
src old a/Api.java <<'EOF'
package a;
public interface Api { void run(); }
EOF
src old a/Impl.java <<'EOF'
package a;
public class Impl implements Api { public Impl(int n) {} public void run() {} }
EOF
src old a/internal/Plumbing.java <<'EOF'
package a.internal;
public class Plumbing { public void pipe() {} }
EOF
mkjar old
copy() { cp -r "$d/src/old" "$d/src/$1"; }

copy same; mkjar same
expect 0 "m: no changes that break binary compatibility" same
expect 0 "fresh: not in 1.0, nothing to compare" same
expect 0 "Binary compatibility with 1.0: no changes" same

copy harmless
edit "$d/src/harmless/a/Foo.java" 's/    void hidden() {}//'
edit "$d/src/harmless/a/internal/Plumbing.java" 's/public void pipe() {}/public int pipe(int n) { return n; }/'
edit "$d/src/harmless/a/Api.java" 's/void run();/void run(); default void stop() {}/'
mkjar harmless
expect 0 "no changes" harmless

copy method; edit "$d/src/method/a/Foo.java" 's/    public void bar(String s) {}//'; mkjar method
expect 1 "BREAKS   a.Foo#bar(java.lang.String)  METHOD_REMOVED" method
expect 1 "1 change that breaks binary compatibility with 1.0" method

copy field; edit "$d/src/field/a/Foo.java" 's/    protected int count;//'; mkjar field
expect 1 "BREAKS   a.Foo#count  FIELD_REMOVED" field

copy class; rm "$d/src/class/a/Gone.java"; mkjar class
expect 1 "BREAKS   a.Gone  CLASS_REMOVED" class

copy hidden; edit "$d/src/hidden/a/Gone.java" 's/^public class Gone/class Gone/'; mkjar hidden
expect 1 "BREAKS   a.Gone" hidden

copy nested; edit "$d/src/nested/a/Outer.java" 's/public void put(java.util.List<String> l, Outer.Inner\[\] i) {}//'; mkjar nested
expect 1 'BREAKS   a.Outer$Inner#put(java.util.List,a.Outer$Inner[])  METHOD_REMOVED' nested

copy ctor; edit "$d/src/ctor/a/Impl.java" 's/Impl(int n)/Impl(long n)/'; mkjar ctor
expect 1 'BREAKS   a.Impl#<init>(int)  CONSTRUCTOR_REMOVED' ctor

copy iface; edit "$d/src/iface/a/Impl.java" 's/ implements Api//'; mkjar iface
expect 1 "BREAKS   a.Impl  INTERFACE_REMOVED" iface

expect 1 "BREAKS   gone  MODULE_REMOVED" same "$d/none.txt" --removed-module gone
GITHUB_ACTIONS=true expect 1 "::error title=Binary-incompatible change::m: a.Foo#bar(java.lang.String) METHOD_REMOVED" method
expect 2 "unknown argument --bogus" same "$d/none.txt" --bogus
expect 2 "no $d/nope.jar (m)" nope

# api-changes.txt
printf '# a comment\nbaseline 1.0\na.Foo#bar(java.lang.String) replaced by baz (#1)\n' > "$d/allowed.txt"
expect 0 "allowed  a.Foo#bar(java.lang.String)  METHOD_REMOVED  (api-changes.txt: replaced by baz (#1))" method "$d/allowed.txt"
expect 0 "every change is listed in api-changes.txt" method "$d/allowed.txt"
expect 1 "lists a.Foo#bar(java.lang.String), which no change matches" same "$d/allowed.txt"
expect 1 "BREAKS   a.Gone  CLASS_REMOVED" class "$d/allowed.txt"
printf 'baseline 1.0\n  gone   its classes moved to m (#2)  \n' > "$d/module.txt"
expect 0 "allowed  gone  MODULE_REMOVED  (api-changes.txt: its classes moved to m (#2))" same "$d/module.txt" --removed-module gone
printf 'baseline 0.9\na.Foo#bar(java.lang.String) replaced by baz\n' > "$d/stale.txt"
expect 1 "lists 1 change against 0.9, not the baseline 1.0: ignored" method "$d/stale.txt"
printf 'baseline 1.0\na.Foo#bar(java.lang.String)\n' > "$d/reasonless.txt"
expect 2 "has no reason" method "$d/reasonless.txt"
printf 'a.Foo#bar(java.lang.String) replaced by baz\n' > "$d/baseless.txt"
expect 2 "entries but no baseline <version> line" method "$d/baseless.txt"
expect 2 "no $d/missing.txt" method "$d/missing.txt"
printf 'baseline 1.0\r\n\r\n# moved\r\na.Foo#bar(java.lang.String) replaced by baz\r\n' > "$d/crlf.txt"
expect 0 "(api-changes.txt: replaced by baz)" method "$d/crlf.txt"
printf 'baseline 1.0\na.Foo#bar(java.lang.String) one\na.Foo#bar(java.lang.String) two\n' > "$d/twice.txt"
expect 2 "a.Foo#bar(java.lang.String) is listed twice" method "$d/twice.txt"
printf 'baseline 1.0\nbaseline 1.1\n' > "$d/baselines.txt"
expect 2 "one baseline <version> line" method "$d/baselines.txt"
echo "api-compat-test: passed"
