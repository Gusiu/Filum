# Filum - architecture

A descriptive document. [PROTOCOL.md](PROTOCOL.md) and [PATH-RULES.md](PATH-RULES.md) are the
normative ones; this describes the module breakdown, the flows and the build order.

---

## 1. Overview

```
┌──────────────────────────────┐        ┌───────────────────────────────┐
│  Android (Kotlin, Compose)   │        │  Windows (.NET 9)             │
│                              │        │                               │
│  scan → queue → upload       │  mTLS  │  Kestrel → storage            │
│                              │ ─────► │                               │
│  Room: state, journal, routes│  HTTP  │  disk = source of truth       │
└──────────────────────────────┘        └───────────────────────────────┘
         │                                          │
         │ mDNS / overlay network                   │ tray icon
         └──────────  route selection  ─────────────┘ + browser panel
```

Data flows in one direction only. The server initiates nothing - it is a passive receiver.
All of the decision logic (what to send, when, over which route) lives on the phone.

---

## 2. Server (.NET 9)

### 2.1 Project breakdown

| Project | Responsibility | Depends on |
|---|---|---|
| `Filum.Protocol` | DTOs, `PathRules`, protocol constants | nothing - a pure library, no I/O |
| `Filum.Core` | storage engine: manifest, chunks, versions, orphans, space policy, integrity ledger | `Filum.Protocol` |
| `Filum.Server` | Kestrel, HTTP resources, mTLS, pairing, mDNS, Blazor panel | `Filum.Core` |
| `Filum.Tray` | system tray icon, context menu | `Filum.Protocol` and the local API |
| `Filum.Protocol.Tests` | path vectors, shared with the Android client | `Filum.Protocol` |
| `Filum.Core.Tests` | storage engine, security, integrity, API integration tests | all of the above |

`Filum.Protocol` is deliberately dependency-free and performs no file operations - this is
what lets `PathRules` be tested against the vectors in `paths.tsv` in isolation, and makes
the class a mirror image of the `:core:protocol` module on the Android side.

### 2.2 Key types in `Filum.Core`

- `ManifestResolver` - answers `POST /manifest`. For each entry it does a `stat()` and
  compares `(size, mtime)`. It **keeps no index** (ADR-003). In thorough mode it also
  compares the reported digest against the ledger.
- `TransferStore` - the lifecycle of `.part`/`.meta` in `.filum/incoming/`, offset
  validation, committing the transfer.
- `IntegrityLedger` - the append-only record of acceptances, chained by digests
  (protocol §9.2, ADR-016).
- `VersionStore` - files the previous content away into `.filum/versions/` (protocol §8.3).
- `OrphanReporter` - after a `mode: full` session closes, computes the difference between
  "what I have on disk" and "what arrived in the manifest".
- `SpacePolicy` - the free-space threshold, the source of `507` responses.
- `PathRules` (in `Protocol`) - sanitisation and the collision suffix, with no file access.
- `StoragePaths` - the one place a phone path meets the disk: the containment check, case
  collisions read off the names the directories hold, and `index.jsonl` (PATH-RULES §6-§7).

### 2.3 The tray icon and the system service

A Windows service runs in session 0 and **cannot display a UI**. That is why `Filum.Tray`
is a separate, small process that talks to the server over the same local API as the panel.
There is no special channel between them.

The build order was the reverse of the target arrangement:

- **First stage** - a single process started at logon: Kestrel and the tray icon together.
  Simpler to start and to debug.
- **Second stage** - the split: the server as a service (`UseWindowsService()`), the tray as
  an API client. Only then does the backup work with no user logged in.

The panel is Blazor and lives in `Filum.Server`, because it uses the same state objects
directly.

### 2.4 Platform traps

- **Listening on `0.0.0.0`.** Binding to a single address kills either the LAN route or the
  overlay-network route.
- **The Windows firewall on all profiles.** The overlay network's adapter will most likely
  be classified as a public network. A rule created only for the private profile will work
  at home and silently stop working remotely. The install script,
  `server/install/Install-Filum.ps1`, creates the rule for Domain, Private and Public.
- **Junctions in the backup.** The path check compares strings, and a write follows a
  junction. One that any account could make in the backup would carry the service's writes
  wherever its account may write - and below the root of a data drive every signed-in user
  may change everything. The install script therefore gives the backup root to the service:
  the service, SYSTEM and administrators may change it, the user who installs may read it, and
  a root holding a link is refused.
- **LocalSystem for a server on the network.** A flaw in a server that listens on the network
  would hand over the whole computer. The install script runs the service under its own
  virtual account, `NT SERVICE\Filum`, which may change the backup and the key's directory and
  nothing else, and keeps no privilege but traversing directories - not even
  `SeImpersonatePrivilege`, the usual way from a service account to SYSTEM.
- **The `\\?\` prefix** on every file operation.
- **`Path.Combine`** discards its first argument when the second is rooted - see the note in
  [PATH-RULES.md](PATH-RULES.md) §4.

---

## 3. Client (Android, Kotlin)

### 3.1 Gradle modules

| Module | Responsibility |
|---|---|
| `:core:protocol` | DTOs, `PathRules` (mirroring `Filum.Protocol`), integrity policy, test vectors |
| `:core:crypto` | key pair in the Android Keystore, pinning `TrustManager`, key fingerprint |
| `:core:net` | OkHttp factory, route racing, binding to a `Network`, mDNS discovery |
| `:core:data` | Room: queue, journal, budget, settings |
| `:core:scan` | `MediaStore` generation counter, directory walk, exclusions |
| `:core:sync` | the engine: session, manifest, queue, upload, bundling, budget |
| `:app` | Compose navigation, screens, dependency wiring, `WorkManager` |

The `core` split is not decoration: it lets the sync engine be tested without starting the
interface, and that engine is by far the largest part of the logic. The screens live in
`:app` rather than in separate `:feature:*` modules - with four screens, the extra module
boundary would have cost more than it bought.

### 3.2 Data model (Room)

| Entity | Key fields |
|---|---|
| `PairedServer` | `id`, `label`, `serverPin`, `keyAlias`, `pairedAt` |
| `Endpoint` | `serverId`, `host`, `port`, `kind` (lan/mdns/overlay/ddns), `lastOkAt`, `lastRttMs` |
| `FileEntry` | `path` (PK), `size`, `mtime`, `state`, `bytesSent`, `attempts`, `lastError` |
| `SyncSession` | `id`, `mode`, `startedAt`, `endedAt`, `filesTotal`, `bytesSent`, `result` |
| `ScanState` | `volume`, `lastGeneration`, `lastFullScanAt` |
| `BudgetWindow` | `hourBucket`, `secondsUsed` - a rolling 24 h window (§3.5) |
| `Exclusion` | `pathPrefix`, `enabled` |
| `LogEvent` | `id`, `at`, `level`, `code`, `message` - trimmed to 200 |
| `Settings` | `schedule`, `requireCharging`, `unmeteredOnly`, `integrityPolicy` |

`FileEntry` states: `PENDING`, `IN_PROGRESS`, `DONE`, `FAILED_TRANSIENT`,
`FAILED_PERMANENT`, `SKIPPED`. Telling the two kinds of failure apart matters - without it,
a file rejected with `422` would return to the queue forever.

### 3.3 Scanning

Two paths, because a full walk over tens of thousands of files is noticeable:

**Fast path (media).** `MediaStore` exposes a `GENERATION_MODIFIED` counter. We remember the
generation from the last scan and ask, in a single query, what has changed since. For the
bulk of the content this is the difference between milliseconds and minutes.

**Full path (walk).** Run on the first scan, after a detected generation reset, and
periodically as reconciliation. Exclusions:

- `Android/data`, `Android/obb` - inaccessible since Android 11; we do not try to work around it,
- `Android/media` - **accessible**, and home to WhatsApp among others; do not exclude,
- `.thumbnails`, `.trashed-*`, `.pending-*`, application cache directories,
- the user's own exclusions - folders or single files - chosen on the "Folders" screen, which
  browses the whole storage.

Both paths apply the same exclusions. Excluding something also marks what already waits under
it in the queue as skipped, because the upload sends whatever waits there. Lifting an exclusion
makes the next cycle a full walk: the files under it have not changed, so the fast path would
never list them.

Both paths skip a file modified within the last minute, which may still be being written
(protocol §5.3). The generation remembered after such a scan stops just below that file's
change, so the next fast scan lists it again instead of leaving it to the periodic walk.

Both paths record `mtime` **in seconds**, normalised in one place (ADR-011).

### 3.4 Route racing

`:core:net` exposes one function: "give me a working HTTP client for this server". Inside it,
protocol §4 happens - a parallel `ping` to every candidate, first correct pin wins, the
result lands in `Endpoint` together with its response time.

Local routes are raced twice: over a socket bound to the Wi-Fi `Network` object and over the
default route, because which of the two survives a VPN depends on the VPN (protocol §4.3).
Overlay-network routes go over the default route. All attempts run at once, and the
transfer follows the one that won.

### 3.5 Scheduling and the six-hour budget

Since Android 15, a `dataSync` foreground service is limited to six hours per day. We treat
this as a push towards a sensible architecture rather than an obstacle: the work has to be
resumable at **three levels**.

1. mid-file - a byte offset (`X-Filum-Offset`),
2. mid-queue - `FileEntry` survives a restart of the process and of the phone,
3. mid-campaign - the library spread over as many cycles as it takes.

With those three in place the limit stops mattering: the `Worker` does what it can, saves
state and ends by itself.

- `PeriodicWorkRequest` with `UNMETERED` and charging constraints.
- `CoroutineWorker` plus `setForeground()` with the `dataSync` type.
- The budget is tracked in `BudgetWindow` over a rolling 24 h window, with a **hard margin**:
  we stop after 5 h, not after 5 h 55 min. Waiting for `onTimeout()` is a mistake - the
  system then kills the work at a moment of its own choosing.
- The user can stop a running cycle from the app or from its notification. The cycle ends the
  way it ends when the budget runs out - a transfer under way stops at the next chunk, the
  rest waits in the queue - and the periodic schedule stays as it was.
- A `WifiLock` in low-latency mode for the duration of a transfer. Without it, Wi-Fi power
  saving can cut throughput several times over while the budget drains regardless.

### 3.6 Policy: connecting is not the same as transferring

Route racing means the application will almost always get through - including over cellular.
The decision to transfer is a separate layer:

| Route | Network | Behaviour |
|---|---|---|
| LAN | unmetered, phone charging | full automatic cycle |
| overlay | unmetered | full cycle, lower priority |
| any | cellular | manual "Sync now" only, with a limit and a note about the size |

The check goes through `NetworkCapabilities`, but **with an active VPN the metered flag is
often misleading**, because the tunnel inherits the underlying network's properties in a
vendor-dependent way. To be verified empirically on the target device, not taken on faith
from the documentation.

---

## 4. The sync cycle

```mermaid
sequenceDiagram
    participant W as Worker (WorkManager)
    participant S as Scanner
    participant N as Route selection
    participant Q as Queue (Room)
    participant Srv as Server

    W->>N: find the server
    N->>Srv: GET /ping (in parallel, every route)
    Srv-->>N: limits + address list
    N->>Q: store the winning route, refresh the candidates

    W->>S: what changed?
    S-->>W: MediaStore delta or a full walk

    W->>Srv: POST /manifest (in batches)
    Srv-->>W: needed[] with offsets
    W->>Q: build the queue

    loop while budget remains
        alt small file
            W->>Srv: POST /bundle (up to 256 files)
        else large file
            W->>Srv: PUT /file (resumable)
        end
        Srv-->>W: progress
        W->>Q: save state
    end

    W->>Q: record budget used and the session result

    W->>Srv: GET /ledger (from the last witnessed head)
    Srv-->>W: lines + signed length and head
    W->>Q: record the head, or raise the alarm
```

The crucial part: **every step of the loop saves state**. Killing the process at any moment
costs at most one chunk of one file.

The last step follows a cycle that completed: the phone holds the server's ledger up to the
head it witnessed last (protocol §9.5, ADR-019). A cycle cut short skips it and loses nothing -
the next check covers every line since that head.

Building the queue also shows what changed on the phone. A file already in the backup that
comes back with another size or modification time has had its content changed. When at least
50 of them change in one cycle (`SyncConfig.massChangeFiles`), the engine writes a warning to
the journal, and the home screen shows it until the person acknowledges it - ransomware
rewrites the files it encrypts. The cycle goes on, since the backup keeps every previous
version. New files do not count: a first backup or a day of photos brings many of them.
Encryption that writes new files and deletes the originals shows up instead as new files here
and as orphans in the next full reconciliation (protocol §5.6).

---

## 5. Server panel

Screens: dashboard (status, devices, storage, ledger state), pairing (QR code), orphan
report.

The panel is reachable **from loopback only**. It issues pairing tokens and shows the
contents of the backup, so exposing it on the network would let a stranger's device pair
without the computer owner knowing (ADR-010).

For the same reason the administrative resources (`/api/v1/admin/*`) are loopback-only -
they are what the tray icon, a separate process, uses.

---

## 6. Testing

- **Path vectors.** `paths.tsv` is loaded by tests on both sides. This is the main mechanism
  keeping the two implementations in agreement.
- **Engine unit tests.** `Filum.Core` and `:core:sync`, with no network and no UI.
- **Integration tests.** `MockWebServer` on the Android side; `WebApplicationFactory` with a
  substituted filesystem on the .NET side.
- **Cross-implementation conformance.** `EndToEndTest` runs the real Kotlin client against
  the real C# server over real mTLS. The unit suites check that each side does what its
  author intended; only this one checks that the intentions agree.
- **Resume scenarios.** Interruption mid-file, a file changing during transfer, a mismatched
  offset, no space left. Each has a corresponding error code in protocol §6.
- **A measurement rig** for the experimental chapter (§7).

---

## 7. Measurements for the thesis

Worth planning from the start, because some of it requires preparing data:

1. **Throughput as a function of file size** - determining the threshold below which
   `POST /bundle` pays off. Backs ADR-008 with numbers rather than a guess.
2. **Transfer parallelism** - 1 / 3 / 8 concurrent uploads.
3. **PC on Wi-Fi versus PC on cable.** When both devices are wireless, every byte crosses the
   same band twice. The difference is large and measurable.
4. **The cost of SHA-256 against library size** - hashing throughput in MB/s on the test
   device, converted into full-scan time for several library sizes. This gives the numbers
   the choice between fast and thorough mode rests on (ADR-016), instead of a single
   measurement tied to one piece of hardware.
5. **Energy per GB** under different settings.
6. **Scan time**: `MediaStore` with the generation counter versus a full directory walk.
7. **Comparison against existing tools** (Syncthing, FolderSync, Resilio) - primarily on
   semantics, not only on speed.

The measurements taken, with their setup and the commands to repeat them, are in
[MEASUREMENTS.md](MEASUREMENTS.md).

---

## 8. Build order

| Stage | Scope | Result |
|---|---|---|
| 1 | `Filum.Protocol` + `:core:protocol`, `PathRules`, vectors | two implementations agreeing at the hardest point |
| 2 | server: `ping`, `manifest`, `PUT`, storage, versions - over HTTP on `localhost` | a working receiver, testable with `curl` |
| 3 | client: scan, manifest, sequential upload, no foreground service | the first end-to-end transfer |
| 4 | mTLS, key pinning, QR pairing | the security model closed |
| 5 | mDNS, route racing, binding to a `Network` | works at home and remotely, with no configuration |
| 6 | `WorkManager`, foreground service, budget | runs by itself, overnight |
| 7 | tray, Blazor panel, Compose screens | a product, not a prototype |
| 8 | `bundle`, parallelism | optimisations backed by the measurements from §7 |
| 9 | `verify`, orphans, adoption mode, integrity ledger | the remaining features |
| 10 | measurements and write-up | the experimental chapter of the thesis |

Adoption mode is the one part of stage 9 not built; protocol §10 says what it waits on.

Stages 1-3 give a working skeleton on which everything else can be tested. Security is
deliberately deferred to stage 4 - on `localhost`, before the first exposure to a network.
That order must not be reversed by putting a server without mTLS on an address reachable
from outside the machine.
