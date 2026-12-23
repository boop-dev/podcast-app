package dev.boop.podcastapp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The plain logic of HomeAds. Run with: ./gradlew :app:testDebugUnitTest (from frontend/android). */
public class HomeAdsTest {
    private static List<long[]> list(long... edges) {
        long[][] out = new long[edges.length / 2][];
        for (int i = 0; i < out.length; i++) out[i] = new long[]{edges[2 * i], edges[2 * i + 1]};
        return Arrays.asList(out);
    }

    @Test
    public void openingIsKnownOnceTheFirstMinuteIsCheckedOrAnAdIsFoundThere() {
        assertFalse(HomeAds.openingKnown("working", 0, Collections.emptyList()));
        assertFalse(HomeAds.openingKnown("working", 27, list(300_000, 330_000)));
        assertTrue(HomeAds.openingKnown("working", 27, list(0, 40_100)));
        assertTrue(HomeAds.openingKnown("working", 60, Collections.emptyList()));
        assertTrue(HomeAds.openingKnown("done", 10, Collections.emptyList()));
        assertTrue(HomeAds.openingKnown("failed", 0, Collections.emptyList()));
    }

    @Test
    public void anUndoneSkipStaysUndoneWhenItsEdgesMove() {
        List<long[]> kept = list(0, 40_100);
        List<long[]> left = HomeAds.without(list(0, 42_200, 2_251_000, 2_295_300), kept);
        assertEquals(1, left.size());
        assertEquals(2_251_000, left.get(0)[0]);
    }

    @Test
    public void aSkipThatOnlyTouchesAKeptPartIsStillSkipped() {
        assertEquals(1, HomeAds.without(list(40_100, 72_300), list(0, 40_100)).size());
    }

    @Test
    public void otherFormatsAreRecognisedByTheirAddress() {
        assertTrue(HomeAds.maybeMp3("https://host/audio/default.mp3?aid=rss_feed"));
        assertTrue(HomeAds.maybeMp3("https://host/play/12345"));
        assertFalse(HomeAds.maybeMp3("https://host/episode.M4A?x=1"));
        assertTrue(HomeAds.maybeMp3("https://host/a.mp3?next=b.m4a"));
    }
}
