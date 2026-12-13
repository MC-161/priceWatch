<div align="center">

<img src="docs/assets/banner.svg" alt="Price Watch: know when the price drops. One alert when it reaches your number." width="100%">

<br>

![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Tauri](https://img.shields.io/badge/desktop-Tauri-24C8DB?logo=tauri&logoColor=white)

**[Features](#features)** · **[Get started](#get-started)** · **[Architecture](#architecture)** · **[Docs](#docs)**

</div>

Price Watch checks the products you want and sends **one** alert when the price drops to your number. It runs on your own computer, as a Mac app or a local web app.

<p align="center">
  <img src="docs/assets/demo.webp" alt="Demo: paste a product link, pick the price, set your number, and three weeks later the price drops and one alert is sent" width="100%">
  <br><sub>The real app, shown with an example shop and prices.</sub>
</p>

## Features

- **Paste a link, pick the price.** It finds the prices on the page and suggests the right one.
- **One alert per drop.** Sent to your phone through [ntfy](https://ntfy.sh), and to your desktop in the Mac app.
- **Full price history.** Every check is saved and charted for each product.
- **No false alarms.** A page it can't read is an error, never £0, and a suspicious price is checked again first.
- **Your schedule.** Set how often to check each product, or pause everything.
- **No account.** Your watchlist and price history are stored on your computer.

<p align="center">
  <img src="docs/assets/notification.svg" alt="The price crosses £79.99 once, wobbles around it, and the phone shows one notification" width="100%">
</p>

<p align="center">
  <img src="docs/assets/price-history.svg" alt="30 days of prices with one alert, and two failed checks shown as gaps" width="100%">
</p>

### Shops that block automated checks

Some shops, such as Argos and Currys, refuse automated checks, and Price Watch doesn't try to get around that. Its browser extension for Chrome, Edge and Brave saves the price when you open the page yourself. See [how it does on real shops](docs/shops.md).

## Get started

### Mac app

[**Download for Mac**](https://github.com/MC-161/priceWatch/releases/latest) (Apple Silicon)

1. Open the `.dmg` and drag Price Watch to Applications.
2. Open it. macOS blocks it the first time, because it isn't notarised by Apple.
3. Go to **System Settings > Privacy & Security** and click **Open Anyway**.

A short setup guide then helps you connect your phone and browser, and add your first product.

### From source

You need **Java 21+** and **Docker**.

```bash
docker compose up -d postgres
./mvnw spring-boot:run
```

Then open [localhost:8080](http://localhost:8080).

<details>
<summary><b>Build the Mac app</b></summary>
<br>

Needs Apple Silicon, JDK 25, Node and Rust. Docker isn't needed, because the app includes its own database.

```bash
cd desktop && npm install && npm run build
```

The app and a `.dmg` are written to `desktop/src-tauri/target/release/bundle/`.

</details>

<details>
<summary><b>Run the tests</b></summary>
<br>

The backend tests use a real PostgreSQL, so Docker must be running.

```bash
./mvnw verify
```

The extension tests need Node 22 or later.

```bash
cd extension-tests && npm install && npm test
```

</details>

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

### No alert storms

After an alert, small wobbles stay silent. It alerts again only once the price has risen 5% above your number and dropped back.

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

## Docs

- [Architecture in depth](docs/architecture.md): crash recovery, design decisions, and the test behind each guarantee
- [API and configuration](docs/api.md)
- [Real shops](docs/shops.md): how prices are read, and results by shop
- [Database schema](docs/schema.md)

**Built with** Java 21, Spring Boot, PostgreSQL, Flyway, jsoup, Tauri and Testcontainers.
