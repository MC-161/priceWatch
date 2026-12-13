# Architecture

How Price Watch works inside, why it is built this way, and the tests behind each guarantee. For the product itself, see the [README](../README.md).

**[Overview](#overview)** · **[Under the hood](#under-the-hood)** · **[Guarantees](#guarantees-and-how-theyre-proven)** · **[Design decisions](#design-decisions)** · **[Desktop app](#desktop-app)** · **[Browser extension](#browser-extension)** · **[Project layout](#project-layout)**

## Overview

```mermaid
flowchart LR
    subgraph Instances["App instances (N)"]
        A1["Scheduler A"]
        A2["Scheduler B"]
    end

    subgraph PG["PostgreSQL"]
        J[("job table<br/>next_due_at · lease")]
        P[("price history")]
        AS[("alert state")]
        O[("outbox")]
    end

    S1["Source 1"]
    S2["Source 2"]
    D["Outbox dispatcher"]
    N["ntfy → phone"]

    A1 -- "claim due job<br/>SKIP LOCKED + lease" --> J
    A2 -- "claim due job" --> J
    A1 -- "poll (backoff, breaker)" --> S1
    A2 -- "poll" --> S2
    A1 -- "price + decision<br/>one transaction" --> P
    A1 --> AS
    A1 --> O
    O --> D
    D -- "sequence id" --> N

    classDef inst fill:#0c4a6e,stroke:#38bdf8,color:#e0f2fe
    classDef db fill:#1e293b,stroke:#64748b,color:#f1f5f9
    classDef ext fill:#14532d,stroke:#4ade80,color:#dcfce7
    class A1,A2,D inst
    class J,P,AS,O db
    class S1,S2,N ext
```

| Component | Responsibility |
|---|---|
| **Scheduler** | Claims as many due jobs as it has free workers and hands them out. Leases aren't renewed: each one outlasts the worst-case poll, which is checked at startup |
| **Poller** | Fetches the page, parses the price, and returns a typed outcome: `Success`, `ParseFailure` or `FetchFailure` |
| **Completer** | One fenced transaction: saves the poll, checks the threshold, updates alert state, writes an outbox row, updates the source's health, sets the next due time. A result whose lease was lost changes nothing |
| **Dispatcher** | Drains the outbox with `SKIP LOCKED`, sends with the outbox id as ntfy's sequence id, retries with backoff, flags an alert after 10 failed attempts |
| **Source guard** | Per-source backoff, circuit breaker and robots.txt, plus a cap on polls in flight per host |

## Under the hood

### 1. Two instances, one due job

Both instances wake at the same instant and see the same due job. Exactly one wins. If the winner dies mid-poll, its lease expires and the job comes back.

```mermaid
sequenceDiagram
    autonumber
    participant A as Instance A
    participant DB as PostgreSQL
    participant B as Instance B
    A->>DB: SELECT … FOR UPDATE SKIP LOCKED → set lease
    B->>DB: SELECT … FOR UPDATE SKIP LOCKED
    DB-->>A: job #42
    DB-->>B: (skipped, locked)
    A->>A: poll source
    Note over A: crashes mid-poll
    Note over DB: lease expires
    B->>DB: claim due job
    DB-->>B: job #42 (retried)
```

A load test has 8 threads race for 1,000 due jobs and checks that each is claimed exactly once. It runs against real PostgreSQL in Testcontainers, because a mock can't reproduce a lost update.

### 2. Deciding vs sending

Sending a notification is an external call that can't be rolled back, so it never happens inside the transaction. The transaction only records the *intent*:

```mermaid
sequenceDiagram
    autonumber
    participant W as Poller
    participant DB as PostgreSQL
    participant D as Dispatcher
    participant N as ntfy
    rect rgba(56, 189, 248, 0.12)
    W->>DB: BEGIN
    W->>DB: insert price
    W->>DB: threshold crossed → alert state FIRED + outbox row
    W->>DB: COMMIT (decision is durable)
    end
    Note over W,D: a crash here is safe
    rect rgba(74, 222, 128, 0.12)
    D->>DB: claim pending outbox rows
    D->>N: send (sequence id = outbox id)
    N-->>D: ok / timeout
    D->>DB: mark sent (a resend replaces the notification)
    end
```

### 3. No alert storms

<p align="center">
  <img src="assets/alert-rule.svg" alt="Alert rule with hysteresis: one alert on crossing, silent re-crosses inside the band, re-arm above it, second alert" width="100%">
</p>

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Armed
    Armed --> Fired: price ≤ threshold<br/>→ 1 outbox row
    Fired --> Fired: inside band → silent
    Fired --> Armed: price ≥ threshold + 5%<br/>→ re-arm
```

### 4. Upstream resilience

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Closed
    Closed --> Closed: 429, 5xx or timeout → backoff with jitter
    Closed --> Open: 5 consecutive failures
    Open --> HalfOpen: cooldown elapses → one probe
    HalfOpen --> Closed: probe succeeds
    HalfOpen --> Open: probe fails
```

The breaker and backoff live in a `source` table, so every instance sees the same state: one instance learning a site is down stops them all. A backed-off or open source simply has no claimable jobs, so it takes up no workers. Only failures that say the site is unhealthy count: a 404 or a parse failure is one bad target.

### Data model

```mermaid
erDiagram
    TARGET ||--o{ POLL : "history"
    TARGET ||--|| JOB : "schedule"
    TARGET ||--|| ALERT_STATE : "armed / fired"
    TARGET ||--o{ OUTBOX : "notifications"
    SOURCE ||--o{ TARGET : "host"
    TARGET {
        bigserial id PK
        text url
        text selector
        char3 currency "ISO 4217"
        numeric threshold "19,4"
        int interval_seconds ">= 60"
    }
    JOB {
        bigint target_id PK
        timestamptz next_due_at
        text claimed_by
        uuid claim_token "fencing"
        timestamptz lease_expires_at
    }
    POLL {
        bigserial id PK
        timestamptz polled_at
        text status "OK | PARSE_ERROR | FETCH_ERROR"
        numeric price "NULL unless OK"
        text raw_response
    }
    ALERT_STATE {
        bigint target_id PK
        text state "ARMED | FIRED"
        bigint crossing_no
    }
    OUTBOX {
        uuid id PK "ntfy sequence id"
        bigint crossing_no "unique per target"
        jsonb payload
        int attempts
        timestamptz sent_at "NULL = pending"
        timestamptz failed_at "gave up"
    }
    SOURCE {
        text host PK
        text breaker "CLOSED | OPEN | HALF_OPEN"
        int consecutive_failures
        timestamptz next_allowed_at "backoff"
    }
```

## Guarantees and how they're proven

Every guarantee is an automated test against real Postgres, not a comment.

| Guarantee | Test |
|---|---|
| A broken selector is an error, never £0 | `PriceParserTest`, `ManualPollIT` |
| Targets on different intervals keep their own schedules; downtime doesn't cause a catch-up storm | `SchedulerIT` |
| 8 threads, 1,000 due jobs → each claimed exactly once | `ClaimIT` |
| Instance dies mid-poll → its lease expires and the job is claimed again | `ClaimIT` |
| A stalled instance's late result is discarded (fencing) | `ClaimIT`, `AlertIT` |
| A failure after the outbox insert → poll, alert and outbox all roll back | `AlertIT` |
| A threshold changed while a check is running → the new one decides; edits and checks at once never deadlock | `AlertIT` |
| A price that halves or doubles → checked again before any alert | `AlertIT` |
| Badges, savings, old prices and other currencies are never read as the price | `PriceParserTest` |
| The extension's key goes only to an app that proves it holds the key's hash, even when a pretender passes on the real app's answers | `ExtensionIT`, `extension-tests/` |
| Turning phone alerts on or off applies to the next alert, and the record says where each one went | `PhoneAlertsIT` |
| Delivered but never acknowledged → resent, the phone shows one | `AlertIT` |
| 6 dispatchers at once on 200 alerts → each sent once | `AlertIT` |
| Oscillating price → one alert; real recovery → re-armed | `AlertRuleTest`, `AlertIT` |
| 429 with Retry-After → that source backs off; another source keeps polling | `ResilienceIT` |
| Persistently failing source → circuit opens; one probe closes it | `ResilienceIT`, `BreakerTest` |
| A bad redirect, an endless Retry-After or a stray NUL character → still a recorded check, never a silent loop | `ResilienceIT`, `RetryAfterTest` |
| A brief failure is retried soon, then less often; a 429 isn't | `ResilienceIT` |
| A site that drips bytes or goes silent is cut off at the deadline | `ResilienceIT` |
| A slow source can't take every worker | `ResilienceIT` |
| `robots.txt` disallow → never fetched | `ResilienceIT` |
| Private and internal addresses can't be watched or previewed, even through a redirect | `UrlGuardTest`, `SsrfIT` |
| "Find price" suggests only selectors that poll to the same price | `PriceDetectorTest`, `ApiIT` |
| A product-data path finds the same variant after the shop reorders them | `StructuredDataTest` |
| A price drawn by JavaScript is polled from the rendered page; a page that never finishes is cut off | `PageRendererTest`, `ManualPollIT` (run when a browser is installed) |

## Design decisions

| Decision | Chosen | Why |
|---|---|---|
| Money | `BigDecimal` scale 4 ↔ `NUMERIC(19,4)` | No float drift; `compareTo`, because `equals` treats `1.0` and `1.00` as different |
| Parse failure | `PARSE_ERROR` + `NULL` price, enforced by a check constraint | A `0` would satisfy every threshold |
| Raw responses | Stored per poll | Find and replay silently broken parsers |
| Scheduler | DB-backed job table | Survives restarts and coordinates N nodes, which Spring's `@Scheduled` alone can't |
| Next due time | Stored | Survives restarts; one indexed range scan finds due work |
| Missed polls | Collapsed into one catch-up poll | Stale polls are worthless; replaying them would hammer the source |
| Claiming | `FOR UPDATE SKIP LOCKED` + lease | No contention between instances; the lease recovers dead instances |
| Isolation | `READ COMMITTED` + row locks | Row locks prevent the lost update; no need for `SERIALIZABLE` retries |
| Network vs transactions | No transaction held across a fetch | Latency never holds locks |
| Delivery | Outbox, at least once, deduplicated by ntfy sequence id | Exactly-once *delivery* over a network doesn't exist; at-least-once plus receiver deduplication gives an exactly-once *effect* |
| Fencing | A claim token per attempt | The same instance can reclaim after its own lease expires, so its id can't tell attempts apart |
| Breaker state | In Postgres, shared | In-memory breakers per JVM would each learn about an outage separately |
| Re-arming | Hysteresis band (5%) | One alert per real drop, not per wobble |
| Reading the price | Product data (JSON-LD) first, then CSS, then a headless browser | Shops keep their product data stable for Google, so it outlasts redesigns. A browser costs seconds and a process per check, so it's only the fallback |
| Variants in product data | Named by SKU, URL or name, not by position | Position changes when a shop reorders options, which would silently move the watch to another variant's price |
| JavaScript pages | The computer's own Chrome-family browser, not a bundled one | Edge comes with Windows, and on macOS and Linux it uses Chrome, Edge, Chromium or Brave if one is installed. Bundling Chromium would add over 100 MB to a small app |

Schema reasoning is in [schema.md](schema.md).

## Desktop app

The same app, installed like any other. Open it, and your watchlist is there.

- **One UI.** The window shows the backend's own pages, so the desktop app and the web app never drift apart.
- **Real Postgres, embedded.** The app starts its own PostgreSQL server, with your data in its own folder. Not SQLite: claiming relies on `FOR UPDATE SKIP LOCKED` and partial indexes, so the desktop app runs exactly the same SQL as a multi-instance server. It's a deployment mode, not a fork.
- **Keeps watching in the background.** Closing the window leaves it running in the menu bar, with a count of products at your price, Pause checks, and Open at login.
- **A setup guide** opens the first time: connect your phone, connect your browser, add a product. Each step ticks itself off once it works, and it can be skipped or reopened from **Status**.
- **Phone alerts without any setup files.** The guide makes a private, unguessable ntfy topic and shows a QR code (Android) or the name to enter (iPhone). Send a test, and turn it off any time, with no restart.
- **Notifications on the computer too**, next to ntfy on your phone. Each alert shows once: the outbox delivers at least once and the app remembers the alert ids it has shown.
- **Nothing else can use it.** At each launch the app makes a 256-bit secret and gives it only to its own window, as an HttpOnly, SameSite=Strict cookie. Every path except the pages and their assets needs it, decided on the same decoded path Spring routes by, so `/%74argets` and `;` tricks get a 401 too. The database itself needs a password, kept in a file only you can read, and runs with fsync on, so a power cut can't corrupt it. The window's secret is sent only after the backend proves it's the one the app just started, so a program that grabbed the port first gets nothing.
- **It says when it has stopped.** If the backend dies the app starts it again, and if it dies again soon after you get a notification, not silence.

```mermaid
flowchart LR
    subgraph App["Price Watch.app"]
        S["Tauri shell<br/>window, tray, notifications"]
        subgraph B["Backend (child process)"]
            J["Spring Boot jar<br/>on a bundled Java runtime"]
            P[("Embedded PostgreSQL")]
        end
    end
    S -- "starts on a local port<br/>with a fresh secret" --> J
    S -- "window loads 127.0.0.1" --> J
    J --> P
```

**How it starts and stops.** The shell picks a local port and a fresh secret, starts the backend, and shows a loading screen until `/actuator/health` says UP. On Quit it asks the backend to shut down, so the database closes cleanly, and only kills it after 15 seconds. If the shell crashes, the backend notices its parent has gone and shuts itself down, and if the backend itself was killed, the next launch stops the Postgres it left behind. Quitting takes under a second.

**Build it** (macOS, Apple Silicon; needs JDK 25, Node and Rust):

```bash
cd desktop && npm install && npm run build
```

That builds the jar, a trimmed Java runtime with `jlink` (from Java 25, supported until 2030, about 55MB, and checks the backend really starts on it), and `Price Watch.app` plus a `.dmg` of about 120MB in `desktop/src-tauri/target/release/bundle/`. `npm run dev` runs it against the jar from `./mvnw package` instead.

The app's signature is ad-hoc: macOS can tell if the app has been altered, but it isn't notarised by Apple, so macOS blocks the first open on another Mac until you allow it in System Settings > Privacy & Security > Open Anyway.

## Browser extension

For shops that refuse automated checks. You open the product page as you normally would, and the extension saves the price it shows to Price Watch on your computer. It never loads a page by itself, so it can't spot a drop while you're away; Price Watch reminds you when it's time to look again.

**Install it** (Chrome, Edge or Brave): open the setup guide's **Browser extension** step and follow it. The app carries the extension inside it: **Show the folder** puts it on your computer, ready to drag onto the browser's extensions page, and a one-time code connects the two. The guide notices when they're connected.

- **Add a product:** open its page and click Price Watch. The name, picture and price are filled in from the shop's own product data.
- **Update on every visit:** choose "Update when I visit…" to let the extension read that one shop. On every other shop it can read a page only when you click its button.
- **It doesn't save a price it isn't sure of.** Without a click, the product data must give one price, the page must show that same price, and the data must be about this page. A price under half or over double the last one always waits for your OK, so a misread can't send a false alert.
- **Its key opens four things:** recognise a page, add a product, save a price, connect. It can't list, change or delete your products, and web pages can't use it. Price Watch stores only a hash of the key. "Disconnect all" on the Status page cancels it.
- **It checks who it's talking to.** Any program on your computer could wait on that port, so before the key is sent Price Watch has to answer a fresh random challenge with an HMAC that only it can make, tied to its port so the answer can't be relayed.

The desktop app listens on one of ports 47810 to 47814 so the extension can find it; run as a server, it's found on 8080.

## Project layout

```
src/main/java/dev/pricewatch/
├── target/     REST API and repository
├── schedule/   job table, heartbeats, worker pool
├── claim/      SKIP LOCKED claiming, leases, fencing, the transactional complete
├── poll/       fetch (deadline, size cap) → parse, render fallback · PollOutcome
├── price/      Money, PriceParser, PriceDetector, StructuredData (JSON-LD paths)
├── alert/      threshold evaluation, hysteresis, outbox, dispatcher
├── source/     per-source backoff, circuit breaker, robots.txt
├── web/        preview, alerts and status endpoints, page routes, error format, local access guard
├── extension/  connecting the browser extension, and the few endpoints it can use
└── desktop/    embedded Postgres, the endpoints the desktop shell uses, desktop notifications
src/main/resources/static/         the UI: four pages, plain HTML, CSS and JavaScript
desktop/                           the desktop app: Tauri shell (Rust), splash page, build script
extension/                         the browser extension (Chrome, Edge, Brave), plain JavaScript
extension-tests/                   its tests: Node's test runner, and the real extension in a real browser
src/main/resources/db/migration/   Flyway migrations
src/test/java/…                    *Test = unit · *IT = Testcontainers
```
