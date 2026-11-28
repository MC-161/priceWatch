/**
 * M1 scheduling, made concurrent in M2 and M4. Targets poll themselves, each on its own interval.
 *
 * <ul>
 *   <li>A database job table, not {@code @Scheduled} per target: it survives restarts and every
 *       instance sees the same schedule.
 *   <li>"Next due" is stored, so "what's due?" is one indexed range query.
 *   <li>After downtime, missed polls are skipped, not caught up: next due is now + interval.
 * </ul>
 */
package dev.pricewatch.schedule;
