#!/usr/bin/env bash
# maven-mirror.sh against a git repository made up here (file:), standing in for liberation-data/maven: a release
# published, published again (the same bytes, then other bytes), the next releases pruning what their BOM doesn't name,
# a natives jar kept while the BOM names it, Drivine's files left alone, and each refusal.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
export MIRROR_REPOSITORY="file://$d/maven.git" FORNAX_MAVEN_TOKEN=test-token GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@invalid GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@invalid

git init -q --bare -b main "$d/maven.git"
git clone -q "$d/maven.git" "$d/seed" 2> /dev/null
mkdir -p "$d/seed/org/drivine/drivine4j/1.0.0"; echo drivine > "$d/seed/org/drivine/drivine4j/1.0.0/drivine4j-1.0.0.jar"
git -C "$d/seed" add -A; git -C "$d/seed" commit -q -m seed; git -C "$d/seed" push -q origin HEAD:main

# bundle <name> <release> <natives version, or - for none in the bundle> <natives version the BOM names> [jar bytes]
bundle() {
  local w="$d/b/$1" g="$d/b/$1/org/fornax4j" v=$2 nv=$3 named=$4 bytes=${5:-core $2}
  rm -rf "$w"; mkdir -p "$g/fornax-core/$v" "$g/fornax-bom/$v"
  printf '%s' "$bytes" > "$g/fornax-core/$v/fornax-core-$v.jar"; echo sig > "$g/fornax-core/$v/fornax-core-$v.jar.asc"
  printf '<project><dependencyManagement><dependencies>\n<dependency><groupId>org.fornax4j</groupId><artifactId>fornax-core</artifactId>\n  <version>%s</version></dependency>\n<dependency><groupId>org.fornax4j</groupId><artifactId>fornax-natives-linux</artifactId><version>%s</version><scope>runtime</scope></dependency>\n</dependencies></dependencyManagement></project>\n' "$v" "$named" > "$g/fornax-bom/$v/fornax-bom-$v.pom"
  if [ "$nv" != - ]; then mkdir -p "$g/fornax-natives-linux/$nv"; echo "natives $nv" > "$g/fornax-natives-linux/$nv/fornax-natives-linux-$nv.jar"; fi
  rm -f "$d/$1.zip"; (cd "$w" && zip -qr "$d/$1.zip" .)
}
expect() {   # <exit> <text> <bundle> <version>
  local want=$1 text=$2 got=0 out
  out=$("$here/maven-mirror.sh" "$d/$3.zip" "$4" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: expected $want and '$text', got $got: $out"; exit 1; }
}
look() { rm -rf "$d/look"; git clone -q "$d/maven.git" "$d/look" 2> /dev/null; }
versions() { (cd "$d/look/org/fornax4j/$1" 2> /dev/null && find . -mindepth 1 -maxdepth 1 -type d | sed 's#^\./##' | sort -V | tr '\n' ' '); }
heads() { git -C "$d/maven.git" rev-parse main; }

bundle r100 1.0.0 0.9.0 0.9.0
expect 0 "Published Fornax4j 1.0.0" r100 1.0.0
look
[ "$(versions fornax-core)" = "1.0.0 " ] && [ "$(versions fornax-natives-linux)" = "0.9.0 " ] || { echo "FAILED: 1.0.0's files: $(versions fornax-core) / $(versions fornax-natives-linux)"; exit 1; }
cmp -s "$d/b/r100/org/fornax4j/fornax-core/1.0.0/fornax-core-1.0.0.jar.asc" "$d/look/org/fornax4j/fornax-core/1.0.0/fornax-core-1.0.0.jar.asc" || { echo "FAILED: not the bundle's bytes"; exit 1; }
grep -qF '<release>1.0.0</release>' "$d/look/org/fornax4j/fornax-core/maven-metadata.xml" && [ -s "$d/look/org/fornax4j/fornax-core/maven-metadata.xml.sha1" ] \
    || { echo "FAILED: fornax-core's maven-metadata.xml"; exit 1; }
grep -qF '<groupId>org.fornax4j</groupId>' "$d/look/org/fornax4j/fornax-core/maven-metadata.xml" || { echo "FAILED: the metadata's group"; exit 1; }
[ "$(sha1sum < "$d/look/org/fornax4j/fornax-core/maven-metadata.xml" | cut -d' ' -f1)" = "$(cat "$d/look/org/fornax4j/fornax-core/maven-metadata.xml.sha1")" ] || { echo "FAILED: the metadata's sha1"; exit 1; }
! grep -rq test-token "$d/look/.git/config" || { echo "FAILED: the token is in the clone's config"; exit 1; }

# a re-run: the same bytes publish nothing; other bytes under the same version fail and change nothing
before=$(heads); expect 0 "already on maven.liberation-data.com, the same bytes" r100 1.0.0; [ "$(heads)" = "$before" ] || { echo "FAILED: a re-run pushed"; exit 1; }
bundle other 1.0.0 0.9.0 0.9.0 'other bytes'
expect 1 "org.fornax4j:fornax-core:1.0.0 is already on maven.liberation-data.com with other bytes" other 1.0.0
[ "$(heads)" = "$before" ] || { echo "FAILED: other bytes pushed"; exit 1; }

# the next release, reusing the natives: 1.0.0 goes, the natives the BOM still names stay
bundle r101 1.0.1 - 0.9.0
expect 0 "pruned fornax-bom/1.0.0 fornax-core/1.0.0" r101 1.0.1
look
[ "$(versions fornax-core)" = "1.0.1 " ] && [ "$(versions fornax-bom)" = "1.0.1 " ] && [ "$(versions fornax-natives-linux)" = "0.9.0 " ] \
    || { echo "FAILED: after 1.0.1: $(versions fornax-core) / $(versions fornax-bom) / $(versions fornax-natives-linux)"; exit 1; }
grep -qF '<version>1.0.1</version>' "$d/look/org/fornax4j/fornax-core/maven-metadata.xml" && ! grep -qF '<version>1.0.0</version>' "$d/look/org/fornax4j/fornax-core/maven-metadata.xml" \
    || { echo "FAILED: fornax-core's metadata after the prune"; exit 1; }
[ -f "$d/look/org/drivine/drivine4j/1.0.0/drivine4j-1.0.0.jar" ] || { echo "FAILED: Drivine's files were touched"; exit 1; }

# a release with new natives: the old ones go
bundle r110 1.1.0 1.1.0 1.1.0
expect 0 "fornax-natives-linux/0.9.0" r110 1.1.0
look
[ "$(versions fornax-natives-linux)" = "1.1.0 " ] || { echo "FAILED: the natives after 1.1.0: $(versions fornax-natives-linux)"; exit 1; }
# an artifact no release keeps goes whole, metadata and all
look; mkdir -p "$d/look/org/fornax4j/fornax-gone/0.1.0"; echo x > "$d/look/org/fornax4j/fornax-gone/0.1.0/x.jar"; echo m > "$d/look/org/fornax4j/fornax-gone/maven-metadata.xml"
git -C "$d/look" add -A; git -C "$d/look" commit -q -m gone; git -C "$d/look" push -q origin HEAD:main
bundle r111 1.1.1 - 1.1.0
expect 0 "fornax-gone/0.1.0" r111 1.1.1
look; [ ! -e "$d/look/org/fornax4j/fornax-gone" ] || { echo "FAILED: fornax-gone is still there"; exit 1; }

# another release (Drivine's) pushes between the clone and the push: published again on its new head, keeping both
mkdir -p "$d/shim"; real_git=$(command -v git)
cat > "$d/shim/git" <<EOF
#!/usr/bin/env bash
if [[ " \$* " == *" push -q origin HEAD:main "* && ! -e "$d/raced" ]]; then
  touch "$d/raced"; rm -rf "$d/race"; "$real_git" clone -q "$d/maven.git" "$d/race" 2> /dev/null
  mkdir -p "$d/race/org/drivine/drivine4j/1.0.1"; echo drivine > "$d/race/org/drivine/drivine4j/1.0.1/drivine4j-1.0.1.jar"
  "$real_git" -C "$d/race" add -A; "$real_git" -C "$d/race" commit -q -m race; "$real_git" -C "$d/race" push -q origin HEAD:main
fi
exec "$real_git" "\$@"
EOF
chmod +x "$d/shim/git"
bundle r112 1.1.2 - 1.1.0
PATH="$d/shim:$PATH" expect 0 "push to liberation-data/maven failed (try 1 of 3)" r112 1.1.2
look
[ -f "$d/look/org/drivine/drivine4j/1.0.1/drivine4j-1.0.1.jar" ] && [ "$(versions fornax-core)" = "1.1.2 " ] && [ "$(versions fornax-natives-linux)" = "1.1.0 " ] \
    && grep -qF '<release>1.1.2</release>' "$d/look/org/fornax4j/fornax-core/maven-metadata.xml" || { echo "FAILED: after the race: $(versions fornax-core)"; exit 1; }

# refusals
before=$(heads)
# a push that never goes through (a token that may no longer write): three tries, then a failure
cat > "$d/shim/git" <<EOF
#!/usr/bin/env bash
[[ " \$* " == *" push -q origin HEAD:main "* ]] && exit 1
exec "$real_git" "\$@"
EOF
bundle r120 1.2.0 - 1.1.0
PATH="$d/shim:$PATH" expect 1 "Couldn't push to liberation-data/maven after 3 tries" r120 1.2.0
[ "$(heads)" = "$before" ] || { echo "FAILED: a failed push changed main"; exit 1; }
# an older release (a late re-run, or a fix to an earlier line) doesn't take the place of the latest
expect 0 "older than the 1.1.2 there" r101 1.0.1
expect 0 "is no release version" r111 1.1.2-rc.1
bundle unnamed 1.2.0 0.8.0 1.2.0; expect 1 "holds org/fornax4j/fornax-natives-linux/0.8.0, which the fornax-bom 1.2.0 names at no such version" unnamed 1.2.0
expect 1 "holds no fornax-bom 1.3.0" r111 1.3.0
bundle big 1.2.0 1.2.0 1.2.0; MIRROR_MAX_MB=0 expect 1 "past 0 MB" big 1.2.0
mkdir -p "$d/b/link/org/fornax4j/fornax-bom/1.2.0"; cp "$d/b/big/org/fornax4j/fornax-bom/1.2.0/"* "$d/b/link/org/fornax4j/fornax-bom/1.2.0/"
ln -s /etc/hostname "$d/b/link/org/fornax4j/fornax-bom/1.2.0/x"; (cd "$d/b/link" && zip -qry "$d/link.zip" .); expect 1 "neither a file nor a directory" link 1.2.0
cp -R "$d/b/big" "$d/b/beside"; mkdir -p "$d/b/beside/com/other"; echo x > "$d/b/beside/com/other/x.jar"; (cd "$d/b/beside" && zip -qr "$d/beside.zip" .)
expect 1 "holds something beside org/fornax4j" beside 1.2.0
FORNAX_MAVEN_TOKEN='' expect 1 "FORNAX_MAVEN_TOKEN isn't set" big 1.2.0
[ "$(heads)" = "$before" ] || { echo "FAILED: a refusal pushed"; exit 1; }
# another project's parameters
MIRROR_GROUP='org.x;rm' expect 1 "isn't a name" big 1.2.0
echo "maven-mirror.sh: all pass"
