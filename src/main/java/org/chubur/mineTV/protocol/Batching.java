package org.chubur.mineTV.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.type.QueueOp;

/**
 * Client side: splits items into {@code QueueEdit} packets that each fit {@link Protocol#MAX_C2S_BYTES}
 * (PROTOCOL.md §1, §5). The server-side split of {@code QueueState} lives in the server's Broadcaster.
 */
public final class Batching {
    /** Fixed overhead of an ADD QueueEdit besides its items: id + UUID + op + index + list count. */
    private static final int QUEUE_EDIT_OVERHEAD = 1 + 16 + 5 + 5 + 5;

    private Batching() {
    }

    public static int itemSize(QueueItem item) {
        PacketBuffer buf = new PacketBuffer();
        item.write(buf);
        return buf.size();
    }

    /**
     * With {@code replace = true} the first packet is {@code REPLACE_ALL} and the rest are {@code ADD} at the end.
     * With {@code replace = false} every packet is an {@code ADD}; consecutive inserts keep the order.
     */
    public static List<C2SPacket.QueueEdit> addBatches(UUID screenId, int insertIndex, List<QueueItem> items,
            boolean replace) {
        List<C2SPacket.QueueEdit> out = new ArrayList<>();
        int start = 0;
        int nextIndex = insertIndex;
        int budget = Protocol.MAX_C2S_BYTES - QUEUE_EDIT_OVERHEAD;
        while (start < items.size()) {
            int used = 0;
            int end = start;
            while (end < items.size()) {
                int size = itemSize(items.get(end));
                if (end > start && used + size > budget) {
                    break;
                }
                used += size;
                end++;
            }
            List<QueueItem> chunk = List.copyOf(items.subList(start, end));
            if (replace && out.isEmpty()) {
                out.add(new C2SPacket.QueueEdit(screenId, QueueOp.REPLACE_ALL, -1, chunk, null));
                nextIndex = -1;
            } else {
                out.add(new C2SPacket.QueueEdit(screenId, QueueOp.ADD, nextIndex, chunk, null));
                if (nextIndex >= 0) {
                    nextIndex += chunk.size();
                }
            }
            start = end;
        }
        return out;
    }

    /** Encoded size of a packet including its id, for tests and assertions. */
    public static int encodedSize(C2SPacket packet) {
        return PacketCodec.encode(packet).length;
    }
}
