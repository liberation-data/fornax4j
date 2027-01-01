---
title: Fornax4j Shared Runtime Specification (F4J-001)
description: How every app shares Fornax4j. The contract for apps that use Fornax4j on a desktop machine, a draft until 1.0. Find and join the one shared server, offer to install it when there is none, update it, share its models and the GPU, and opt out.
---

Fornax4j is a shared resource on each machine. Every app that uses it is a client of one Fornax4j Server per account,
not the owner of a private copy, so each model is downloaded once, loaded once and given its turns of the GPU in a known
order. This page is the contract an app follows to take part, in any language. The words MUST, MUST NOT, SHOULD and
MAY mean what [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119) says they mean.

This page is the Fornax4j Shared Runtime Specification, F4J-001. It is a draft until Fornax4j 1.0, when it becomes
F4J-001 1.0, versioned from then. Until then it may change in any way, and its changes aren't tracked or versioned.

## 1. Spec version and status

- **Draft until Fornax4j 1.0, when it becomes F4J-001 1.0, versioned from then.** Before 1.0 any part of this spec
  may change, and changes aren't tracked or versioned. Its design is discussed on
  [#1024](https://github.com/liberation-data/fornax4j/issues/1024).
- **Java 22 or newer for fornax-api.** fornax-api is compiled for Java 22 (class file version 66), so an app on Java 21
  or older can't load it. A client in another language needs no Java: the server runs on its own Java (section 3).
- <a id="rule-1-1" href="#rule-1-1">**Rule 1.1**</a> The discovery file (`server.json`) and the install record
  (`install.json`) carry their own `"format": 1`. A reader MUST treat a file of a format it doesn't know as missing, and
  MUST ignore fields it doesn't know.

## 2. Find and join the running server

In Java, `Fornax.shared()` or `SharedServer.connect()` in fornax-api does all of this section and the start in
section 3 ([Join the shared server](/docs/guides/fornax-api/#join-the-shared-server)). A client in another language
does the same steps itself.

### Where to look

The server writes `server.json` in a folder named for the machine inside its data directory:
`<data directory>/hosts/<host>/server.json`. [Find the running server](/docs/guides/openai-server/#find-the-running-server-serverjson)
gives the full rules. In short:

| OS | Default data directory |
|---|---|
| Linux | `~/.local/share/fornax/server` |
| macOS | `~/Library/Application Support/fornax/server` |
| Windows | `~\AppData\Local\fornax\server` |

- <a id="rule-2-1" href="#rule-2-1">**Rule 2.1**</a> `~` MUST be the account's home as the OS records it (the passwd
  entry on Linux and macOS, the profile folder on Windows), never `HOME`, `user.home` or `XDG_DATA_HOME`. An app in a
  sandbox with its own `HOME` still finds the same server.
- <a id="rule-2-2" href="#rule-2-2">**Rule 2.2**</a> The data directory MUST be read from `data-dir` in
  `shared-server.properties` when that sets it: the machine's file, then the account's, with the machine's winning
  unless it allows the account's ([Shared server config](/docs/guides/shared-server-config/)).
- <a id="rule-2-3" href="#rule-2-3">**Rule 2.3**</a> `FORNAX_DATA_DIR` names another data directory, and so another
  server, of the app's own. An app SHOULD honour it, as the Java client does.
- <a id="rule-2-4" href="#rule-2-4">**Rule 2.4**</a> `<host>` is the normalised host name, by the five steps and test
  vectors on the [`server.json`](/docs/guides/openai-server/#find-the-running-server-serverjson) page. A client MUST get
  the same folder name as the Java client for every input in those vectors.

### What the file holds

An example (every value in it is made up):

```json
{
  "format": 1,
  "url": "http://127.0.0.1:54154",
  "port": 54154,
  "pid": 41237,
  "version": "0.4.14",
  "token": "kM3v...43 characters, base64url, no padding",
  "started": "2026-12-18T05:12:09Z",
  "pidStarted": "2026-12-18T05:12:07.412Z"
}
```

As a JSON schema:

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "Fornax4j server.json, format 1",
  "type": "object",
  "required": ["format", "url", "port", "pid", "version", "token", "started"],
  "properties": {
    "format": { "const": 1 },
    "url": { "type": "string", "pattern": "^http://(127\\.0\\.0\\.1|\\[::1\\]):[0-9]{1,5}$" },
    "port": { "type": "integer", "minimum": 1, "maximum": 65535 },
    "pid": { "type": "integer", "minimum": 1 },
    "version": { "type": "string" },
    "token": { "type": "string", "pattern": "^[A-Za-z0-9_-]+$" },
    "started": { "type": "string", "format": "date-time" },
    "pidStarted": { "type": "string", "format": "date-time" }
  },
  "additionalProperties": true
}
```

<a id="rule-2-5" href="#rule-2-5">**Rule 2.5**</a> `pidStarted` is left out where the OS doesn't report it, and is
information only: a client MUST NOT use it in place of the proof below.

### How the server writes it

The server, not the app, does this. An app relies on it:

1. It takes an exclusive lock on `server.lock` beside the file and holds it until it exits. The OS lets the lock go if
   the process dies.
2. If the lock is held, another server for this data directory is running or starting: the new one waits up to 10 s,
   then exits with code 3. So two apps that start a server at once end up on one.
3. On POSIX it makes `hosts/` and the machine's folder 0700, and refuses to start when a folder on the path could be
   changed by someone else.
4. Once listening, it writes `server.json.tmp` with owner-only access (0600 on POSIX, an owner-only ACL on Windows) and
   renames it over `server.json`, so a reader never sees half a file.
5. On a clean exit it deletes `server.json` if the file still names its own pid. The lock file stays.

### How an app reads it

<a id="rule-2-6" href="#rule-2-6">**Rule 2.6**</a> An app MUST take these steps, in order, before it sends the token
anywhere:

1. **Read the file without following links.** No file, or not format 1: no server.
2. **Check the file.** It is no server, and the app MUST NOT use it, when any of these holds:
   - it is a symbolic link, or not a regular file;
   - its owner isn't the user the app runs as;
   - on POSIX, its group or others may read or write it;
   - on POSIX, its folder isn't the user's, or its group or others may write it, or any folder or link on the way to it
     isn't root's or the user's and written by no one else (a sticky folder such as `/tmp` may be passed through);
   - reading it takes more than 2 s;
   - a required field is missing, or `token` has characters outside base64url;
   - `url` isn't `http` on the literal `127.0.0.1` or `[::1]`, with an explicit port from 1 to 65535 equal to `port`,
     and nothing after it. A name, `localhost` included, is no server.
3. **Check the process.** If `pid` isn't alive, the file is stale. Make no call.
4. **Ask for the proof.** Send `GET <url>/health` with no `Authorization` header, directly (never through a proxy),
   with `X-Desk-Challenge: <nonce>.<mac>`:
   - `K` = SHA-256 of the token's UTF-8 bytes (the raw 32 bytes);
   - `nonce` = 16 fresh random bytes, as unpadded base64url text (22 characters);
   - `mac` = unpadded base64url of HMAC-SHA256(K, `"fornax-challenge.v1." + nonce`), the nonce as its text.
5. **Check the answer.** The server is the file's only if, within 2 s, the reply carries exactly one
   `X-Desk-Attestation` header that, stripped of surrounding whitespace, equals unpadded base64url of
   HMAC-SHA256(K, `"fornax-attest.v1." + nonce`), compared in constant time. The reply's status doesn't matter.
6. **Only then send the token,** as `Authorization: Bearer <token>`, to that `url` and nowhere else. The app MUST NOT
   log it or put it in a URL.
7. **Check the version.** `GET <url>/v1/info` with the token gives `version` and `line`
   ([Its version](/docs/guides/openai-server/#its-version-get-v1info)). A server from before that route answers 404:
   take `server.json`'s `version`. If the version is outside the range the app works with, the app MUST leave the
   server running (it is other apps' too) and tell the person (section 4).

<a id="rule-2-7" href="#rule-2-7">**Rule 2.7**</a> A file that fails step 3, 4 or 5 is stale. The app MUST NOT delete
it: the next server replaces it under its lock. The test vector for the proof is on the
[`server.json`](/docs/guides/openai-server/#find-the-running-server-serverjson) page and in
[#939](https://github.com/liberation-data/fornax4j/issues/939). fornax-api's `ServerDiscoveryTest` holds good and bad
cases that a reader in another language can be checked against.

### A busy or starting server: wait, never launch

<a id="rule-2-8" href="#rule-2-8">**Rule 2.8**</a> A server that is loading a model may take longer than 2 s to answer
the proof, and one that is starting has no
`server.json` yet, though it holds the lock. An app MUST NOT start a second server in either case, and MUST NOT start
one by any route but `<launcher> server --detach` (section 3), which settles who serves through the server's lock.

- <a id="rule-2-9" href="#rule-2-9">**Rule 2.9**</a> If `server.json` names a live pid but the proof doesn't come in
  time, the app SHOULD ask for the proof again, every 100 ms or so, until its own timeout, and then say the server is
  busy.
- `Fornax.shared()` and `SharedServer.connect()` do this: while the lock is held they wait and never launch, and say
  `SharedServerException.ServerBusy` when the wait runs out with a live server named, or `StartTimedOut` for one still
  starting. `fornax server --detach` waits the same way.

### Errors an app shows

<a id="rule-2-10" href="#rule-2-10">**Rule 2.10**</a> Each failure to join is a `SharedServerException` in Java
([When it fails](/docs/guides/fornax-api/#join-the-shared-server)). An app in any language SHOULD tell these states
apart, and say them to the person in its own words:

| State | Java | What the app says |
|---|---|---|
| Not installed | `NotInstalled` (`searched()`) | Offer to install it (section 3). |
| Installed by an app that has since moved or been removed | `InstallMoved`, a `NotInstalled` (`record()`, `app()`) | Open that app once, where it now is, or install Fornax4j (section 3). |
| Not running, and the app chose not to start it | `NotRunning` | Offer to start it. |
| Running, wrong version | `IncompatibleServer` (`found()`, `wanted()`) | The version found and the one needed (section 4). |
| Failed to start | `ServerStartFailed` (`exitCode()`, `output()`) | The reason, from the end of the output. |
| Didn't start in time | `StartTimedOut` | It goes on starting; try again later. |
| Busy | `ServerBusy` (`url()`, `pid()`) | Busy, for example loading a model; try again. |

<a id="rule-2-11" href="#rule-2-11">**Rule 2.11**</a> A server can be stopped or restarted by any app, and a restarted
one has a new token and may have a new port. An app on its own HTTP client MUST read `server.json` again, with the
proof, after a 401 or a refused connection. It MUST NOT send again a request that may have reached the old server (one
lost after it was sent). `Fornax.shared()` does this itself
([When the shared server restarts](/docs/guides/fornax-api/#join-the-shared-server)).

### Starting it for a request

<a id="rule-2-12" href="#rule-2-12">**Rule 2.12**</a> Starting the shared server is a side effect. An app with a local
HTTP API of its own MUST start it only for a request that carries the app's own secret in a header, and MUST NOT
start it for a plain `GET`: any web page open in a browser on the machine can send a `GET` to `127.0.0.1`, and the
browser adds the app's cookies to it.

## 3. Install when none is found

### Which launcher starts it

When no server runs, `SharedServer.connect()` starts one with the first launcher it finds in a fixed list of places.
It doesn't search `PATH`: a `fornax` there may be another program of that name. The list, in order:

1. `FORNAX_SERVER_COMMAND`, when it is set: an override for tests and operators.
2. The launcher the install record names. The record is `~/.local/share/fornax/install.json` (below). Only when there
   is no file there, it reads the one an install.sh of 0.4.8 or older wrote: in `$FORNAX_HOME`, else in
   `$XDG_DATA_HOME/fornax`.
3. `current/bin/fornax` in `$FORNAX_HOME` when that is set; else in `~/.local/share/fornax`, then in
   `$XDG_DATA_HOME/fornax`. This finds an install from before the record.
4. `fornax` in `$FORNAX_BIN_DIR`, by default `~/.local/bin/fornax`.
5. On Linux, the launcher the machine's install record names: `/usr/share/fornax4j/install.json`, in the same format,
   which a package installed for all users writes (Fornax4j Studio's rpm and deb name `/usr/bin/fornax`). It is taken
   only as the account's record is. Not on macOS or Windows, where an app can be moved: there the app writes the
   account's record (below).
6. The app's own launcher, `serverCommand(path)`, for a machine where Fornax4j isn't installed.

`~` is the account's home as the OS records it, never `HOME`. `FORNAX_HOME`, `FORNAX_BIN_DIR` and `XDG_DATA_HOME` are
read from the calling app's environment, as its own choices; one that isn't a full path counts as unset. A launcher
from steps 2–5 is passed over when it isn't an executable file, and refused, on Linux and macOS, when someone else
could change it. It runs the launcher as `<launcher> server --detach --wait <seconds> --data-dir <data directory>`
([Join the shared server](/docs/guides/fornax-api/#join-the-shared-server)).

The install record is `~/.local/share/fornax/install.json` under the account's home, on Linux and macOS alike, whatever
`HOME`, `XDG_DATA_HOME` or `FORNAX_HOME` say. Every installer writes it there, and `SharedServer` reads it there. An
example (the path, version and time are made up):

```json
{"format": 1, "launcher": "/home/jo/.local/share/fornax/fornax-cli-0.4.14/bin/fornax", "version": "0.4.14",
 "installedBy": "install.sh", "installedAt": "2026-12-25T01:02:03Z"}
```

An app that can be moved, as Fornax4j Studio can on macOS, adds `app`: the full path of the folder its launcher depends
on (the `.app` bundle, or its install folder). It writes the record on each launch, as the user, naming a launcher of
its own in its settings folder, which stays put when the app moves. It writes the record only where there is none or
where the one there is its own (the same `installedBy`), so an install made by an installer is left alone. Any record
that names an `app`, the account's or the machine's and whatever its `installedBy`, is passed over when `app`, links
followed, isn't a folder (it is missing, a file, or a link to nothing), or when its launcher, links followed, isn't an
executable file: the app has moved or been removed since it last ran. A record whose `app` isn't a full path is
refused. The `app` check only says whether the app is there; it vouches for nothing, and the launcher is checked as any
record's is. When nothing else is found, `connect()` fails with `InstallMoved`, a `NotInstalled` that names the record
and the app's old place, so an app can say "open Fornax4j Studio once to fix this" rather than that Fornax4j isn't
installed.

<a id="rule-3-1" href="#rule-3-1">**Rule 3.1**</a> `installedBy` says which installer or package manager owns the
install. The server reports it as `installed` in
`GET /v1/info`. An app's installer or updater MUST leave an install that a package manager owns to that manager, and
name the manager in its prompts.

`connect()` says whether it started the server, found it running, or joined one another app was starting, so an app
can tell the person when it started Fornax4j.

An app that found no server and went on without one joins one that starts later by calling `connect()` with
`start(false)` from time to time: that joins a server that runs and starts none.

### The first-run offer

When no server runs and none is installed, an app MAY offer to install Fornax4j.

<a id="rule-3-2" href="#rule-3-2">**Rule 3.2**</a> An app MAY then download and install the server itself, once it
has verified the release manifest's minisign signature against the pinned key (below). An app that doesn't install it
itself SHOULD send the person to an installer that follows this section, such as
[install.sh](/docs/guides/cli/#installing-it).

<a id="rule-3-3" href="#rule-3-3">**Rule 3.3**</a> An app MUST NOT bundle the server in its own package, and MUST NOT
download anything before the person says yes. If the person declines, the app SHOULD keep the offer in its settings, and
MUST NOT ask again at every start.

<a id="rule-3-4" href="#rule-3-4">**Rule 3.4**</a> The offer MUST say:

- the Fornax4j version it will install;
- the download size;
- the size on disk once installed;
- where it goes (the folder below);
- that it keeps running after the app quits, and that other apps on this account share it;
- that models are a separate step, each asked for with its own size, and that they go in the shared model cache
  (section 6).

### What the installer checks

<a id="rule-3-5" href="#rule-3-5">**Rule 3.5**</a> An app that downloads Fornax4j MUST:

1. fetch the manifest and the archive over HTTPS from GitHub's release download URLs only, never over plain HTTP or
   from a mirror the app chose;
2. check the manifest's signature with [minisign](https://jedisct1.github.io/minisign/) against Fornax4j's public key,
   which the app pins in its own code;
3. check the archive's SHA-256 against the signed manifest;
4. on any mismatch, refuse to install, delete what it downloaded, and tell the person which check failed.

<a id="rule-3-6" href="#rule-3-6">**Rule 3.6**</a> A `SHA256SUMS` from the same release page shows the bytes arrived
whole, not who made them: an app MUST NOT take it in place of the signature.

Each archive also has its own `.minisig` beside it, for people who check a download by hand with the minisign command
line tool. The docs zip and the docs in one file have no `.minisig` of their own: their lines in `SHA256SUMS`, which is
signed, cover them.

### The release manifest

Each release attaches a `manifest.json` and its `manifest.json.minisig`, signed with Fornax4j's key, and a stable
URL always gives the latest one, so an installer never reads release pages:
`https://github.com/liberation-data/fornax4j/releases/latest/download/manifest.json` (and `manifest.json.minisig`
beside it), which GitHub's own redirect sends to the latest release, never a pre-release. Releases after 0.4.9 have
them. They are attached an hour or two after the release itself appears, after its upload to Maven Central, so for that
while the URL may answer 404, or give the manifest before its `.minisig`: an installer takes either as no release to
offer yet, and asks again later.

Fornax4j's key, also in
[`fornax4j-release.pub`](https://github.com/liberation-data/fornax4j/blob/main/fornax4j-release.pub) in the repository:

```
untrusted comment: minisign public key B65C5F3976113F2A
RWQqPxF2OV9ctlwlyfWy16Pjj6AVjtQtmNb9ywEJl9t8q0cN8GE4h1ZU
```

Releases sign in minisign's legacy mode (`minisign -S -l`): each signature is Ed25519 over the file itself, algorithm
`Ed`, so any Ed25519 library checks it, with no BLAKE2b (Java's own `Signature.getInstance("Ed25519")` does;
fornax-api's checker is `org.fornax4j.api.internal.Minisign`). The manifest, `SHA256SUMS` and each archive are signed,
and each trusted comment names the file and the version: `file:manifest.json version:0.4.14`.

Today's archives are the `fornax-cli` zips that install.sh installs, keyed by the platform their names end in
(`linux-x86_64-vulkan`, `macos-aarch64-metal`); `installedSize` is the zip's unzipped total. Until an older fornax-api
reads the manifest, `minimumClient` is the release's own version. An example (the version, date, sizes and
digests are made up):

```json
{
  "format": 1,
  "version": "0.4.14",
  "line": "0.4",
  "released": "2027-01-08T10:00:00Z",
  "minimumClient": "0.4.14",
  "platforms": {
    "linux-x86_64-vulkan": {
      "url": "https://github.com/liberation-data/fornax4j/releases/download/v0.4.14/fornax-cli-0.4.14-linux-x86_64-vulkan.zip",
      "size": 98500000,
      "installedSize": 214000000,
      "sha256": "9f2c...64 hex digits",
      "signature": "https://github.com/liberation-data/fornax4j/releases/download/v0.4.14/fornax-cli-0.4.14-linux-x86_64-vulkan.zip.minisig"
    },
    "macos-aarch64-metal": {
      "url": "https://github.com/liberation-data/fornax4j/releases/download/v0.4.14/fornax-cli-0.4.14-macos-aarch64-metal.zip",
      "size": 83000000,
      "installedSize": 181000000,
      "sha256": "0b7e...64 hex digits",
      "signature": "https://github.com/liberation-data/fornax4j/releases/download/v0.4.14/fornax-cli-0.4.14-macos-aarch64-metal.zip.minisig"
    }
  }
}
```

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "Fornax4j release manifest, format 1",
  "type": "object",
  "required": ["format", "version", "line", "minimumClient", "platforms"],
  "properties": {
    "format": { "const": 1 },
    "version": { "type": "string" },
    "line": { "type": "string" },
    "released": { "type": "string", "format": "date-time" },
    "minimumClient": { "type": "string", "description": "the oldest client library version this server still works with" },
    "platforms": {
      "type": "object",
      "additionalProperties": {
        "type": "object",
        "required": ["url", "size", "installedSize", "sha256", "signature"],
        "properties": {
          "url": { "type": "string", "pattern": "^https://github\\.com/liberation-data/fornax4j/releases/download/" },
          "size": { "type": "integer", "minimum": 1 },
          "installedSize": { "type": "integer", "minimum": 1 },
          "sha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" },
          "signature": { "type": "string" }
        }
      }
    }
  },
  "additionalProperties": true
}
```

<a id="rule-3-7" href="#rule-3-7">**Rule 3.7**</a> The sizes are in bytes, for the offer above. An installer MUST refuse
a manifest whose `version` isn't the version its signature's trusted comment names, or isn't the one it asked for (when
it asked for one rather than the latest), or whose platform entry it doesn't find.

### Where it goes

Per user, in Fornax4j's own place, never inside an app's folder: `~/.local/share/fornax` under the account's home, on
Linux and macOS alike. It is a fixed place, so every app finds it without anyone's environment: `HOME` and
`XDG_DATA_HOME` don't move it.

Each version goes in its own folder there (`fornax-cli-0.4.14/`), a `current` link points at the one in use, and the
install record (`install.json`, above) sits beside them, where `SharedServer` reads it. Earlier versions stay beside
the new one, and `current` switches by an atomic rename, so an update or a rollback is a switch, not an overwrite. A
person who installs with install.sh may set `FORNAX_HOME` to put the versions elsewhere, but the record always stays in
`~/.local/share/fornax`.

<a id="rule-3-8" href="#rule-3-8">**Rule 3.8**</a> An app's installer MUST put the server in `~/.local/share/fornax`,
never inside an app's folder, whatever `FORNAX_HOME` says: that is a person's own choice when they install with
install.sh. An installer MUST write the install record in `~/.local/share/fornax/install.json`, naming the new version's
launcher by its real path, never through `current`, and MUST make the folders the user's own and written by no one else,
as `SharedServer` refuses a launcher others could change.

### Its own Java

Each server archive carries its own Java runtime, made with jlink, so the server never runs on an app's Java, whose
path changes with the app's updates and is gone when the app is removed.

### The login service

`fornax server --detach` starts the server through a login service when one is installed for its line: the
systemd user unit `fornax4j-<line>.service` on Linux, the launchd agent `org.fornax4j.server-<line>` on macOS
([`--detach`](/docs/guides/openai-server/#keep-it-running-on-its-own---detach)). Otherwise it uses `systemd-run --user`,
or a new process session.

The installer offers to install that unit or agent, so the server is ready before the first request and isn't a child
of whichever app started it. It is an offer, with its own yes.

### Uninstalling an app

<a id="rule-3-9" href="#rule-3-9">**Rule 3.9**</a> Uninstalling an app MUST NOT remove, stop or change the shared
server, its install folder, its data directory or the model cache. Other apps use them. An app's uninstaller MAY remove
only its own entry in the client registry (section 5), through Fornax4j.

### Its natives

<a id="rule-3-10" href="#rule-3-10">**Rule 3.10**</a> The shared server runs on the natives of the install it was
started from, whoever starts it. `fornax server --detach` started by a launcher starts the server through that
launcher again, which picks them as it did. Started without one to go through (by a launcher from before
`-Dfornax.launcher`, or by `java -cp`), it passes the native library folders it runs on itself, its
`fornax.library.path` then its `FORNAX_LIBRARY_PATH`, as `-Dfornax.library.path` on the server's command line, and
never in the server's environment, which takes no `FORNAX_LIBRARY_PATH` from its caller. An app that renders the
launcher for natives it keeps as a folder rather than a `fornax-natives` jar MUST write that folder into the launcher
(its `@FORNAX_LIBRARY_PATH@` placeholder), and SHOULD render the launcher again from the template it ships whenever it
updates, so that a launcher it wrote before isn't left behind with an older one's command line.

## 4. Versions and updates

### Compatibility lines

- A server's line is `0.y` before 1.0 (`0.4.14` is on `0.4`) and the major version from 1.0 (`1.2.3` is on `1`).
  `GET /v1/info` says it as `line`, and fornax-api's `CompatibilityLine.of(version)` computes it.
- Within a line, a release never breaks an app that works with an earlier release of that line. A breaking change
  starts a new line.
- <a id="rule-4-1" href="#rule-4-1">**Rule 4.1**</a> An app MUST declare the range it works with, not only a minimum.
  fornax-api's default is the app's own line at its version or later (`[0.4.14,0.5)` for an app on 0.4.14);
  `versions("0.4")` or an interval says another. A bare version is refused, as it could mean "exactly" or "or later".
- A server outside the range is `IncompatibleServer`, and is left running.
- There are two checks, one each way. The app's own range, through `SharedServer.Options`' `versions(...)`, says the
  lowest server version it works with; the manifest's `minimumClient` says the oldest client library
  the server still serves.

### Who decides

The person decides; an app informs, and never blocks.

- **Not installed:** the first-run offer (section 3).
- <a id="rule-4-2" href="#rule-4-2">**Rule 4.2**</a> **Installed, older than the app needs:** the app offers the newer
  version. The prompt MUST say this updates Fornax4j for every app, and MUST name each registered app whose range the
  new version falls outside, for example: "Fornax4j 0.5 is needed by this app. Another app was built for 0.4 and may not
  work until it is updated." The choices are **Update anyway** and **Not now**.
- **After an update anyway:** an app whose range no longer holds the server says so plainly ("built for Fornax4j 0.4;
  0.5 is running"), with **Go back to 0.4** and a pointer to update the app, rather than failing in odd ways. The
  notice clears when the app is updated and registers its new range.
- **Current:** just use it.

The manifest's `minimumClient` lets the prompt warn about apps too old for a new server before it is installed.

### Updates wait for work in flight

Fornax4j, not each app, applies an update. It waits until no client has work in flight (a chat, a download, a
render), or asks the person, then switches `current` and restarts the server. Apps on `Fornax.shared()` join the
restarted server on their own (section 2).

### Rollback

The previous version stays beside the new one (section 3), so going back is switching `current` to it, with no
download.

<a id="rule-4-3" href="#rule-4-3">**Rule 4.3**</a> An app that bundles a launcher of its own MAY ask fornax-api to pass
over an installed launcher older than its range (`SharedServer.Options`' `olderInstall(...)`), and MUST then offer to
update the install. A running server is never passed over.

### An update while the server runs

An update that doesn't restart the server (a package manager's, say, or an app's own install) leaves it running at the
version it started with, so the server joined can be older than what is installed. `GET /v1/info` says both:
`version`, the running server's, and `installed_version`, the version a fresh start would run now, read at each
request (`null` when nothing records one; fornax-api's `SharedServer.installed(options)` gives it too, without asking
a server).

<a id="rule-4-4" href="#rule-4-4">**Rule 4.4**</a> When the installed version is set, differs from the running one and
is in the app's own range ([Rule 4.1](#rule-4-1)), an app that shows the server's version SHOULD show both ("Fornax4j
X is installed, Y is running") and offer a restart. An older version in the range counts; one outside it doesn't:
the restarted server would be one the app refuses, or, for an app that passes over an older install
([Rule 4.3](#rule-4-3)), its own launcher's again. The restart stops the server once idle ([Rule 9.2](#rule-9-2)), then joins again as any app does, which starts the installed version (fornax-api's
`SharedServer.stop(options, Stop.whenIdle(deadline))`, then `connect`). An app on fornax-api takes the installed
version from its own `SharedServer.installed(options)`, not from `installed_version`: that one knows neither the app's
range nor its `olderInstall`, so it names the install even where the app would pass it over, while `installed` gives
the app's own launcher then, with no version. `installed_version` is for an app without fornax-api, which checks it
against its own range.

## 5. The client registry

<a id="rule-5-1" href="#rule-5-1">**Rule 5.1**</a> Each app registers its name and the range of
Fornax4j versions it works with, so that update prompts can name the apps an update affects. Fornax4j owns the file and
writes it. An app MUST NOT write the file itself, nor any other app's entry. An app registers through the server
([Rule 5.2](#rule-5-2)); a `fornax` command for when no server runs is discussed on
[#1023](https://github.com/liberation-data/fornax4j/issues/1023).

<a id="rule-5-2" href="#rule-5-2">**Rule 5.2**</a> An app registers through the shared server, once it has joined it:
`POST /v1/clients` with its `id`, `name`, `versions` and, optionally, `appVersion`
([registered apps](/docs/guides/openai-server/#registered-apps-v1clients); fornax-api's
`SharedServer.Options.Builder.client(id, name)` does it in `connect`). Registering again updates the app's own entry.
A registration that fails MUST NOT stop the app using the server. An app MAY name itself on each request with the
header `Fornax4j-Client: <id>`; the server counts it only when it is a registered id, marking the app seen and telling
plugins that record usage, and ignores any other value. It is a label the app gives, not proof of which app sent the
request: every app holds the same token, so a plugin or app MUST NOT rely on it to grant or refuse anything. `GET /v1/clients` lists
the apps registered, with when each was last seen, and no work or usage.

The file is the server's to write, in the account's Fornax4j folder beside the install record
(`~/.local/share/fornax/clients.json`, on Linux and macOS), or in the server's data folder where there is no such
folder (Windows, for now); readable by the account alone, and written whole, so a reader finds the old file or the new.
Every server on the account may write it: each merges its changes into the file as it is, under `clients.json.lock`
beside it, so none writes over another's registrations; it waits for the lock a few seconds at most, and keeps
its changes in memory for its next save when another holds it longer. `lastSeen` moves on at most once a minute for each app. A server that can't read the file, or finds another format,
starts with no apps registered, and never writes over a format it doesn't know:

```json
{
  "format": 1,
  "clients": [
    {
      "id": "org.example.app",
      "name": "Example App",
      "versions": "[0.4.14,0.5)",
      "appVersion": "2.3.0",
      "registered": "2026-12-27T09:00:00Z",
      "lastSeen": "2026-12-27T09:00:00Z"
    }
  ]
}
```

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "Fornax4j client registry, format 1",
  "type": "object",
  "required": ["format", "clients"],
  "properties": {
    "format": { "const": 1 },
    "clients": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["id", "name", "versions", "registered"],
        "properties": {
          "id": { "type": "string", "description": "reverse-DNS, unique per app" },
          "name": { "type": "string", "description": "as the person sees it in prompts" },
          "versions": { "type": "string", "description": "a range as fornax-api's versions() takes it" },
          "appVersion": { "type": "string" },
          "registered": { "type": "string", "format": "date-time" },
          "lastSeen": { "type": "string", "format": "date-time" }
        }
      }
    }
  },
  "additionalProperties": true
}
```

## 6. Models

- <a id="rule-6-1" href="#rule-6-1">**Rule 6.1**</a> **One cache.** The shared server downloads and reads models in one
  Hugging Face cache, by default `~/.cache/huggingface` under the account's home, or the `model-cache` that
  `shared-server.properties` names ([Shared server config](/docs/guides/shared-server-config/)). An app MUST NOT keep
  its own copy of a model the server has, and SHOULD download models through the server
  ([Downloading a model](/docs/guides/openai-server/#downloading-a-model)), so the person sees one download and one copy.
- <a id="rule-6-2" href="#rule-6-2">**Rule 6.2**</a> **Ask before downloading.** A model is a separate step from
  installing Fornax4j: the app MUST say its size and ask first. Before it offers a catalogue model, an app SHOULD ask
  the server whether this computer can run it and has room for it
  ([`GET /v1/models/{id}/estimate`](/docs/guides/openai-server/#context-size), which answers for a model not
  downloaded yet from the catalogue's figures): it SHOULD NOT turn on by default a feature whose model doesn't `fit`,
  or whose download doesn't fit on disk (`disk_fits`), and it says the size of the download (`download_bytes`) when
  it asks.
- <a id="rule-6-3" href="#rule-6-3">**Rule 6.3**</a> **Load, unload and pin through the server**
  ([Load, unload and pin](/docs/guides/openai-server/#load-unload-and-pin)). An app SHOULD pin only what the person
  asked to keep loaded.
- <a id="rule-6-4" href="#rule-6-4">**Rule 6.4**</a> **Import a model file an app ships through the server**
  ([Importing a model file](/docs/guides/openai-server/#importing-a-model-file)). An app that carries a model file
  of the catalogue SHOULD put it into the one cache with `POST /v1/models/{id}/import`, never by writing the cache's
  layout itself, so that its file is placed under the same locks as a download. The route makes the server read a
  file at a path the caller names on the server's machine. That is sound only because of what the server does with
  it, which this rule fixes:
  - The path MUST be absolute and name a regular file (a link to one is followed); a relative path, a folder or
    nothing there is refused, and nothing is read.
  - The server MUST place the file only when its bytes have the sha256 Fornax4j's own catalogue pins for the model's
    file, at the repo and commit the catalogue pins. The caller names the model, never the repo, commit, path or
    sha256: a name the catalogue doesn't pin is refused. The server MUST NOT treat the file as anything but those
    bytes.
  - Bytes with another sha256 MUST leave nothing behind in the cache, and the caller is told so
    (`checksum_mismatch`), without the sha256 the file has.
  - The server MUST read no more of the file than the size it had when checked, plus one byte: a file swapped since
    for one that never ends (`/dev/zero`) or a bigger one is refused the same way.
  - The route MUST be behind the same API key as `/download`, and MUST be off wherever `/download` is off.
  - Where an access policy decides, it MUST decide the import as a download of the model before the path is looked
    at: a caller it refuses is refused alike whether or not anything is at the path.
  - An entry already in the file's place that isn't the catalogue's bytes, or isn't a file of the cache's layout, MUST
    be left as it is, and said (`wrong`, `other`).

  An app MAY import its file at every start: a file already in place (`present`) costs the server a few stats and no
  read.
- **Asking by role and size.** An app can ask for "a chat model for summaries, the largest that fits this machine"
  rather than a model's name, and Fornax4j picks from a role catalogue by the GPU memory free. Or it names a model from
  the [catalogue](/docs/models/).

## 7. GPU priorities

### Classes

Every call's GPU work has a class, most urgent first:

| Class | By default |
|---|---|
| `live` | a live transcription's decodes, speech |
| `interactive` | chat, embeddings, reranking, a whole file's transcription, everything else |
| `batch` | images, edits, video, songs, stems |
| `background` | nothing: only what a caller lowers to it |

- An app says the class of a request with `X-Fornax-Priority: live`, `interactive`, `batch` or `background`
  ([Background work](/docs/guides/openai-server/#background-work-x-fornax-priority)). The header only lowers: a request
  runs at the lower of its own class and the header's. In Java, `Priority.where(Priority.BACKGROUND, ...)` sends it.
- <a id="rule-7-1" href="#rule-7-1">**Rule 7.1**</a> An app MUST send `background` for work nobody waits for (indexing,
  tagging, bulk embeddings), and SHOULD send it on every request of such work.
- The server's GPU gate (`GpuGate` in fornax-gpu-arbiter) gives one turn per device. Live and interactive calls start
  at once. A batch call parks at its next step while a higher class runs, with a bound so it still advances. A
  background call waits after every batch call and has no bound
  ([Sharing the GPU](/docs/guides/model-pool/#sharing-the-gpu)).
- Calls waiting for the same model get it by class too, then in arrival order, with a bound so a lower class still
  advances. A call already running keeps its turn until it ends.
- The gate is its own module, plain Java with nothing of Fornax4j's in its API, so any Java program can use `GpuGate`
  to share a GPU inside its own process.
- Each GPU submission keeps to a time budget (300 ms by default), well inside the driver's limit (2 s on Vulkan), and
  live work gets in between two submissions of a batch step, not only between steps
  ([GPU backends](/docs/guides/gpu-backends/)).
- Background work steps aside for other programs. It runs in small batches, timed against an idle baseline, and backs
  off when something else (a game, a video call, another app's renderer) slows it.
- The arbiter orders work sent to Fornax4j. A program that does GPU work of its own isn't ordered by it, beyond
  background work's back-off.

### What an app sees while it waits

- The request simply takes longer: there is no "queued" reply. A streamed chat gets a keep-alive comment every 3 s
  meanwhile.
- The server's log line for each request says the class it ran at and its time parked
  (`batch parked 318.0s/12 starved 4`), and `GET /health` says each gate's state (`gpu`).
- Background work that has stepped aside for another program is shown to the person as "paused: GPU busy".
- <a id="rule-7-2" href="#rule-7-2">**Rule 7.2**</a> An app SHOULD show work waiting at `batch` or `background` as
  waiting, not as failed, and SHOULD use timeouts long enough for it
  ([How long a server is waited for](/docs/guides/fornax-api/#how-long-a-server-is-waited-for)).

## 8. Opting out

<a id="rule-8-1" href="#rule-8-1">**Rule 8.1**</a> An app that must keep a server of its own (its own models, data or
keys) MAY run one, and MUST keep it apart from the shared one:

- its own data directory, through `--data-dir` (or `FORNAX_DATA_DIR`), inside the app's own folder;
- `--no-discovery`, so it writes no `server.json` and takes no lock, and no other app ever finds or depends on it;
- `--exit-on-stdin-eof`, so it ends when the app does
  ([Run it as a child process](/docs/guides/openai-server/#run-it-as-a-child-process---exit-on-stdin-eof)).

Such an app doesn't call `Fornax.shared()`. Its models are its own downloads, and it doesn't share the GPU's turns
with the shared server.

An app from the Mac App Store, Flatpak or Snap may not be able to read `server.json` or run an installer. It looks for
the shared server first, by whatever route its sandbox allows, and runs a private one as above only when there is
none.

## 9. Lifetime

- A shared server started by an app is detached: it keeps running after that app quits, so the next app joins it.
- There is no idle exit. A model unused for 15 minutes is unloaded (`--idle-minutes`), unless it is pinned, so
  quitting every app doesn't leave models holding memory.
- <a id="rule-9-1" href="#rule-9-1">**Rule 9.1**</a> It stops when someone stops it: `fornax server stop`, an app's
  own Stop server through fornax-api's `SharedServer.stop()`, `kill <pid>`, or `systemctl --user stop` for a unit.
  An app MUST NOT stop the shared server on its own exit. Stop is `POST /v1/shutdown` with the discovery token, sent
  once the server has proved it holds it ([Rule 2.6](#rule-2-6)'s steps); only that token stops the server. It then
  exits 0, so a login service that restarts it only on failure leaves it stopped.
- <a id="rule-9-2" href="#rule-9-2">**Rule 9.2**</a> A stop is now or once idle. With the body
  `{"when": "idle", "deadline": ...}` the server takes no new work (`503 server_stopping`), keeps answering reads, and
  stops once nothing of any app's is under way, or at the deadline; `GET /health`'s `stopping` says what it waits for,
  a `POST` with `{"when": "now"}` hurries it, and `DELETE /v1/shutdown`, with the same token, cancels it. An app that
  restarts the server for its own reasons (an update, a setting) SHOULD stop it once idle, with a deadline, rather
  than cut other apps' calls off. A server from before this ignores the body and stops at once, so an app MUST NOT
  send `"when": "idle"` unless the server's `/health` says `"stop_when_idle": true`; with one that doesn't, it offers
  a stop now instead (fornax-api's `SharedServer.stop(options, Stop.whenIdle(deadline))` says
  `CANNOT_STOP_WHEN_IDLE`, with the server's version). An app that gets `503 server_stopping` joins the next
  server once this one has gone, as it does any server gone.
- The login service (section 3) starts it at login, when installed; otherwise the first app that needs it starts it.

## 10. Platforms

The contract covers Linux x86_64, macOS arm64 and Windows x86_64. Intel Macs aren't supported.

On Windows, machine-wide settings are read from `%ProgramData%\fornax4j\shared-server.properties` and from Group
Policy, under `HKLM\SOFTWARE\Policies\Fornax4j\SharedServer`. A key set in the registry wins over the same key in the
file, and a key set only in the file still applies.

## 11. Common issues

Apps written against this spec have met these.

**An app's own HTTP API starts the server for any web page.** An app that serves a local HTTP API, for its own
window or its own tools, may start the shared server when a request needs it. Any web page open in a browser on the
machine can send a `GET` to `127.0.0.1`, so a route that starts the server on a plain `GET` lets any page start it.
Start it only for a request that carries the app's own secret ([Rule 2.12](#rule-2-12)).

**An app's tests start the real shared server.** Tests that start the real app, on a machine where Fornax4j is
installed, start or join the real shared server, as the app does. A temporary `HOME` doesn't keep them apart:
fornax-api takes the account's home from the OS ([Rule 2.1](#rule-2-1)). To keep tests apart:

- Give the tests a data directory of their own, a temporary folder, through `FORNAX_DATA_DIR` or
  `SharedServer.Options`' `dataDir(...)`. `connect()` then looks for a server of that folder, and starts one for it
  alone, never the shared one.
- Add `start(false)` where the tests need no server. `connect()` then joins one that runs for that folder, and with
  none it throws `NotRunning` and starts nothing.
- A server started for the tests' folder is detached, as the shared one is, and keeps running after the tests. Stop it
  when they end: its pid is in that folder's `server.json`. It never starts through the login service, which serves
  only the shared server's data directory.
- It listens on the shared server's port, 54154, as `connect()` gives it no other: while the shared server runs, the
  tests' can't start, and while the tests' runs, the shared one can't. A stand-in launcher in `FORNAX_SERVER_COMMAND`
  that runs the installed one with what it is given and `--port 0` gets it a free port.
- A server for the tests' folder still uses the model cache the app's environment names (`HF_HUB_CACHE`, `HF_HOME` or
  `XDG_CACHE_HOME`), and with none of them `.cache/huggingface` in the account's home, whatever `HOME` says: most often
  the cache the shared server uses too. To keep the tests' downloads out of it, set `HF_HOME` to a temporary folder and
  unset `HF_HUB_CACHE`, which wins over it. It unpacks its native libraries into the account's cache as well
  (`$XDG_CACHE_HOME/fornax` or `~/.cache/fornax`, `~/Library/Caches/fornax` on macOS) unless `FORNAX_CACHE_DIR`
  names another, by its full path.
- It reads and writes fine-tune sets in the account's `sets/` folder (in `~/.local/share/fornax`). Keep the tests from
  pulling fine-tunes.
- Without `FORNAX_SERVER_COMMAND`, the tests' server is started with the account's installed launcher, the one the
  install record names. `FORNAX_SERVER_COMMAND` names a stand-in, looked for before any installed one (section 3).

**An app on Java 21 can't load fornax-api.** fornax-api needs Java 22 or newer: it is compiled with
`options.release = 22`, class file version 66. An app on an older Java gets an `UnsupportedClassVersionError` when it
first loads a class of fornax-api. Build and run the app on Java 22 or newer, or join the server over HTTP as a client
in another language does (section 2).

## 12. Conformance checklist

Each rule an app follows is numbered once, where it is stated in sections 1–9, and only there. This list names each
rule and links to it; the rule's own words are the requirement. An app conforms to this spec when it meets every rule
here, its MUSTs always and its SHOULDs as RFC 2119 says.

**Finding and joining**

- [Rule 1.1](#rule-1-1): formats and fields it doesn't know
- [Rule 2.1](#rule-2-1): the account's home
- [Rule 2.2](#rule-2-2): the data directory from `shared-server.properties`
- [Rule 2.3](#rule-2-3): `FORNAX_DATA_DIR`
- [Rule 2.4](#rule-2-4): the machine's folder name
- [Rule 2.5](#rule-2-5): `pidStarted`
- [Rule 2.6](#rule-2-6): reading `server.json`, steps 1–7
- [Rule 2.7](#rule-2-7): a stale `server.json`
- [Rule 2.8](#rule-2-8): a busy or starting server, and how a server is started
- [Rule 2.9](#rule-2-9): asking a busy server again
- [Rule 2.10](#rule-2-10): the errors it shows
- [Rule 2.11](#rule-2-11): a restarted server
- [Rule 2.12](#rule-2-12): starting the server for a request to the app's own HTTP API

**Installing and updating**

- [Rule 3.1](#rule-3-1): an install a package manager owns
- [Rule 3.2](#rule-3-2): installing it itself, or sending the person to an installer
- [Rule 3.3](#rule-3-3): bundling, asking first, and a declined offer
- [Rule 3.4](#rule-3-4): what the offer says
- [Rule 3.5](#rule-3-5): the installer's checks
- [Rule 3.6](#rule-3-6): `SHA256SUMS`
- [Rule 3.7](#rule-3-7): the manifest's version and platform
- [Rule 3.8](#rule-3-8): where the server goes, the install record and its folders
- [Rule 3.9](#rule-3-9): uninstalling an app
- [Rule 3.10](#rule-3-10): the server's natives, and a launcher an app renders
- [Rule 4.1](#rule-4-1): the range of versions it works with
- [Rule 4.2](#rule-4-2): the update prompt
- [Rule 4.3](#rule-4-3): passing over an older install
- [Rule 4.4](#rule-4-4): an installed version in its range other than the running one

**Sharing**

- [Rule 5.1](#rule-5-1): the client registry
- [Rule 5.2](#rule-5-2): registering through the server, and the `Fornax4j-Client` label
- [Rule 6.1](#rule-6-1): one model cache
- [Rule 6.2](#rule-6-2): asking before a model download
- [Rule 6.3](#rule-6-3): pinning
- [Rule 6.4](#rule-6-4): importing a model file an app ships
- [Rule 7.1](#rule-7-1): `X-Fornax-Priority: background`
- [Rule 7.2](#rule-7-2): work waiting for the GPU
- [Rule 8.1](#rule-8-1): a server of its own
- [Rule 9.1](#rule-9-1): the app's own exit
- [Rule 9.2](#rule-9-2): stopping it once idle

## 13. Worked example

A client app written against this contract does this on first run:

1. It calls `Fornax.shared()`, which looks for the shared server (section 2).
2. When none is installed, it shows the first-run offer, with the version, sizes and place (section 3). If the person
   declines, the offer stays in its settings.
3. Once Fornax4j runs, it registers its name and version range (section 5), asks before each model download
   (section 6), and sends `X-Fornax-Priority: background` for work nobody waits for (section 7).
4. On quitting, it leaves the shared server running (section 9).
