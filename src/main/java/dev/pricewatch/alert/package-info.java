/**
 * M3: exactly-once alerting. One threshold crossing, one notification, through crashes and retries.
 *
 * <ul>
 *   <li>{@link dev.pricewatch.alert.AlertRule}: the hysteresis decision, pure.
 *   <li>{@link dev.pricewatch.alert.AlertService}: runs inside the fenced complete(), so the poll,
 *       the alert state and the outbox row commit together.
 *   <li>{@link dev.pricewatch.alert.AlertDispatcher}: sends from the outbox afterwards, at least once.
 *   <li>{@link dev.pricewatch.alert.NtfyNotifier}: deduplicates resends by sequence id at the receiver.
 * </ul>
 */
package dev.pricewatch.alert;
