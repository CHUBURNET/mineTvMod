package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.VideoFrame;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolverService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Quality switches in quick succession: switch candidates (DASH, separate video and audio inputs) are closed at
 * every stage of their start (opening, probing, seeking, decoding) while the current player keeps running. A
 * native use-after-free here kills the JVM, so the test passing at all is the check. Needs the internet
 * ({@code -Dminetv.test.network=true}).
 */
class SwitchStressNetworkTest {

    @BeforeAll
    static void load() throws Exception {
        NetworkMediaTest.load();
    }

    @Test
    void candidatesClosedWhileStarting() throws Exception {
        ResolvedMedia m = ResolverService.resolveNow(
                YoutubeNetworkTest.url("dub", "https://www.youtube.com/watch?v=0e3GPea1Tyg"));
        List<PlaybackPlan> plans = new ArrayList<>();
        for (String q : System.getProperty("minetv.test.switchQualities", "1080p,720p,480p,360p,240p,144p").split(",")) {
            PlaybackPlan p = PlaybackPlan.choose(m, q, "default", 1080);
            assertNotNull(p);
            plans.add(p);
        }
        int rounds = Integer.getInteger("minetv.test.switchRounds", 40);
        Random rnd = new Random(Long.getLong("minetv.test.switchSeed", 1));
        long startUs = 50_000_000;
        MediaPlayer main = new MediaPlayer(NetworkMediaTest.ff, NetworkMediaTest.sourceOf(plans.get(Math.min(2, plans.size() - 1))),
                MediaPlayer.Options.defaults(startUs, true, 1.0), new AvProbe().factory());
        long t0 = System.nanoTime();
        try {
            for (int i = 0; i < rounds; i++) {
                PlaybackPlan plan = plans.get(i % plans.size());
                long target = startUs + (System.nanoTime() - t0) / 1000;
                MediaPlayer cand = new MediaPlayer(NetworkMediaTest.ff, NetworkMediaTest.sourceOf(plan),
                        MediaPlayer.Options.defaults(target, true, 1.0), new AvProbe().factory());
                cand.setGain(0f);
                long lifeMs = rnd.nextInt(1500);
                long end = System.nanoTime() + lifeMs * 1_000_000;
                while (System.nanoTime() < end) {
                    long now = System.nanoTime();
                    for (MediaPlayer p : new MediaPlayer[] {main, cand}) {
                        VideoFrame f = p.pollFrame(now);
                        if (f != null) {
                            p.releaseFrame(f);
                        }
                    }
                    Thread.sleep(16);
                }
                System.out.printf("[stress] round %d: %s closed after %d ms in state %s%n", i,
                        plan.variant() == null ? "audio" : plan.variant().label(), lifeMs, cand.state());
                cand.close();
            }
            assertNotEquals(MediaPlayer.State.FAILED, main.state(), () -> "main player failed: " + main.error());
        } finally {
            main.close();
        }
        Thread.sleep(2000); // let the closed players' threads free their native resources
    }
}
