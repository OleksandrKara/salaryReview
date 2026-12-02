import type { SmsMessageDto } from '../../lib/types';

/** Id of the newest inbound text in a thread (0 when the client never wrote). */
export function newestInboundId(messages: Pick<SmsMessageDto, 'id' | 'direction'>[]): number {
  let max = 0;
  for (const m of messages) if (m.direction === 'INBOUND' && m.id > max) max = m.id;
  return max;
}

/**
 * Whether a refreshed thread brings an inbound text the open screen has not shown yet. Only such a text
 * is "read on arrival" for someone looking at the thread. A refresh caused by anything else (another
 * person marking the thread unread, a status change) must leave the read state alone, otherwise every
 * open copy of the thread, including a second tab, flips "Mark as unread" straight back to read.
 */
export function hasNewInbound(seenId: number, messages: Pick<SmsMessageDto, 'id' | 'direction'>[]): boolean {
  return newestInboundId(messages) > seenId;
}
