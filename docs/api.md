# API and configuration

Price Watch serves this API on `127.0.0.1:8080`. There is no login, so put authentication in front of it before setting `SERVER_ADDRESS` to anything wider.

## Example

```bash
curl -X POST localhost:8080/targets -H 'Content-Type: application/json' -d '{
  "url": "https://shop.example/keyboard",
  "selector": ".price",
  "threshold": "79.99",
  "currency": "GBP",
  "intervalSeconds": 900
}'
```

## Endpoints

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

## Configuration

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
