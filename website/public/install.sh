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
#      (the launcher's path and the version, so apps that start the shared Fornax4j server find it; there even when
#      FORNAX_HOME puts the versions elsewhere, and an install.json an earlier version wrote in FORNAX_HOME is removed
#      once the new one is in place), points
#      ~/.local/share/fornax/current at it, deletes the versions it installed there before, and links
#      ~/.local/bin/fornax to current/bin/fornax. ~ is your account's home from the user database (getent passwd on
#      Linux, dscl on macOS), never HOME or XDG_DATA_HOME, so every app on the account finds the install there: setting
#      HOME doesn't move it (FORNAX_HOME and FORNAX_BIN_DIR below do), and with no usable home there (none, not a full
#      path, not there, not writable, or /) it stops, saying why, with no fallback to HOME. One
#      that an earlier version made under XDG_DATA_HOME is left as it is, and named, with how to remove it. Every
#      app keeps fine-tune sets in ~/.local/share/fornax/sets, whatever FORNAX_HOME says: sets an earlier
#      install kept in FORNAX_HOME or under XDG_DATA_HOME are moved there (renamed, on the same file system) when
#      that folder has none, else named, with where to move them. Nothing is deleted;
#   5. looks for Java 22 or newer, which fornax runs on, and if there is none says how to get one. It installs no Java;
#   6. on Linux, looks which GPU this is and whether its driver is there, and says what is missing. It installs no
#      driver;
#   7. keeps the shared server where your environment put it before: when HF_HUB_CACHE or HF_HOME names another
#      Hugging Face cache than ~/.cache/huggingface, or (on Linux) XDG_DATA_HOME held the shared server's folder
#      ($XDG_DATA_HOME/fornax/server), it writes model-cache or data-dir into your shared-server.properties
#      (~/.config/fornax4j on Linux, ~/Library/Application Support/fornax4j on macOS), as neither variable moves the
#      shared server now; only a key no config names yet, appended, nothing moved, and it says what it wrote;
#   8. fixes the folders `fornax server` keeps its discovery file in by default, which older versions made under your
#      umask, so the server, which refuses a folder others could change, starts: fornax and fornax/server lose group
#      and others' write. Nothing inside server is touched: the server makes hosts and each machine's folder in it 700
#      itself. Only the platform's default ones (on macOS, in ~/Library/Application Support/fornax), only your own real
#      folders, never through a link, none when others could change the folder that holds fornax, and it says what it
#      changed.
#
# It needs no root, writes only into those folders, changes no other folder's mode than in 8, and edits no shell
# startup file: when ~/.local/bin isn't on PATH, it prints the line to add. Run it again to update fornax. To uninstall,
# delete ~/.local/share/fornax, which holds the install record and the fine-tune sets, and ~/.local/bin/fornax, and
# the FORNAX_HOME folder below and the fornax link in FORNAX_BIN_DIR if you set them; on macOS, also
# ~/Library/Application Support/fornax, where `fornax server` saves its pins.
#
#   FORNAX_VERSION   the release to install, such as 0.4.11 (default: the latest)
#   FORNAX_HOME      the folder the versions go in, a full path (default: ~/.local/share/fornax under your account's
#                    home; taken as unset when it isn't a full path). The install record stays in
#                    ~/.local/share/fornax, naming the launcher in FORNAX_HOME, so apps find it there
#   FORNAX_BIN_DIR   the folder the fornax link goes in (default: ~/.local/bin under your account's home)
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
# The Mac's java stub, which SIP protects; tests point it at a stand-in.
JAVA_STUB=${FORNAX_TEST_JAVA_STUB:-/usr/bin/java}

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

# sha256 FILE: FILE's SHA-256, in hex. Read from stdin, so each tool prints the hash then a name of its own ("  -",
# " *stdin"): given the path, GNU sha256sum escapes a name with a backslash in it, and puts a \ before the hash.
sha256() {
    if has sha256sum; then sha256sum < "$1" | cut -d ' ' -f 1
    elif has shasum; then shasum -a 256 < "$1" | cut -d ' ' -f 1
    elif has openssl; then openssl dgst -sha256 -r < "$1" | cut -d ' ' -f 1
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

# find_java: sets java to the Java fornax would run on (FORNAX_JAVA, else $JAVA_HOME/bin/java, else java on PATH),
# from to where it came from, and major to its major version (nothing when it doesn't run).
find_java() {
    if [ -n "${FORNAX_JAVA:-}" ]; then java=$FORNAX_JAVA; from=FORNAX_JAVA
    elif [ -n "${JAVA_HOME:-}" ]; then java=$JAVA_HOME/bin/java; from=JAVA_HOME
    else java=$(command -v java || true); from=PATH
    fi
    major=
    if [ -n "$java" ] && has "$java"; then major=$(java_major "$java" || true); fi
}

# render_java LAUNCHER: writes the Java found (find_java), when it is 22 or newer, into LAUNCHER as its default
# (@FORNAX_JAVA@), by its full path, single-quoted for the shell, so fornax, and the shared server an app starts
# through it with none of the app's JAVA_HOME (#1261), run on it. FORNAX_JAVA still overrides it. Sets rendered to the
# path written, or nothing when none is (no Java fit to run, or one that can't be named on one line): the launcher then
# finds Java as before.
render_java() {
    rendered=
    find_java
    [ -n "$major" ] && [ "$major" -ge 22 ] 2> /dev/null || return 0
    case "$java" in */*) java_path=$java ;; *) java_path=$(command -v "$java" || true) ;; esac
    [ -n "$java_path" ] || return 0
    case "$java_path" in /*) ;; *) java_path=$(cd "$(dirname "$java_path")" 2> /dev/null && pwd)/$(basename "$java_path") ;; esac
    case "$java_path" in /*) ;; *) return 0 ;; esac
    # macOS's java stub runs a Java of java_home's with the DYLD_* variables taken out, so the shared server's
    # library-path wouldn't reach it: that Java is written in instead, when java_home names one that runs as 22 or
    # newer (without --failfast, java_home names its default when none matches, and exits 0)
    if [ "$java_path" = "$JAVA_STUB" ] && [ "$(uname -s)" = Darwin ]; then
        java_dir=$("$JAVA_HOME_TOOL" --failfast -v 22+ 2> /dev/null || true)
        case "$java_dir" in
            /*) if has "$java_dir/bin/java" && [ "$(java_major "$java_dir/bin/java" || true)" -ge 22 ] 2> /dev/null; then
                java_path=$java_dir/bin/java
            fi ;;
        esac
    fi
    case "$java_path" in *"
"*) return 0 ;; esac
    quoted=$(printf '%s\n' "$java_path" | sed "s/'/'\\\\''/g")
    FORNAX_PLACEHOLDER="FORNAX_DEFAULT_JAVA='@FORNAX_JAVA@'" FORNAX_RENDERED="FORNAX_DEFAULT_JAVA='$quoted'" \
        awk '$0 == ENVIRON["FORNAX_PLACEHOLDER"] { print ENVIRON["FORNAX_RENDERED"]; next } { print }' "$1" > "$1.rendered" &&
        mv "$1.rendered" "$1" && chmod +x "$1" && rendered=$java_path
}

# Says whether the Java fornax will find is 22 or newer, and how to get one if it isn't. Never fails the install.
check_java() {
    find_java
    if [ -n "$major" ] && [ "$major" -ge 22 ]; then
        say "Java:    $major, at $java (from $from)"
        if [ -n "$rendered" ]; then say "         written into the launcher: $rendered (fornax, and the shared server, run on it)"; fi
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

# write_record RECORDS HOME VERSION WORK: RECORDS/install.json, the install record (InstallRecord.java), naming the
# launcher of HOME/fornax-cli-VERSION by its real path, never current, which the next update swaps: so the record and
# what it names change together. RECORDS is the account's ~/.local/share/fornax, which is HOME unless FORNAX_HOME moved
# the versions (#1261). Written in WORK, which is in RECORDS, then renamed into place, so a reader sees the old record
# or the new one, never half of one. 0644: nothing in it is secret, and apps take it only when no one else could
# change it or a folder above it. Skipped, with a warning, for a folder whose name JSON would need escapes for.
write_record() {
    recorded=
    if ! record_launcher=$(json_string "$2/fornax-cli-$3/bin/fornax"); then
        warn "wrote no install record, as $2 has a control character in its name; apps look in $2/current too"
        return 0
    fi
    {
        printf '{\n'
        printf '  "format": 1,\n'
        printf '  "launcher": %s,\n' "$record_launcher"
        printf '  "version": "%s",\n' "$3"
        printf '  "installedBy": "install.sh",\n'
        printf '  "installedAt": "%s"\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        printf '}\n'
    } > "$4/install.json"
    chmod 644 "$4/install.json"
    mv -f "$4/install.json" "$1/install.json"
    recorded=yes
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

# Fixes the folders fornax server keeps its discovery file in by default, the shared server's default under the home
# (SharedLocations: ~/.local/share/fornax/server, or ~/Library/Application Support/fornax/server on macOS, which
# XDG_DATA_HOME no longer moves), which older versions made under the user's umask: fornax and its server folder lose
# group and others' write. Nothing in server is touched: the server makes hosts and each machine's folder in it 0700
# itself, and no release made them otherwise. Never FORNAX_DATA_DIR's, a --data-dir, or a data-dir that a
# shared-server.properties names; it makes no folder, follows no link, leaves server alone when fornax is left as others
# may change it, and never fails the install.
#
# chmod follows a link (GNU chmod has no way not to), so this relies on no one else being able to swap a folder for a
# link: it works in a subshell from inside the folder that holds fornax, so each path is looked up from a folder already
# checked and a folder further up swapped meanwhile changes nothing; and it touches nothing when that folder is one
# others could change (not root's or this user's, or its group or others may write it and it isn't sticky, as the
# server's own check), or server when fornax is.
fix_data_dirs() {
    case "$1" in
        linux-*) above=$account/.local/share ;;
        macos-*) above="$account/Library/Application Support" ;;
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

# account_home: sets account to this account's home as the user database has it: getent passwd on Linux and the
# others, dscl's NFSHomeDirectory on macOS, searched in every directory node as getpwuid is (a network account's too). Never HOME, which whatever runs this may set: apps find the install, and the
# shared server's data, under the account's home whatever their own HOME is (#1261). Dies when there is none.
account_home() {
    user=$(id -un) || die "can't tell which user this is (id -un failed)"
    case "$(uname -s)" in
        Darwin) account=$(dscl /Search -read "/Users/$user" NFSHomeDirectory 2> /dev/null |
            awk 'NR == 1 { sub(/^NFSHomeDirectory:[ ]*/, ""); if ($0 != "") { print; exit } next } { sub(/^[ ]+/, ""); print; exit }') || account= ;;
        *) account=$(getent passwd "$user" 2> /dev/null | cut -d: -f6) || account= ;;
    esac
    case "$account" in
        /*) ;;
        '') die "can't find the home of the user $user in the user database (getent passwd, or dscl on macOS): fornax installs under it, whatever HOME says. Give $user an entry with its home there (for a container's arbitrary uid, a line in /etc/passwd)" ;;
        *) die "the user database gives $account as the home of the user $user, which isn't a full path: fornax installs under it, whatever HOME says. Give $user a home that is a full path" ;;
    esac
    while [ "${account%/}" != "$account" ]; do account=${account%/}; done
    # Never /, nor a home made here: either would put the install where no one meant it to be.
    [ -n "$account" ] || die "the user database gives / as the home of the user $user: fornax installs under it, whatever HOME says, and won't write in /. Give $user a home of its own"
    [ -d "$account" ] || die "the home of the user $user in the user database, $account, isn't there: fornax installs under it, whatever HOME says. Make it, or give $user a home that is there"
}

# install_home: sets home to the folder the versions go in: FORNAX_HOME, else ~/.local/share/fornax under the
# account's home (account_home); and records to the folder the install record goes in, ~/.local/share/fornax under the
# account's home whatever FORNAX_HOME says, so that apps, and the shared server, find the one record (#1261).
# XDG_DATA_HOME moves neither (#1261). A FORNAX_HOME that isn't a full path is taken as unset: a relative one would be
# under the folder this was run in, which an app reading the record can't know. InstallRecord.java finds both by the
# same rules, which InstallScriptTest checks against this.
install_home() {
    account_home
    records=$account/.local/share/fornax
    case "${FORNAX_HOME:-}" in /*) home=$FORNAX_HOME ;; *) home=$records ;; esac
}

# legacy_home: sets legacy to $XDG_DATA_HOME/fornax when an earlier install.sh installed there (FORNAX_HOME unset,
# XDG_DATA_HOME a full path, and a record or current link in it) and it isn't home; else to nothing.
legacy_home() {
    legacy=
    case "${FORNAX_HOME:-}" in /*) return 0 ;; esac
    case "${XDG_DATA_HOME:-}" in /*) ;; *) return 0 ;; esac
    old=${XDG_DATA_HOME%/}/fornax
    [ -f "$old/install.json" ] || [ -L "$old/current" ] || return 0
    # by its real path, as the earlier install.sh wrote it in the fornax link
    old=$(cd "$old" 2> /dev/null && pwd -P) || return 0
    [ "$old" != "$home" ] || return 0
    legacy=$old
}

# earlier_home: sets earlier to the install home the account's record names (HOME/fornax-cli-VERSION/bin/fornax, as
# write_record writes it) when that is a folder other than home: an install made with another FORNAX_HOME, or none,
# whose versions this run leaves; else to nothing.
earlier_home() {
    earlier=
    [ -f "$records/install.json" ] || return 0
    named=$(sed -n 's/^  "launcher": "\(.*\)",$/\1/p' "$records/install.json" | head -n 1)
    case "$named" in *\\*) return 0 ;; esac   # a name with escapes in JSON: left unnamed
    named=${named%/bin/fornax}
    case "${named##*/}" in fornax-cli-*) named=${named%/*} ;; *) return 0 ;; esac
    if [ -n "$named" ] && [ "$named" != "$home" ] && [ -d "$named" ]; then earlier=$named; fi
}

# device PATH: the file system PATH is on, by its device number (GNU stat, else BSD stat); nothing when neither tells.
device() {
    stat -c %d "$1" 2> /dev/null || stat -f %d "$1" 2> /dev/null || true
}

# move_sets: Fornax4j keeps fine-tune sets in the account's own folder, $records/sets, for every app, whatever
# FORNAX_HOME or XDG_DATA_HOME says (#1261). Sets an earlier install kept elsewhere are the candidates: $FORNAX_HOME/sets when
# FORNAX_HOME is set, and $XDG_DATA_HOME/fornax/sets, where Fornax4j kept them up to 0.4.8 without FORNAX_HOME, each by
# its real path and only when it isn't the account's. When the account's sets folder is missing or empty and there is
# exactly one candidate, a real folder on the same file system, it is renamed into place: one rename, which either
# happens or doesn't, never a copy and delete that could stop half-way. Otherwise the candidates are named, with where
# to move what to keep. Nothing is ever deleted (but the account's empty sets folder, to rename into its place).
move_sets() {
    account_sets=$records/sets
    candidates=
    count=0
    for c in ${FORNAX_HOME:+"$home/sets"} ${XDG_DATA_HOME:+"${XDG_DATA_HOME%/}/fornax/sets"}; do
        case "$c" in /*) ;; *) continue ;; esac
        [ -d "$c" ] || continue
        real=$(cd "$c" 2> /dev/null && pwd -P) || continue
        [ "$real" != "$account_sets" ] || continue
        if [ "$count" -eq 1 ] && [ "$real" = "$first" ]; then continue; fi
        first=$real
        if [ -L "$c" ]; then candidate=$c; else candidate=$real; fi
        candidates="$candidates
  $candidate"
        count=$((count + 1))
    done
    [ "$count" -gt 0 ] || return 0
    # one rename: the folder, the folder it is in and the account's on one file system (a folder that is a mount
    # point of its own can't be renamed, and mv would copy it instead)
    if [ "$count" -eq 1 ] && [ ! -L "$candidate" ] && [ ! -L "$account_sets" ]; then
        from=$(device "$candidate")
        if [ -n "$from" ] && [ "$from" = "$(device "${candidate%/*}/.")" ] && [ "$from" = "$(device "$records")" ]; then
            emptied=
            if [ -d "$account_sets" ] && rmdir "$account_sets" 2> /dev/null; then emptied=yes; fi
            if [ ! -e "$account_sets" ] && mv "$candidate" "$account_sets" 2> /dev/null; then
                say
                say "Moved the fine-tune sets in $candidate to $account_sets, where Fornax4j keeps them now."
                return 0
            fi
            if [ -n "$emptied" ] && [ ! -e "$account_sets" ]; then (umask 077 && mkdir "$account_sets") || true; fi
        fi
    fi
    say
    say "Fornax4j keeps fine-tune sets in $account_sets now. These earlier ones aren't used:$candidates"
    say "Move what you want to keep into $account_sets (nothing was moved or deleted)."
}

# names_key KEY FILE: whether FILE, a shared-server.properties, gives KEY (a line "KEY = ...", "KEY: ..." or "KEY ...").
names_key() {
    [ -f "$2" ] && grep -Eq "^[[:space:]]*$1([[:space:]]*[=:]|[[:space:]]|\$)" "$2" 2> /dev/null
}

# same_dir A B: whether A and B name one folder: the same path, or the same real path when both are there.
same_dir() {
    [ "${1%/}" = "${2%/}" ] && return 0
    [ -d "$1" ] && [ -d "$2" ] && [ "$(cd -P "$1" 2> /dev/null && pwd)" = "$(cd -P "$2" 2> /dev/null && pwd)" ]
}

# safe_folders DIR: whether DIR, where it is there, and every folder above it are root's or this user's and written by
# no one else (or sticky), as the shared server's check of its config has it (SharedLocations): a config in a folder
# that fails it is refused, which would stop a server that runs today. A link is followed, as the server follows it.
safe_folders() {
    d=$1
    while :; do
        if [ -e "$d" ]; then
            [ -d "$d" ] || return 1
            [ -n "$(find "$d/." -prune \( -user "$(id -u)" -o -user 0 \) \
                \( -perm -1000 -o ! \( -perm -g+w -o -perm -o+w \) \) -print 2> /dev/null)" ] || return 1
        fi
        [ "$d" != / ] || return 0
        d=${d%/*}
        [ -n "$d" ] || d=/
    done
}

# record_setting KEY VALUE WHAT: writes "KEY = VALUE" into the user's shared-server.properties ($user_file), WHAT being
# what it keeps ("HF_HOME's cache"), unless a config names KEY already: the machine's ($machine_file), which wins, or
# the user's, whose keys are never changed. Appended, so the rest of the file stays as it is; the folder and file made
# 0700 and 0600; a backslash escaped, as a properties file reads one. Says what it wrote, or why it wrote nothing.
record_setting() {
    names_key "$1" "$machine_file" && return 0
    if [ -f "$machine_file" ] &&
        ! grep -Eq '^[[:space:]]*allow-user-config([[:space:]]*[=:][[:space:]]*|[[:space:]]+)true[[:space:]]*$' "$machine_file" 2> /dev/null; then
        say
        say "The shared server's $1 isn't recorded as $2 ($3): this machine's config, $machine_file,"
        say "doesn't let your own config set it (allow-user-config). Ask whoever looks after this machine."
        return 0
    fi
    names_key "$1" "$user_file" && return 0
    case "$2" in *"
"*) return 0 ;; esac
    if [ -L "$user_file" ] || { [ -e "$user_file" ] && [ ! -f "$user_file" ]; } || ! safe_folders "$user_config"; then
        warn "didn't record $1 = $2 in $user_file, which the shared server would refuse (a link, or in a folder others may change); set it there yourself (https://fornax4j.org/docs/guides/shared-server-config/)"
        return 0
    fi
    value=$(printf '%s\n' "$2" | sed 's/\\/\\\\/g')
    # a file whose last line has no newline gets one first, read before the append rather than inside it
    lead=
    if [ -s "$user_file" ] && [ -n "$(tail -c 1 "$user_file" 2> /dev/null)" ]; then lead='
'; fi
    if ! (
        umask 077
        mkdir -p "$user_config" &&
            printf '%s%s = %s\n' "$lead" "$1" "$value" >> "$user_file"
    ) 2> /dev/null; then
        warn "couldn't record $1 = $2 in $user_file; set it there yourself (https://fornax4j.org/docs/guides/shared-server-config/)"
        return 0
    fi
    say
    say "Recorded $1 = $2 in $user_file, so the shared server keeps using $3:"
    say "it no longer follows your shell's environment (https://fornax4j.org/docs/guides/shared-server-config/)."
}

# record_locations PLATFORM: keeps what this shell's environment gave the shared server before #1261, which no longer
# moves it, by writing it into the user's shared-server.properties (record_setting), where no config names it yet:
#   - model-cache, the Hugging Face home whose hub folder HF_HUB_CACHE names, else HF_HOME, when it isn't the default
#     (~/.cache/huggingface under the account's home). An HF_HUB_CACHE whose last folder isn't "hub" is no Hugging
#     Face home's, so isn't recorded, but said;
#   - data-dir, $XDG_DATA_HOME/fornax/server on Linux, where the shared server kept its pins, when that folder is there
#     and isn't the default (~/.local/share/fornax/server). Nothing is moved.
# The user's file is the one SharedLocations reads: ~/.config/fornax4j on Linux, ~/Library/Application Support/fornax4j
# on macOS, under the account's home; the machine's, /etc/fornax4j.
record_locations() {
    case "$1" in
        linux-*) user_config=$account/.config/fornax4j ;;
        macos-*) user_config="$account/Library/Application Support/fornax4j" ;;
        *) return 0 ;;
    esac
    user_file=$user_config/shared-server.properties
    machine_file=$ROOT/etc/fornax4j/shared-server.properties
    hub=
    if [ -n "${HF_HUB_CACHE:-}" ]; then hub=${HF_HUB_CACHE%/}; from=HF_HUB_CACHE
    elif [ -n "${HF_HOME:-}" ]; then hub=${HF_HOME%/}/hub; from=HF_HOME
    fi
    case "$hub" in
        '') ;;
        /*/hub)
            cache=${hub%/hub}
            same_dir "$cache" "$account/.cache/huggingface" ||
                record_setting model-cache "$cache" "the Hugging Face cache $from names, $hub"
            ;;
        /*)
            say
            say "HF_HUB_CACHE is $hub, which the shared server no longer reads: it reads the hub folder of the"
            say "model-cache shared-server.properties names, and this one isn't a folder named hub, so it isn't"
            say "recorded. Move it, or link a hub folder to it (https://fornax4j.org/docs/guides/shared-server-config/)."
            ;;
        *) warn "$from isn't a full path ($hub), so it isn't recorded as the shared server's model-cache" ;;
    esac
    case "$1" in linux-*) ;; *) return 0 ;; esac
    case "${XDG_DATA_HOME:-}" in /*) ;; *) return 0 ;; esac
    data=${XDG_DATA_HOME%/}/fornax/server
    if [ -d "$data" ] && ! same_dir "$data" "$account/.local/share/fornax/server"; then
        record_setting data-dir "$data" "its pins in $data, where XDG_DATA_HOME put them"
    fi
}

main() {
    platform=$(detect_platform)
    install_home
    case "${FORNAX_HOME:-}" in
        '' | /*) ;;
        *) warn "FORNAX_HOME isn't a full path ($FORNAX_HOME), so it is taken as unset: installing in $home" ;;
    esac
    bin=${FORNAX_BIN_DIR:-$account/.local/bin}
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
    (umask 077 && mkdir -p "$records") ||
        die "can't make $records, where the install record goes under the home of the user $user, $account, whatever HOME, FORNAX_HOME or FORNAX_BIN_DIR says. Give $user a home it can write"
    (umask 077 && mkdir -p "$home" "$bin") ||
        die "can't make $home or $bin: set FORNAX_HOME or FORNAX_BIN_DIR to a folder you can write"
    home=$(cd "$home" && pwd -P)
    records=$(cd "$records" && pwd -P)
    legacy_home
    earlier_home

    # Refuse before downloading anything to replace a fornax this script didn't put there (Fornax4j Studio's launcher,
    # say). Its own link points at $home/current/bin/fornax.
    link=$bin/fornax
    if [ -e "$link" ] || [ -L "$link" ]; then
        # this script's link, or an earlier one's to the install under XDG_DATA_HOME, which this one replaces
        if [ ! -L "$link" ] || { [ "$(readlink "$link")" != "$home/current/bin/fornax" ] &&
            { [ -z "$legacy" ] || [ "$(readlink "$link")" != "$legacy/current/bin/fornax" ]; }; }; then
            die "$link is already there and isn't this script's link (it may be Fornax4j Studio's fornax). Remove it, or set FORNAX_BIN_DIR to another folder."
        fi
    fi
    if [ -e "$home/current" ] && [ ! -L "$home/current" ]; then
        die "$home/current is there and isn't a link; set FORNAX_HOME to another folder"
    fi

    work=$(mktemp -d "$home/.install.XXXXXX")
    record_work=$work
    trap 'rm -rf "$work" "$record_work"' EXIT
    trap 'exit 130' INT TERM
    # the record is renamed into place from a folder beside it, so the rename is atomic on that file system too
    if [ "$records" != "$home" ]; then record_work=$(mktemp -d "$records/.install.XXXXXX"); fi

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
    render_java "$dist/bin/fornax"

    target=$home/fornax-cli-$version
    rm -rf "$target"
    mv "$dist" "$target"
    write_record "$records" "$home" "$version" "$record_work"
    # An install.sh up to 0.4.8 wrote the record in FORNAX_HOME, where nothing reads it first now: the one just written
    # in the account's home names this install, so the old one, which names a version this run deletes, is removed
    # rather than moved, and is never left as the only record. Kept when no new one was written.
    moved_record=
    if [ -n "$recorded" ] && [ "$records" != "$home" ] &&
        { [ -e "$home/install.json" ] || [ -L "$home/install.json" ]; }; then
        if rm -f "$home/install.json" 2> /dev/null; then moved_record=yes
        else warn "couldn't remove the record an earlier install.sh wrote in $home/install.json; apps read $records/install.json first"
        fi
    fi
    ln -sfn "fornax-cli-$version" "$home/current"
    for old in "$home"/fornax-cli-*; do
        if [ -d "$old" ] && [ "$old" != "$target" ]; then rm -rf "$old"; fi
    done
    ln -sfn "$home/current/bin/fornax" "$link"
    say "Installed fornax $version in $target, linked from $link"
    if [ "$records" != "$home" ] && [ -n "$recorded" ]; then
        say "Recorded in $records/install.json, where apps and the shared server find it"
    fi
    if [ -n "$moved_record" ]; then
        say "Removed the record an earlier install.sh wrote in $home/install.json: the one above replaces it"
    fi
    if [ -n "$legacy" ]; then
        say
        say "An earlier fornax is installed in $legacy, under XDG_DATA_HOME, which no longer moves where fornax"
        say "installs: this one is in $home, under your account's home, and apps use it first. Remove the old one:"
        say
        say "  rm -rf \"$legacy\"/fornax-cli-* \"$legacy/current\" \"$legacy/install.json\""
        if [ -d "$legacy/server" ]; then
            say
            say "Its server folder, $legacy/server, holds the shared server's pins from before: keep it as data-dir in"
            say "shared-server.properties, or move it (https://fornax4j.org/docs/guides/shared-server-config/)."
        fi
    fi
    if [ -n "$earlier" ]; then
        say
        say "The install record named an earlier fornax in $earlier: it names this one now. Remove the old one:"
        say
        say "  rm -rf \"$earlier\"/fornax-cli-* \"$earlier/current\""
    fi
    move_sets
    record_locations "$platform"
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
