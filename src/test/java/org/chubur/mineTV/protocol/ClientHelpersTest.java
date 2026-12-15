package org.chubur.mineTV.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.QueueOp;
import org.chubur.mineTV.protocol.type.SourceType;
import org.junit.jupiter.api.Test;

/** Client-side batching ({@link Batching}) and reassembly ({@link QueueAssembler}). */
class ClientHelpersTest {

    private static final UUID SCREEN = UUID.randomUUID();

    private static List<QueueItem> items(int count, int urlLength) {
        List<QueueItem> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String url = "https://example.com/" + i + "/" + "x".repeat(urlLength);
            out.add(new QueueItem(UUID.randomUUID(), url, SourceType.DIRECT, "Title " + i, 60_000 + i,
                    UUID.randomUUID()));
        }
        return out;
    }

    @Test
    void smallListIsOnePacket() {
        List<QueueItem> items = items(3, 10);
        List<C2SPacket.QueueEdit> batches = Batching.addBatches(SCREEN, -1, items, false);
        assertEquals(1, batches.size());
        assertEquals(QueueOp.ADD, batches.get(0).op());
        assertEquals(items, batches.get(0).items());
    }

    @Test
    void largeListIsSplitUnderTheLimitInOrder() {
        List<QueueItem> items = items(200, 1500);
        List<C2SPacket.QueueEdit> batches = Batching.addBatches(SCREEN, -1, items, true);
        assertTrue(batches.size() > 1, "must be split");
        assertEquals(QueueOp.REPLACE_ALL, batches.get(0).op());
        List<QueueItem> joined = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            C2SPacket.QueueEdit b = batches.get(i);
            if (i > 0) {
                assertEquals(QueueOp.ADD, b.op());
                assertEquals(-1, b.index());
            }
            byte[] bytes = PacketCodec.encode(b);
            assertTrue(bytes.length <= Protocol.MAX_C2S_BYTES, "batch " + i + " is " + bytes.length + " bytes");
            assertEquals(b, PacketCodec.decodeC2S(bytes), "round trip");
            joined.addAll(b.items());
        }
        assertEquals(items, joined);
    }

    @Test
    void insertsKeepTheirOrder() {
        List<QueueItem> items = items(60, 1500);
        List<C2SPacket.QueueEdit> batches = Batching.addBatches(SCREEN, 5, items, false);
        int expected = 5;
        for (C2SPacket.QueueEdit b : batches) {
            assertEquals(expected, b.index());
            expected += b.items().size();
        }
    }

    private static List<S2CPacket.QueueState> split(long revision, List<QueueItem> items, int per) {
        List<S2CPacket.QueueState> out = new ArrayList<>();
        for (int off = 0; off < items.size(); off += per) {
            out.add(new S2CPacket.QueueState(SCREEN, revision, items.size(), off,
                    items.subList(off, Math.min(items.size(), off + per))));
        }
        return out;
    }

    @Test
    void assemblerAcceptsBatchesInAnyOrder() {
        List<QueueItem> items = items(25, 5);
        List<S2CPacket.QueueState> batches = split(7, items, 4);
        Collections.shuffle(batches, new Random(1));
        QueueAssembler a = new QueueAssembler();
        Optional<List<QueueItem>> result = Optional.empty();
        for (int i = 0; i < batches.size(); i++) {
            result = a.accept(batches.get(i));
            assertEquals(i == batches.size() - 1, result.isPresent());
        }
        assertEquals(items, result.orElseThrow());
        assertEquals(7, a.appliedRevision());
    }

    @Test
    void assemblerDropsOlderAndRestartsOnNewer() {
        QueueAssembler a = new QueueAssembler();
        List<QueueItem> v5 = items(2, 5);
        assertTrue(a.accept(new S2CPacket.QueueState(SCREEN, 5, 2, 0, v5)).isPresent());
        // older revision: ignored
        assertTrue(a.accept(new S2CPacket.QueueState(SCREEN, 4, 1, 0, items(1, 5))).isEmpty());
        assertEquals(v5, a.queue());
        // partial revision 6, then revision 7 arrives complete
        List<QueueItem> v6 = items(4, 5);
        assertTrue(a.accept(split(6, v6, 2).get(0)).isEmpty());
        List<QueueItem> v7 = items(3, 5);
        assertEquals(v7, a.accept(new S2CPacket.QueueState(SCREEN, 7, 3, 0, v7)).orElseThrow());
        // late rest of revision 6: ignored
        assertTrue(a.accept(split(6, v6, 2).get(1)).isEmpty());
        assertEquals(v7, a.queue());
    }

    @Test
    void emptyQueueCompletesImmediately() {
        QueueAssembler a = new QueueAssembler();
        assertEquals(List.of(), a.accept(new S2CPacket.QueueState(SCREEN, 1, 0, 0, List.of())).orElseThrow());
    }
}
