package dev.pricewatch.alert;

import java.util.UUID;

/**
 * One pending notification, read from the outbox.
 *
 * @param id the outbox row's id. Sent to ntfy as the sequence id, so a resend of the same alert
 *     replaces the earlier notification on the phone instead of adding a second one.
 */
public record Alert(UUID id, long targetId, String name, String url, String price, String threshold, int attempt) {
}
