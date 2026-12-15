package org.chubur.mineTV.protocol;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.S2CPacket;

/**
 * Client side: reassembles a queue sent as several {@code QueueState} batches with the same revision
 * (PROTOCOL.md §5). Batches of an older revision than the last applied one are dropped; a newer revision
 * discards any partially received older one. One instance per screen; not thread-safe.
 */
public final class QueueAssembler {
    private long appliedRevision = Long.MIN_VALUE;
    private long pendingRevision = Long.MIN_VALUE;
    private QueueItem[] pending = new QueueItem[0];
    private int filled;
    private List<QueueItem> queue = List.of();

    /** Feeds a batch; returns the complete new queue once the last missing batch arrived. */
    public Optional<List<QueueItem>> accept(S2CPacket.QueueState batch) {
        long rev = batch.revision();
        if (rev < appliedRevision) {
            return Optional.empty();
        }
        if (batch.totalCount() < 0 || batch.offset() < 0 || batch.offset() + batch.items().size() > batch.totalCount()) {
            return Optional.empty();
        }
        if (rev != pendingRevision || pending.length != batch.totalCount()) {
            pendingRevision = rev;
            pending = new QueueItem[batch.totalCount()];
            filled = 0;
        }
        List<QueueItem> items = batch.items();
        for (int i = 0; i < items.size(); i++) {
            int slot = batch.offset() + i;
            if (pending[slot] == null) {
                filled++;
            }
            pending[slot] = items.get(i);
        }
        if (filled == pending.length) {
            queue = List.copyOf(Arrays.asList(pending));
            appliedRevision = rev;
            pendingRevision = Long.MIN_VALUE;
            pending = new QueueItem[0];
            filled = 0;
            return Optional.of(queue);
        }
        return Optional.empty();
    }

    public List<QueueItem> queue() {
        return queue;
    }

    public long appliedRevision() {
        return appliedRevision;
    }
}
