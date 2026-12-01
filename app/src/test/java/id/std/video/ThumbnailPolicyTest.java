package id.std.video;

import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class ThumbnailPolicyTest {
    @Test public void blackAndTinyBrightLogoAreNotGoodCovers() {
        int[] colors = new int[64];
        assertEquals(0, ThumbnailPolicy.score(colors));
        Arrays.fill(colors, 0, 3, 0xffffffff);
        assertTrue(ThumbnailPolicy.score(colors) < ThumbnailPolicy.BRIGHT);
    }

    @Test public void realSceneWithLetterboxingIsAccepted() {
        int[] colors = new int[64];
        Arrays.fill(colors, 8, 56, 0xff4575af);
        assertTrue(ThumbnailPolicy.score(colors) >= ThumbnailPolicy.BRIGHT);
    }

    @Test public void samplingAvoidsFirstFrameForKnownVideos() {
        assertArrayEquals(new long[]{90000, 250000, 400000}, ThumbnailPolicy.positions(500));
        assertArrayEquals(new long[]{-1, 0}, ThumbnailPolicy.positions(Long.MAX_VALUE));
    }

    @Test public void mediaUpdatesInvalidateThumbnailButIdenticalQueryReusesKey() {
        String baseline = ThumbnailPolicy.cacheKey("content://media/video/3", 10, 20, 30, 100, "clip.avi", "Movies");
        assertEquals(64, baseline.length());
        assertEquals(baseline, ThumbnailPolicy.cacheKey("content://media/video/3", 10, 20, 30, 100, "clip.avi", "Movies"));
        assertNotEquals(baseline, ThumbnailPolicy.cacheKey("content://media/video/3", 10, 20, 31, 100, "clip.avi", "Movies"));
        assertNotEquals(baseline, ThumbnailPolicy.cacheKey("content://media/video/3", 10, 21, 30, 100, "clip.avi", "Movies"));
        assertNotEquals(baseline, ThumbnailPolicy.cacheKey("content://media/video/3", 10, 20, 30, 100, "clip.avi", "Camera"));
    }
}
