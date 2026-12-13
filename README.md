

<img width="1280" height="360" alt="banner" src="https://github.com/user-attachments/assets/30342a01-2619-438d-986f-6a233832f1c7" />

<br>

![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Testcontainers](https://img.shields.io/badge/tested%20with-Testcontainers-2496ED?logo=docker&logoColor=white)
![Alerts](https://img.shields.io/badge/alerts-exactly--once-f59e0b)
![Scaling](https://img.shields.io/badge/instances-N-38bdf8)

**[How it works](#how-it-works)** · **[Features](#features)** · **[Quickstart](#quickstart)** · **[Under the hood](#under-the-hood)** · **[Guarantees](#guarantees-and-how-theyre-proven)** · **[API](#api)**

</div>

---

Price Watch watches the things you care about and pings your phone **once** when the price drops below your number. It doesn't send two pings, or a burst of them every time the price wobbles, and it doesn't fire a false alarm because a retailer redesigned their page.

Under the hood it's a **distributed job scheduler with exactly-once alerting**, essentially a market-data alerting system with a slower clock. Run one instance or five against the same Postgres: every target is polled on its own schedule, only one attempt's result ever counts, and every threshold crossing produces one notification on your phone, even if an instance is killed mid-flight.

<table>
<tr>
<td width="55%" valign="middle">
<img src="docs/assets/price-history.svg" alt="30-day price history with one alert and two failed polls shown as gaps" width="100%">
</td>
<td width="45%" valign="middle" align="center">
!<img width="420" height="340" alt="notification" src="https://github.com/user-attachments/assets/40980729-2686-4d8d-8189-f2fd73c90665" /><div align="center">
</td>
</tr>
<tr>
<td align="center"><sub>Every poll is stored. Failed polls are gaps, never £0.</sub></td>
<td align="center"><sub>One crossing, one notification.</sub></td>
</tr>
</table>

---

## How it works

**1. Point it at something.** Open `http://localhost:8080`, press **Add a product** and paste the product page's address. Price Watch loads the page and lists the prices it finds, likeliest first: the one that matches the page's product data comes first, and old prices, discounts and basket totals are flagged, so you pick the right one instead of writing a CSS selector. It picks up the product's picture too. Then set the price you'd pay and how often to check.

Or through the API:

```bash
curl -X POST localhost:8080/targets -H 'Content-Type: application/json' -d '{
  "url": "https://shop.example/keyboard",
  "selector": ".price",
  "threshold": "79.99",
  "currency": "GBP",
  "intervalSeconds": 900
}'
```

**2. It watches on its own schedule.** Each target has its own interval. Whichever instance is free claims the due poll, and no other instance can take it at the same time.

```json
{ "id": 2, "status": "OK",          "price": 77.49, "httpStatus": 200, "error": null }
{ "id": 3, "status": "PARSE_ERROR", "price": null,  "httpStatus": 200, "error": "no price at selector .price" }
```

**3. You hear about it once.** When the price drops below £79.99, a single push notification reaches your phone through [ntfy](https://ntfy.sh). If the price then wobbles around the threshold you get nothing more, until it climbs clear of a reset band and the alert re-arms.

---

## Features

<table>
<tr>
<td width="33%" valign="top">

**Per-target schedules**<br>
Each target polls on its own interval. The next due time is stored, not computed, so it survives restarts. Polls missed during downtime are collapsed into one catch-up poll, not replayed one by one.

</td>
<td width="33%" valign="top">

**Horizontal scaling**<br>
Add instances to add throughput. Instances claim jobs with `FOR UPDATE SKIP LOCKED` and a lease, so they never contend for or duplicate work.

</td>
<td width="33%" valign="top">

**Crash-safe claiming**<br>
Kill an instance mid-poll and its lease expires. Another instance picks the job up, so nothing is orphaned or claimed forever.

</td>
</tr>
<tr>
<td valign="top">

**Exactly-once alerts**<br>
The alert decision and the price commit together in one transaction. A transactional outbox delivers it at least once, and ntfy's sequence id makes a resend replace the notification instead of adding one: exactly one on the phone.

</td>
<td valign="top">

**No alert storms**<br>
A reset band (hysteresis) means a price hovering around the threshold produces one alert, not twenty.

</td>
<td valign="top">

**No false alarms**<br>
A broken selector is a `PARSE_ERROR` with a `NULL` price, enforced by a database constraint. Raw responses are kept so broken parsers can be found and re-run. "-15% £84.99" reads as £84.99, another currency is refused, and a price that halves or doubles is checked again within five minutes before anyone is told.

</td>
</tr>
<tr>
<td valign="top">

**Polite to upstreams**<br>
It respects `robots.txt` and backs off exponentially, with jitter, on `429`. A per-source circuit breaker stops it hammering a source that's down.

</td>
<td valign="top">

**Source isolation**<br>
Each source has its own backoff and breaker, shared by every instance, and a cap on polls in flight. Polls run on a worker pool, so one slow or blocked source never delays the others. A brief failure is tried again after 1, 5 and 15 minutes, then hourly, so a dropped connection never costs a daily check its day.

</td>
<td valign="top">

**Exact money**<br>
Prices are `BigDecimal` ↔ `NUMERIC(19,4)`, compared with `compareTo`. There's no floating point anywhere.

</td>
</tr>
</table>

### On real shops

Price Watch reads a page in three ways, cheapest first, and never tries to get past bot protection:

1. **The page's product data.** Shops put their price in schema.org product data (JSON-LD) so Google Shopping can read it, even when the price you see is drawn by JavaScript. Price Watch watches that data with a path such as `json-ld:[@type=Product]/offers/price`. It names a variant by its SKU rather than its position, so the path still works after a redesign or after the shop reorders variants.
2. **The page as sent**, with a CSS selector, for shops without product data.
3. **The page rendered in your own Chrome, Edge, Chromium or Brave**, headless and in the background, only when the first two find nothing. It uses a fresh, empty browser profile and the browser's own headless user agent. Set `PRICEWATCH_RENDER=false` to turn it off.

These are the results from real UK product pages, tested December 2026:

| Shop | Result |
|---|---|
| John Lewis | Works, from the product data. Each phone variant is listed with its SKU, and the one on the page comes first (£999.00). The price element's class has a build hash (`price__now__Zn8Ia`) that changes on redeploys; the data path doesn't. A scheduled check read £999.00. |
| Logitech | Works, from the product data: `[sku=910-007501]/offers/price` (£81.99), in place of a 900-character CSS path through its Svelte layout. The £89.99 strikethrough price is flagged as an old price. |
| Apple | Works, from the product data: "from £1,299" for MacBook Air, labelled as the lowest of several options. The plain page's top amount, £1,200, was a finance calculator's example, now flagged. |
| Scan | Works with a CSS selector. "Find price" picks `.product-prices .price`, scheduled checks read £199.99, and the product photo shows. |
| Amazon UK | Works on in-stock listings. It picks the price you'd pay (`#apex-pricetopay-accessibility-label`, £78.49), not the £5.39 product-care add-on, and a live check fired an alert. Amazon sometimes serves a robot check instead; Price Watch recognises it and backs off. Amazon's conditions of use don't allow automated access, so keep checks infrequent and for personal use. |
| CeX | Its page is built by JavaScript, and it shows a Cloudflare robot check to headless browsers. Price Watch recognises the check and doesn't get past it. |
| Argos, Currys, Box | Refuse automated requests with HTTP 403, and Price Watch doesn't disguise itself to get in. You open the page yourself and the [browser extension](#browser-extension) saves its price, or you type it. Either way you get a reminder to look again, and the same history, chart and alerts. |

Out-of-stock and discontinued pages are recognised too: the only prices on them belong to recommended products, and the Add page says so instead of watching the wrong product.

---

## Quickstart

Requires **Java 21+** and **Docker**.

**1. Start Postgres**

```bash
docker compose up -d postgres
```

**2. Start an instance**, then open [localhost:8080](http://localhost:8080)

```bash
./mvnw spring-boot:run
```

It listens on `127.0.0.1` only. There's no login, and anyone who can reach it can make it fetch pages, so put authentication in front of it before setting `SERVER_ADDRESS` to anything wider.

**3. Follow the setup guide** that opens the first time, or go to [localhost:8080/setup](http://localhost:8080/setup). It connects your phone and your browser.

**4. Start a second instance.** It shares the job table and splits the work automatically.

```bash
SERVER_PORT=8081 INSTANCE_ID=instance-b ./mvnw spring-boot:run
```

**5. Run the full suite** (unit tests plus integration tests against real Postgres in Testcontainers)

```bash
./mvnw verify
```

The browser extension has its own (Node 22 or later). The second command loads it in a real Chromium against a copy of the app with a throwaway database, so quit Price Watch first.

```bash
cd extension-tests && npm install && npm test
npm run test:e2e
```

---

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

The app's signature is ad-hoc: macOS can tell if the app has been altered, but it isn't notarised by Apple, so on another Mac the first open needs right-click, then Open.

## Browser extension

For shops that refuse automated checks. You open the product page as you normally would, and the extension saves the price it shows to Price Watch on your computer. It never loads a page by itself, so it can't spot a drop while you're away; Price Watch reminds you when it's time to look again.

**Install it** (Chrome, Edge or Brave): open the setup guide's **Browser extension** step and follow it. The app carries the extension inside it: **Show the folder** puts it on your computer, ready to drag onto the browser's extensions page, and a one-time code connects the two. The guide notices when they're connected.

- **Add a product:** open its page and click Price Watch. The name, picture and price are filled in from the shop's own product data.
- **Update on every visit:** choose "Update when I visit…" to let the extension read that one shop. On every other shop it can read a page only when you click its button.
- **It doesn't save a price it isn't sure of.** Without a click, the product data must give one price, the page must show that same price, and the data must be about this page. A price under half or over double the last one always waits for your OK, so a misread can't send a false alert.
- **Its key opens four things:** recognise a page, add a product, save a price, connect. It can't list, change or delete your products, and web pages can't use it. Price Watch stores only a hash of the key. "Disconnect all" on the Status page cancels it.
- **It checks who it's talking to.** Any program on your computer could wait on that port, so before the key is sent Price Watch has to answer a fresh random challenge with an HMAC that only it can make, tied to its port so the answer can't be relayed.

The desktop app listens on one of ports 47810 to 47814 so the extension can find it; run as a server, it's found on 8080.

---

## Architecture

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

---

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

The bug was reproduced before it was fixed. With naive claiming at `READ COMMITTED` and no locking, two instances double-claimed the same job under load:

<!-- TODO: paste the real log excerpt from the M2 reproduction -->
```diff
  [instance-a] claimed job 42 (target=7)
- [instance-b] claimed job 42 (target=7)   <-- double claim
```

After the fix, the same load test shows each job claimed exactly once. It runs against **real PostgreSQL via Testcontainers**, because a mock can't reproduce a lost update.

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
  <img src="docs/assets/alert-rule.svg" alt="Alert rule with hysteresis: one alert on crossing, silent re-crosses inside the band, re-arm above it, second alert" width="100%">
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

---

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

### In production

<!-- Fill these in from real runs; don't estimate. -->
| Metric | Result |
|---|---|
| Sustained polls / hour across N targets, no rate limits tripped | TBD |
| Longest unattended run | TBD |
| False alerts over that run | TBD |

---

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

Schema reasoning is in [`docs/schema.md`](docs/schema.md).

---

## API

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/targets/preview` | Fetch a page once and list the prices on it, without saving. With `selector`, also says what that selector finds |
| `POST` | `/targets` | Add a target: `url`, `selector`, `threshold`, `currency`, `intervalSeconds` (≥ 60), optional `name` and `imageUrl` |
| `GET` | `/targets` | List targets, each with its latest price, alert state, last check and site health, and why it needs attention |
| `GET` | `/targets/{id}` | One target, the same way |
| `PATCH` | `/targets/{id}` | Change `name`, `threshold` or `intervalSeconds`. A new threshold re-arms the alert |
| `DELETE` | `/targets/{id}` | Stop watching. Deletes its history and alerts too |
| `POST` | `/targets/{id}/poll` | Poll soon: makes the job due and returns `202`. It goes through the normal claim, so it can't race a scheduled poll. `409` while checks are paused |
| `GET` | `/targets/{id}/history?limit=100` | Price history, newest first. With `days=30`, every check in that window, oldest first |
| `GET` | `/targets/{id}/alerts` | Alerts for this target: sent (and where to), pending or failed |
| `POST` | `/alerts/{id}/retry` | Send a failed alert again |
| `POST` | `/targets/manual` | Add a target whose prices you enter: `url`, `price`, `threshold`, `currency`, `intervalSeconds` (the reminder, ≥ 3600) |
| `POST` | `/targets/{id}/price` | Save a price you read off the page. Manual targets only |
| `GET` `POST` `DELETE` | `/alerts/phone` | Phone alerts: see the topic and QR code, turn them on, turn them off |
| `POST` | `/alerts/phone/test` | Send a test notification to the phone |
| `POST` | `/alerts/phone/confirm` | Record that the test arrived |
| `GET` | `/system/setup` | What the setup guide still has to do |
| `POST` | `/system/setup/finish` | Stop offering the setup guide |
| `GET` `DELETE` | `/extension` | How many browsers are connected; disconnect them all |
| `POST` | `/extension/folder` | Put the extension in a folder on this computer and show it |
| `POST` | `/extension/code` | A one-time code for connecting a browser |
| `POST` | `/extension/api/…` | What the browser extension uses, with its own key: `connect`, `lookup`, `products`, `price` |
| `GET` | `/system` | Jobs due and claimed, which instances hold claims, each site's breaker and backoff, the outbox, whether checks are paused, where alerts go |
| `GET` | `/actuator/health` | Health check |

<details>
<summary><b>Configuration</b></summary>

| Env var | Default | Meaning |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/pricewatch` | JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `pricewatch` | Credentials for the local compose database |
| `SERVER_PORT` | `8080` | HTTP port |
| `SERVER_ADDRESS` | `127.0.0.1` | Interface to listen on. Only widen it behind authentication |
| `INSTANCE_ID` | random UUID, generated once | Shown in logs and written to job claims |
| `NTFY_TOPIC` | (none) | Fixes the ntfy topic. Without it, turn phone alerts on from the Status page |
| `NTFY_BASE_URL` | `https://ntfy.sh` | ntfy server |
| `PRICEWATCH_SCHEDULER_BATCHSIZE` | `10` | Most jobs claimed per tick |
| `PRICEWATCH_SCHEDULER_WORKERS` | `8` | Poll threads; a tick never claims more jobs than are free |
| `PRICEWATCH_SCHEDULER_LEASE` | `2m` | How long a claim lasts. Must outlast two fetch deadlines plus 10s, or the app won't start |
| `PRICEWATCH_HTTP_DEADLINE` | `30s` | The whole fetch, connect to last byte |
| `PRICEWATCH_ALERT_REARMBAND` | `0.05` | Price must rise this far above the threshold to re-arm |
| `PRICEWATCH_SOURCE_BREAKERTHRESHOLD` | `5` | Consecutive source failures before its circuit opens |
| `PRICEWATCH_SOURCE_MAXCONCURRENTPERHOST` | `2` | Polls in flight to one host, per instance |

</details>

---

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

## Stack

**Java 21** · **Spring Boot 4.1** (Web, JDBC `JdbcClient`, Validation, Actuator) · **PostgreSQL 16** · **Flyway** · **jsoup** · **ntfy** · **Testcontainers** · **JUnit 5** · **AssertJ**

## Roadmap

- Adaptive polling, so volatile targets are polled more often
- Trend queries ("has this ever been cheaper?")
- More notification channels
- Pause and resume a target
- Logins, so it can be run somewhere other than your own machine
- A notarised desktop app, and builds for Intel Macs, Windows and Linux

**Out of scope:** matching products across retailers. One target is one URL is one price series.
