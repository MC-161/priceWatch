

<img width="1280" height="360" alt="banner" src="https://github.com/user-attachments/assets/30342a01-2619-438d-986f-6a233832f1c7" />

<br>

![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3-6DB33F?logo=springboot&logoColor=white)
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

**1. Point it at something**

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
A broken selector is a `PARSE_ERROR` with a `NULL` price, enforced by a database constraint. Raw responses are kept so broken parsers can be found and re-run.

</td>
</tr>
<tr>
<td valign="top">

**Polite to upstreams**<br>
It respects `robots.txt` and backs off exponentially, with jitter, on `429`. A per-source circuit breaker stops it hammering a source that's down.

</td>
<td valign="top">

**Source isolation**<br>
Each source has its own backoff and breaker, shared by every instance, and a cap on polls in flight. Polls run on a worker pool, so one slow or blocked source never delays the others.

</td>
<td valign="top">

**Exact money**<br>
Prices are `BigDecimal` ↔ `NUMERIC(19,4)`, compared with `compareTo`. There's no floating point anywhere.

</td>
</tr>
</table>

---

## Quickstart

Requires **Java 21+** and **Docker**.

**1. Start Postgres**

```bash
docker compose up -d postgres
```

**2. Pick an ntfy topic** and subscribe to it in the ntfy app on your phone

```bash
export NTFY_TOPIC=pricewatch-$(openssl rand -hex 4)
```

**3. Start an instance**

```bash
./mvnw spring-boot:run
```

**4. Start a second instance.** It shares the job table and splits the work automatically.

```bash
SERVER_PORT=8081 INSTANCE_ID=instance-b ./mvnw spring-boot:run
```

**5. Run the full suite** (unit tests plus integration tests against real Postgres in Testcontainers)

```bash
./mvnw verify
```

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
| Delivered but never acknowledged → resent, the phone shows one | `AlertIT` |
| 6 dispatchers at once on 200 alerts → each sent once | `AlertIT` |
| Oscillating price → one alert; real recovery → re-armed | `AlertRuleTest`, `AlertIT` |
| 429 with Retry-After → that source backs off; another source keeps polling | `ResilienceIT` |
| Persistently failing source → circuit opens; one probe closes it | `ResilienceIT`, `BreakerTest` |
| A site that drips bytes or goes silent is cut off at the deadline | `ResilienceIT` |
| A slow source can't take every worker | `ResilienceIT` |
| `robots.txt` disallow → never fetched | `ResilienceIT` |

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

Schema reasoning is in [`docs/schema.md`](docs/schema.md).

---

## API

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/targets` | Add a target: `url`, `selector`, `threshold`, `currency`, `intervalSeconds` (≥ 60) |
| `GET` | `/targets` | List targets |
| `GET` | `/targets/{id}` | One target |
| `POST` | `/targets/{id}/poll` | Poll soon: makes the job due and returns `202`. It goes through the normal claim, so it can't race a scheduled poll |
| `GET` | `/targets/{id}/history?limit=100` | Price history, newest first |
| `GET` | `/actuator/health` | Health check |

<details>
<summary><b>Configuration</b></summary>

| Env var | Default | Meaning |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/pricewatch` | JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `pricewatch` | Credentials for the local compose database |
| `SERVER_PORT` | `8080` | HTTP port |
| `INSTANCE_ID` | random UUID, generated once | Shown in logs and written to job claims |
| `NTFY_TOPIC` | (none: alerts are logged) | ntfy topic that notifications go to |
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
├── poll/       fetch (deadline, size cap) → parse · PollOutcome
├── price/      Money, PriceParser
├── alert/      threshold evaluation, hysteresis, outbox, dispatcher
└── source/     per-source backoff, circuit breaker, robots.txt
src/main/resources/db/migration/   Flyway migrations
src/test/java/…                    *Test = unit · *IT = Testcontainers
```

## Stack

**Java 21** · **Spring Boot 3.3** (Web, JDBC `JdbcClient`, Validation, Actuator) · **PostgreSQL 16** · **Flyway** · **jsoup** · **ntfy** · **Testcontainers** · **JUnit 5** · **AssertJ**

## Roadmap

- Adaptive polling, so volatile targets are polled more often
- Trend queries ("has this ever been cheaper?")
- More notification channels
- A UI beyond REST

**Out of scope:** matching products across retailers. One target is one URL is one price series.
