/**
 * M4: resilience against upstreams. One bad site must never delay or block the others.
 *
 * <ul>
 *   <li>{@link dev.pricewatch.source.Backoff}: exponential with full jitter, honouring Retry-After.
 *   <li>{@link dev.pricewatch.source.Breaker}: circuit breaker transitions.
 *   <li>{@link dev.pricewatch.source.SourceHealth}: that state in the {@code source} table, shared
 *       by all instances. A backed-off or open host simply has no claimable jobs, so it takes no workers.
 *   <li>{@link dev.pricewatch.source.HostLimiter}: caps polls in flight per host, for slow-but-working sites.
 *   <li>{@link dev.pricewatch.source.RobotsPolicy}: robots.txt, cached per site.
 * </ul>
 */
package dev.pricewatch.source;
