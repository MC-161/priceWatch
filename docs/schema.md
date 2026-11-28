# Schema

Source of truth: `src/main/resources/db/migration/`. This page records *why*.

## `target`

| Column | Type | Notes |
|---|---|---|
| `url` | text | One target = one URL = one price series. No cross-source matching. |
| `selector` | text | CSS selector. `content` attribute is preferred over text if present. |
| `currency` | char(3) | ISO 4217. Prices are never compared across currencies. |
| `threshold` | numeric(19,4) | Alert when price is **at or below** this. |
| `interval_seconds` | int | ≥ 60. Per-target poll interval. |

## `poll`

One row per attempt, including failures.

| Column | Notes |
|---|---|
| `status` | `OK`, `PARSE_ERROR`, `FETCH_ERROR` |
| `price` | `NULL` unless `OK`. Enforced by `price_iff_ok` check. A failure is never stored as 0. |
| `raw_response` | Body as fetched. Lets a silently broken parser be detected and re-parsed later. |

## Decisions

- **Money:** `BigDecimal` at scale 4 ↔ `NUMERIC(19,4)`. Never `double`.
- **Parse failure:** an error status with `NULL` price, not `0`. A `0` would satisfy every threshold and fire a false alert.
- **Raw responses:** stored per poll. Storage cost is the price of being able to replay parsers. There's no retention job yet, so this grows without limit.

## `job` (V2, V3)

One row per target: its schedule, and who holds it right now.

| Column | Notes |
|---|---|
| `next_due_at` | Stored, so "what's due?" is one indexed range query. Set to `now() + interval` when a poll completes, so downtime causes no catch-up storm. |
| `claimed_by` | Which instance holds it. For people reading logs, not for correctness. |
| `claim_token` | One UUID per attempt. `complete()` only succeeds with the current token (fencing), so a stalled instance's late result is discarded. |
| `lease_expires_at` | After this anyone may claim it again, so a dead instance's job comes back with nothing detecting the death. The `claim_all_or_nothing` check keeps the three claim columns in step. |

## `alert_state` and `outbox` (V4)

| Column | Notes |
|---|---|
| `alert_state.state` | `ARMED` or `FIRED`: the hysteresis. Fires at or below the threshold, re-arms at threshold × (1 + band). |
| `alert_state.crossing_no` | Goes up by one per alert. |
| `outbox` | Written in the same transaction as the poll that caused it. `UNIQUE (target_id, crossing_no)`: the database refuses two alerts for one crossing even if the Java is wrong. |
| `outbox.id` | Sent as ntfy's sequence id, so a resend replaces the notification. |
| `outbox.next_attempt_at` | Retry time, and the dispatcher's lease while sending. |
| `outbox.failed_at` | Given up after `max-attempts`; needs a person. |

## `source` (V5)

One row per host, shared by all instances.

| Column | Notes |
|---|---|
| `breaker` | `CLOSED`, `OPEN` or `HALF_OPEN`. `open_until` is the cooldown when open, and the probe's deadline when half-open, so a probe whose instance died can't block the host forever. |
| `consecutive_failures` | Only failures that say the site is unhealthy: timeouts, 5xx, 429. |
| `next_allowed_at` | Backoff: no claims for this host before then. |

`target.host` (lower-cased) links a target to its source.
