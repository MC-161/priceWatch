package dev.pricewatch.claim;

import java.util.UUID;

/**
 * A job this instance has claimed. {@code token} identifies this one attempt, so a late result
 * from an earlier attempt can be told apart. Not the instance id: the same instance can claim a
 * job again after its own lease expired, and the id wouldn't distinguish the two attempts.
 */
public record ClaimedJob(long targetId, UUID token) {
}
