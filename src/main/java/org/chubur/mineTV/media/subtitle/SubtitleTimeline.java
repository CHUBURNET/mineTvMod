package org.chubur.mineTV.media.subtitle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The cues of the selected subtitle track, filled by a loader or demux thread and read by the render thread.
 * Duplicates (the same cue repeated in overlapping HLS segments) are kept once.
 */
public final class SubtitleTimeline {

    /** At most this many lines are shown at once (the newest cues win). */
    public static final int MAX_LINES = 3;

    private final List<SubtitleCue> cues = new ArrayList<>();
    private boolean sorted = true;

    public synchronized void add(SubtitleCue cue) {
        if (cue.endUs() <= cue.startUs() || cue.text().isBlank()) {
            return;
        }
        for (int i = cues.size() - 1; i >= 0 && i >= cues.size() - 16; i--) {
            SubtitleCue c = cues.get(i);
            if (c.startUs() == cue.startUs() && c.text().equals(cue.text())) {
                return;
            }
        }
        if (!cues.isEmpty() && cues.getLast().startUs() > cue.startUs()) {
            sorted = false;
        }
        cues.add(cue);
    }

    public synchronized void clear() {
        cues.clear();
        sorted = true;
    }

    public synchronized int size() {
        return cues.size();
    }

    /** @return the text lines active at {@code mediaUs}, top to bottom (empty when none) */
    public synchronized List<String> linesAt(long mediaUs) {
        if (!sorted) {
            cues.sort(Comparator.comparingLong(SubtitleCue::startUs));
            sorted = true;
        }
        // first cue starting after mediaUs
        int lo = 0;
        int hi = cues.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cues.get(mid).startUs() <= mediaUs) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        List<String> out = new ArrayList<>();
        // cues are short; look back a bounded number of entries for ones still running
        for (int i = lo - 1; i >= 0 && i >= lo - 64; i--) {
            SubtitleCue c = cues.get(i);
            if (c.endUs() > mediaUs) {
                String[] lines = c.text().split("\n");
                for (int k = lines.length - 1; k >= 0; k--) {
                    if (!lines[k].isBlank() && !out.contains(lines[k])) {
                        out.addFirst(lines[k]);
                    }
                }
            }
        }
        while (out.size() > MAX_LINES) {
            out.removeFirst();
        }
        return out;
    }
}
