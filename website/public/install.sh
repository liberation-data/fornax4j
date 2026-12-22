#!/bin/sh
# Installs the fornax command (https://fornax4j.org/docs/guides/cli/) for one user, on Linux x86_64 or an Apple-silicon
# Mac. Read it before you run it:
#
#   curl -fsSLO https://fornax4j.org/install.sh
#   less install.sh      # press q when you've read it
#   sh install.sh
#
# What it does, and nothing else:
#
#   1. picks this machine's natives: linux-x86_64-vulkan or macos-aarch64-metal;
#   2. downloads SHA256SUMS and fornax-cli-<version>-<platform>.zip from a Fornax release on GitHub
#      (https://github.com/liberation-data/fornax4j/releases): the latest, or the one FORNAX_VERSION names;
#   3. checks the zip's SHA-256 against SHA256SUMS, and stops if they differ;
#   4. unpacks it into ~/.local/share/fornax/fornax-cli-<version>, records it in ~/.local/share/fornax/install.json
#      (the launcher's path, the version and its compatibility line, so apps that start the shared Fornax4j server
#      find it), points ~/.local/share/fornax/current at it, deletes the versions it installed there before, and links
#      ~/.local/bin/fornax to current/bin/fornax;
#   5. looks for Java 22 or newer, which fornax runs on, and if there is none says how to get one. It installs no Java;
#   6. on Linux, looks which GPU this is and whether its driver is there, and says what is missing. It installs no
#      driver;
#   7. fixes the folders `fornax server` keeps its discovery file in by default, which older versions made under your
#      umask, so the server, which refuses a folder others could change, starts: fornax and fornax/server lose group
#      and others' write. Nothing inside server is touched: the server makes hosts and each machine's folder in it 700
#      itself. Only the platform's default ones (on macOS, in ~/Library/Application Support/fornax), only your own real
#      folders, never through a link, none when others could change the folder that holds fornax, and it says what it
#      changed.
#
# It needs no root, writes only into those two folders, changes no other folder's mode than in 7, and edits no shell
# startup file: when ~/.local/bin isn't on PATH, it prints the line to add. Run it again to update fornax. To uninstall,
# delete ~/.local/share/fornax (or the FORNAX_HOME below), which holds the install record too, and ~/.local/bin/fornax;
# on macOS, also ~/Library/Application Support/fornax, where `fornax server` saves its pins.
#
#   FORNAX_VERSION   the release to install, such as 0.4.7 (default: the latest)
#   FORNAX_HOME      the folder the versions go in (default: $XDG_DATA_HOME/fornax, else ~/.local/share/fornax)
#   FORNAX_BIN_DIR   the folder the fornax link goes in (default: ~/.local/bin)
#   FORNAX_DIST_URL  the folder SHA256SUMS and the zips are read from instead of the release, https:// or file://
#                    (for a mirror, or to try a locally built zip)
#
# fornax itself reads FORNAX_JAVA, JAVA_HOME or java on PATH for its Java, as this script does to check it.

# Run as zsh install.sh, or piped to zsh, this is still a POSIX sh script: a glob that matches nothing stays as it is,
# and unquoted variables split into words.
if [ -n "${ZSH_VERSION:-}" ]; then emulate sh; fi
set -eu

REPO=https://github.com/liberation-data/fornax4j
ROCM=https://fornax4j.org/docs/platforms/#linux-amd-with-rocm
ROOT=${FORNAX_TEST_ROOT:-}
# The Mac's java_home, which finds other Javas; tests point it at a stand-in.
JAVA_HOME_TOOL=${FORNAX_TEST_JAVA_HOME:-/usr/libexec/java_home}

say() { printf '%s\n' "$*"; }
warn() { printf 'fornax install: %s\n' "$*" >&2; }
die() { warn "$*"; exit 1; }
has() { command -v "$1" > /dev/null 2>&1; }

# This machine's natives, as the release names them.
detect_platform() {
    os=$(uname -s)
    arch=$(uname -m)
    case "$os-$arch" in
        Linux-x86_64 | Linux-amd64) echo linux-x86_64-vulkan ;;
        Darwin-arm64) echo macos-aarch64-metal ;;
        Darwin-x86_64)
            # An Apple-silicon Mac whose shell runs under Rosetta reports x86_64.
            if [ "$(sysctl -n sysctl.proc_translated 2> /dev/null || true)" = 1 ]; then
                echo macos-aarch64-metal
            else
                die "Fornax has no natives for Intel Macs: on a Mac it needs Apple silicon."
            fi
            ;;
        *) die "Fornax has no natives for $os $arch; it ships them for Linux x86_64 (Vulkan) and Apple-silicon Macs (Metal). See $REPO#building." ;;
    esac
}

# fetch URL FILE [progress]: https:// with curl or wget, or file:// by copying; "progress" shows curl's progress bar on
# a terminal. Fails, rather than dies, on a file that isn't there, so the caller can say what that means.
fetch() {
    case "$1" in
        file://*) cp "${1#file://}" "$2" || return 1 ;;
        https://*)
            if has curl; then
                if [ -t 2 ] && [ "${3:-}" = progress ]; then bar=--progress-bar; else bar=--silent; fi
                curl --fail --location --show-error $bar --proto '=https' --tlsv1.2 --output "$2" "$1" || return 1
            # --https-only keeps a redirect off plain http. BusyBox's wget has no such option and would fail here, which
            # the caller would report as a missing file.
            elif has wget && wget --help 2>&1 | grep -q -e --https-only; then
                wget --quiet --https-only --output-document="$2" "$1" || return 1
            else
                die "needs curl, or a wget with --https-only (BusyBox's has none), to download $1"
            fi
            ;;
        *) die "not an https:// or file:// URL: $1" ;;
    esac
}

sha256() {
    if has sha256sum; then sha256sum "$1" | cut -d ' ' -f 1
    elif has shasum; then shasum -a 256 "$1" | cut -d ' ' -f 1
    elif has openssl; then openssl dgst -sha256 -r "$1" | cut -d ' ' -f 1
    else die "needs sha256sum, shasum or openssl to check the download"
    fi
}

# unpack ZIP DIR
unpack() {
    if has unzip; then unzip -q "$1" -d "$2"
    elif has bsdtar; then bsdtar -xf "$1" -C "$2"
    elif has python3; then python3 -m zipfile -e "$1" "$2"
    else die "needs unzip (or bsdtar, or python3) to unpack $1"
    fi
}

# The major version of the java at $1 ("25", or "8" for 1.8), or nothing if it doesn't run.
java_major() {
    "$1" -version 2>&1 | sed -n -e 's/.* version "1\.\([0-9][0-9]*\).*/\1/p' -e 's/.* version "\([0-9][0-9]*\).*/\1/p' | head -n 1
}

# Says whether the Java fornax will find is 22 or newer, and how to get one if it isn't. Never fails the install.
check_java() {
    if [ -n "${FORNAX_JAVA:-}" ]; then java=$FORNAX_JAVA; from=FORNAX_JAVA
    elif [ -n "${JAVA_HOME:-}" ]; then java=$JAVA_HOME/bin/java; from=JAVA_HOME
    else java=$(command -v java || true); from=PATH
    fi
    major=
    if [ -n "$java" ] && has "$java"; then major=$(java_major "$java" || true); fi
    if [ -n "$major" ] && [ "$major" -ge 22 ]; then
        say "Java:    $major, at $java (from $from)"
        return 0
    fi
    say
    if [ -n "$major" ]; then
        say "fornax needs Java 22 or newer, and the one it would run on is Java $major ($java, from $from)."
    elif [ -n "$java" ]; then
        say "fornax needs Java 22 or newer, and $java (from $from) doesn't run."
    else
        say "fornax needs Java 22 or newer, and found none (no FORNAX_JAVA or JAVA_HOME, and no working java on PATH)."
    fi
    other=
    if [ "$(uname -s)" = Darwin ]; then other=$("$JAVA_HOME_TOOL" -v 22+ 2> /dev/null || true); fi
    if [ -n "$other" ] && [ "$(java_major "$other/bin/java" || true)" -ge 22 ] 2> /dev/null; then
        say "This Mac has one at $other: export JAVA_HOME=\"$other\""
    else
        say "Any of these gets you one; this script installs none itself:"
        say "  SDKMAN (https://sdkman.io):  sdk install java           # then it's on PATH"
        say "  JBang (https://jbang.dev):   jbang jdk install 25 && export JAVA_HOME=\"\$(jbang jdk home 25)\""
        if [ "$(uname -s)" = Darwin ]; then
            say "  Homebrew:                    brew install openjdk && export JAVA_HOME=\"\$(brew --prefix openjdk)/libexec/openjdk.jdk/Contents/Home\""
        else
            say "  Your package manager's OpenJDK, 22 or newer (Fedora: java-25-openjdk-headless; Debian and Ubuntu: openjdk-25-jre-headless where offered)"
        fi
        say "  A download from https://adoptium.net, with JAVA_HOME set to it"
    fi
    say "fornax uses FORNAX_JAVA if set, else \$JAVA_HOME/bin/java, else java on PATH."
}

# Whether the system's linker finds a library: 0 for yes, 1 for no, 2 when there is no ldconfig that says (musl's lists
# nothing).
linked() {
    for ldconfig in ldconfig /sbin/ldconfig /usr/sbin/ldconfig; do
        if has "$ldconfig"; then
            libraries=$("$ldconfig" -p 2> /dev/null || true)
            [ -n "$libraries" ] || return 2
            case "$libraries" in *"$1"*) return 0 ;; *) return 1 ;; esac
        fi
    done
    return 2
}

# Whether there is a Vulkan driver whose file's name has $1 in it, where the Vulkan loader looks (or NixOS or Flatpak
# puts them), or the user names the drivers, whatever they're called. Mesa's software one (lvp) is no GPU's.
# The folders are one colon-separated list, taken apart one at a time rather than split with IFS, so a folder may have a
# glob character (* ? [) in it, and an empty one (XDG_CONFIG_DIRS unset, or :: in it) is skipped.
icd() (
    [ -z "${VK_DRIVER_FILES:-}${VK_ICD_FILENAMES:-}${VK_ADD_DRIVER_FILES:-}" ] || exit 0
    dirs="${XDG_CONFIG_HOME:-${HOME:-}/.config}:${XDG_CONFIG_DIRS:-}:/etc/xdg:/etc:/usr/local/etc"
    dirs="$dirs:${XDG_DATA_HOME:-${HOME:-}/.local/share}:${XDG_DATA_DIRS:-}:/usr/local/share:/usr/share"
    dirs="$dirs:/run/opengl-driver/share:/usr/lib/x86_64-linux-gnu/GL"
    while [ -n "$dirs" ]; do
        dir=${dirs%%:*}
        case "$dirs" in *:*) dirs=${dirs#*:} ;; *) dirs= ;; esac
        [ -n "$dir" ] || continue
        for f in "$ROOT$dir"/vulkan/icd.d/*"$1"*.json; do if [ -f "$f" ]; then exit 0; fi; done
    done
    exit 1
)

# Says which GPU this machine has and what fornax runs on it, and what is missing. It looks at files only, installs
# nothing, and never fails the install. ROOT is / except in a test.
check_gpu() {
    gpus=
    for f in "$ROOT"/sys/class/drm/card[0-9]*/device/vendor; do
        [ -r "$f" ] || continue
        case "$(cat "$f" 2> /dev/null)" in
            0x1002) name=AMD ;; 0x10de) name=NVIDIA ;; 0x8086) name=Intel ;; *) continue ;;
        esac
        case " $gpus " in *" $name "*) ;; *) gpus="${gpus:+$gpus }$name" ;; esac
    done
    if linked libvulkan.so.1; then loader=yes; elif [ $? -eq 1 ]; then loader=no; else loader=unknown; fi

    if [ -n "$gpus" ]; then say "GPU:     $(echo "$gpus" | sed 's/ /, /g')"; fi
    if [ "$loader" = no ]; then
        say
        say "No Vulkan loader (libvulkan.so.1) found. fornax's engines need it, and a Vulkan driver for your GPU:"
        say "  Fedora: vulkan-loader and mesa-vulkan-drivers; Debian and Ubuntu: libvulkan1 and mesa-vulkan-drivers"
        say "  Step by step: https://fornax4j.org/docs/gpu-drivers/"
        return 0
    fi
    for gpu in $gpus; do
        case "$gpu" in
            AMD)
                if ! icd radeon && ! icd amd; then
                    say "No Vulkan driver for the AMD GPU found (Fedora and Debian: mesa-vulkan-drivers). See https://fornax4j.org/docs/gpu-drivers/"
                elif linked libamdhip64.so; then
                    say "ROCm is installed too. fornax runs on Vulkan; engines built for ROCm are faster for long video: $ROCM"
                else
                    say "fornax runs on Vulkan here. ROCm is faster for long video, and you build its engines yourself: $ROCM"
                fi
                ;;
            NVIDIA)
                if ! icd nvidia && ! icd nouveau; then
                    say "No Vulkan driver for the NVIDIA GPU found: install NVIDIA's own. See https://fornax4j.org/docs/gpu-drivers/"
                fi
                ;;
            Intel)
                if ! icd intel; then
                    say "No Vulkan driver for the Intel GPU found (Fedora and Debian: mesa-vulkan-drivers). See https://fornax4j.org/docs/gpu-drivers/"
                fi
                ;;
        esac
    done
}

# json_string S: S as a JSON string, quotes included. Fails on a control character (a newline in a folder's name), which
# would need escapes this doesn't write, so no record is better than a broken one.
json_string() {
    # tr rather than a [[:cntrl:]] pattern, which not every sh this runs in (mksh) takes
    [ "$(printf '%s' "$1" | tr -d '\001-\037\177')" = "$1" ] || return 1
    printf '"%s"' "$(printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g')"
}

# The compatibility line of version $1, as CompatibilityLine.java has it: 0.y before 1.0, else the major version
# alone. Nothing for a version that reads as no line there: a leading zero (0.04.1), a fourth number (1.2.3.4), an
# empty suffix (0.4.7-); nor, where that would need more than this checks, for one with whitespace (which it strips)
# or a major or minor of 19 digits or more (which it reads only up to a long's limit), so the record never says a line
# Fornax4j disagrees with. The case first, as grep reads one line at a time and a newline would pass it.
compat_line() {
    case $1 in *[!0-9A-Za-z.+-]*) return 0 ;; esac
    printf '%s\n' "$1" | LC_ALL=C grep -Eq \
        '^(0|[1-9][0-9]{0,17})\.(0|[1-9][0-9]{0,17})(\.(0|[1-9][0-9]*))?([-+][0-9A-Za-z.+-]+)?$' || return 0
    line_major=${1%%.*}
    line_minor=${1#*.}
    line_minor=${line_minor%%[!0-9]*}
    if [ "$line_major" = 0 ]; then echo "0.$line_minor"; else echo "$line_major"; fi
}

# write_record HOME VERSION WORK: HOME/install.json, the install record (InstallRecord.java), naming the launcher of
# HOME/fornax-cli-VERSION by its real path, never current, which the next update swaps: so the record and what it
# names change together. Written in WORK, which is in HOME, then renamed into place, so a reader sees the old record or
# the new one, never half of one. 0644: nothing in it is secret, and apps take it only when no one else could change
# it or a folder above it. Skipped, with a warning, for a folder whose name JSON would need escapes for.
write_record() {
    if ! record_launcher=$(json_string "$1/fornax-cli-$2/bin/fornax"); then
        warn "wrote no install record, as $1 has a control character in its name; apps look in $1/current too"
        return 0
    fi
    record_line=$(compat_line "$2")
    if [ -n "$record_line" ]; then record_line="\"$record_line\""; else record_line=null; fi
    {
        printf '{\n'
        printf '  "format": 1,\n'
        printf '  "launcher": %s,\n' "$record_launcher"
        printf '  "version": "%s",\n' "$2"
        printf '  "line": %s,\n' "$record_line"
        printf '  "installedBy": "install.sh",\n'
        printf '  "installedAt": "%s"\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        printf '}\n'
    } > "$3/install.json"
    chmod 644 "$3/install.json"
    mv -f "$3/install.json" "$1/install.json"
}

# fix_folder DIR NAME: takes group and others' write off DIR, one of the default discovery folders, which messages call
# NAME, when it is a real folder (not a link), this user's and not setgid; it says what it changed, or why it left DIR
# as it is. Fails when DIR isn't a real folder, is someone else's (root's is fine when nothing needs changing), or is
# left one others may change, so nothing inside it is touched. DIR is relative to a folder no one else can change
# (fix_data_dirs), so no one else can put a link in its place between these checks and the chmod, which would follow it.
fix_folder() {
    [ ! -L "$1" ] && [ -d "$1" ] || return 1
    if [ -z "$(find "$1" -prune \( -perm -g+w -o -perm -o+w \) -print)" ]; then
        # nothing to change, but gone into only when no one else could change what is in it
        [ -n "$(find "$1" -prune \( -user "$(id -u)" -o -user 0 \) -print)" ]
        return
    fi
    if [ -z "$(find "$1" -prune -user "$(id -u)" -print)" ]; then
        warn "left $2 as it is, as it isn't yours; fornax server refuses it while others may change it. If it should be yours: chmod go-w \"$2\""
        return 1
    fi
    if [ -n "$(find "$1" -prune -perm -g+s -print)" ]; then
        warn "left $2 as it is, as it is setgid (shared on purpose?); fornax server refuses it while others may change it. If it is yours alone: chmod go-w \"$2\""
        return 1
    fi
    if ! chmod go-w "$1" 2> /dev/null; then
        warn "couldn't fix $2, which fornax server refuses while others may change it: chmod go-w \"$2\""
        return 1
    fi
    say "Fixed:   chmod go-w \"$2\" (fornax server refuses a folder others may change)"
}

# Fixes the folders fornax server keeps its discovery file in by default (ServerDiscovery.defaultDataDir), which older
# versions made under the user's umask: fornax and its server folder lose group and others' write. Nothing in server is
# touched: the server makes hosts and each machine's folder in it 0700 itself, and no release made them otherwise.
# Never FORNAX_DATA_DIR's or a --data-dir; it makes no folder, follows no link, leaves server alone when fornax is left
# as others may change it, and never fails the install.
#
# chmod follows a link (GNU chmod has no way not to), so this relies on no one else being able to swap a folder for a
# link: it works in a subshell from inside the folder that holds fornax, so each path is looked up from a folder already
# checked and a folder further up swapped meanwhile changes nothing; and it touches nothing when that folder is one
# others could change (not root's or this user's, or its group or others may write it and it isn't sticky, as the
# server's own check), or server when fornax is.
fix_data_dirs() {
    case "$1" in
        linux-*)
            # XDG_DATA_HOME only when it is a full path, as the server takes it
            case "${XDG_DATA_HOME:-}" in /*) above=$XDG_DATA_HOME ;; *) above=$HOME/.local/share ;; esac ;;
        macos-*) above="$HOME/Library/Application Support" ;;
        *) return 0 ;;
    esac
    top=$above/fornax
    (
        cd -P "$above" 2> /dev/null && [ ! -L fornax ] && [ -d fornax ] || exit 0
        if [ -z "$(find . -prune \( -user "$(id -u)" -o -user 0 \) \
            \( -perm -1000 -o ! \( -perm -g+w -o -perm -o+w \) \) -print)" ]; then
            warn "left $top as it is, as others may change $above, which holds it; fornax server says what to do"
            exit 0
        fi
        fix_folder ./fornax "$top" && cd -P ./fornax && fix_folder ./server "$top/server"
    ) || true
}

main() {
    platform=$(detect_platform)
    data=${XDG_DATA_HOME:-$HOME/.local/share}
    home=${FORNAX_HOME:-$data/fornax}
    bin=${FORNAX_BIN_DIR:-$HOME/.local/bin}
    bin=${bin%/}
    version=${FORNAX_VERSION:-}
    version=${version#v}
    [ "$version" != latest ] || version=
    if [ -n "${FORNAX_DIST_URL:-}" ]; then base=${FORNAX_DIST_URL%/}
    elif [ -n "$version" ]; then base=$REPO/releases/download/v$version
    else base=$REPO/releases/latest/download
    fi

    # Folders it makes are its user's alone, whatever the umask: a server refuses to start with discovery on when a
    # folder on its data path, such as ~/.local/share, is one others could change.
    (umask 077 && mkdir -p "$home" "$bin")
    home=$(cd "$home" && pwd -P)

    # Refuse before downloading anything to replace a fornax this script didn't put there (Fornax4j Studio's launcher,
    # say). Its own link points at $home/current/bin/fornax.
    link=$bin/fornax
    if [ -e "$link" ] || [ -L "$link" ]; then
        if [ ! -L "$link" ] || [ "$(readlink "$link")" != "$home/current/bin/fornax" ]; then
            die "$link is already there and isn't this script's link (it may be Fornax4j Studio's fornax). Remove it, or set FORNAX_BIN_DIR to another folder."
        fi
    fi
    if [ -e "$home/current" ] && [ ! -L "$home/current" ]; then
        die "$home/current is there and isn't a link; set FORNAX_HOME to another folder"
    fi

    work=$(mktemp -d "$home/.install.XXXXXX")
    trap 'rm -rf "$work"' EXIT
    trap 'exit 130' INT TERM

    say "Fornax:  ${version:-latest} for $platform, from $base"
    fetch "$base/SHA256SUMS" "$work/SHA256SUMS" ||
        die "no SHA256SUMS at $base. Releases before 0.3.0 have no fornax-cli download; other ways to get fornax: https://fornax4j.org/docs/guides/cli/#installing-it"

    # The zip for this platform: "<sha256>  fornax-cli-<version>-<platform>.zip" (or "*fornax-cli-..." in binary mode)
    line=$(awk -v suffix="-$platform.zip" '{ f = $2; sub(/^\*/, "", f) }
        f ~ /^fornax-cli-/ && length(f) > length(suffix) && substr(f, length(f) - length(suffix) + 1) == suffix { print $1, f; exit }' "$work/SHA256SUMS")
    [ -n "$line" ] || die "$base has no fornax-cli download for $platform (SHA256SUMS lists none)"
    want=$(echo "${line%% *}" | tr 'A-F' 'a-f')
    zip=${line#* }
    found=${zip#fornax-cli-}
    found=${found%-"$platform".zip}
    echo "$found" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$' || die "not a version: $found (from $zip)"
    echo "$want" | grep -Eq '^[0-9a-f]{64}$' || die "not a SHA-256 for $zip in SHA256SUMS: $want"
    [ -z "$version" ] || [ "$version" = "$found" ] || die "asked for $version, but $base has $zip"
    version=$found

    say "Downloading $zip"
    fetch "$base/$zip" "$work/$zip" progress || die "couldn't download $base/$zip"
    got=$(sha256 "$work/$zip")
    [ "$got" = "$want" ] || die "$zip's SHA-256 is $got, but SHA256SUMS says $want: not installing it"
    say "SHA-256: $got, as SHA256SUMS says"

    mkdir "$work/unpacked"
    unpack "$work/$zip" "$work/unpacked"
    dist=$work/unpacked/fornax-cli-$version
    if [ ! -f "$dist/bin/fornax" ] || [ ! -f "$dist/lib/fornax-cli-$version.jar" ]; then
        die "$zip doesn't hold fornax-cli-$version/bin/fornax and lib/fornax-cli-$version.jar"
    fi
    chmod +x "$dist/bin/fornax"  # python3's zipfile doesn't keep the mode

    target=$home/fornax-cli-$version
    rm -rf "$target"
    mv "$dist" "$target"
    write_record "$home" "$version" "$work"
    ln -sfn "fornax-cli-$version" "$home/current"
    for old in "$home"/fornax-cli-*; do
        if [ -d "$old" ] && [ "$old" != "$target" ]; then rm -rf "$old"; fi
    done
    ln -sfn "$home/current/bin/fornax" "$link"
    say "Installed fornax $version in $target, linked from $link"
    fix_data_dirs "$platform"

    check_java
    case "$platform" in linux-*) check_gpu ;; esac

    say
    case ":$PATH:" in
        *":$bin:"*)
            first=$(command -v fornax || true)
            if [ -n "$first" ] && [ "$first" != "$link" ]; then
                say "Another fornax comes first on PATH: $first. Run this one as $link, or put $bin earlier on PATH."
            else
                say "Run: fornax chat qwen3-4b \"Write a haiku about a kiln\""
            fi
            ;;
        *)
            case "$bin" in "$HOME"/*) shown=\$HOME${bin#"$HOME"} ;; *) shown=$bin ;; esac
            say "$bin isn't on your PATH. Add this line to your shell's startup file (~/.zshrc, ~/.bashrc, ...):"
            say
            say "  export PATH=\"$shown:\$PATH\""
            say
            say "Then: fornax chat qwen3-4b \"Write a haiku about a kiln\""
            ;;
    esac
}

# Everything runs from here, so a download cut short runs nothing.
main "$@"
