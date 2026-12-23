package dev.boop.podcastapp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The ad times kept next to a download: used for exactly the file they were made for, and for no other. */
public class HomeDownloadTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private File audio;

    @Before
    public void setUp() throws IOException {
        audio = new File(folder.getRoot(), "ep_0123abcd.mp3");
    }

    private static void write(File f, int bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[bytes]);
        }
    }

    @Test
    public void marksComeBackAsTheyWereSaved() throws IOException {
        HomeDownload.writeMarks(audio, 5000, Arrays.asList(new long[]{0, 43_100}, new long[]{307_600, 337_600}));
        write(audio, 5000);
        List<long[]> r = HomeDownload.readMarks(audio);
        assertEquals(2, r.size());
        assertArrayEquals(new long[]{0, 43_100}, r.get(0));
        assertArrayEquals(new long[]{307_600, 337_600}, r.get(1));
    }

    @Test
    public void anotherFileUnderTheSameNameDoesNotGetThem() throws IOException {
        HomeDownload.writeMarks(audio, 5000, Collections.singletonList(new long[]{0, 43_100}));
        assertTrue(HomeDownload.readMarks(audio).isEmpty()); // no audio at all
        write(audio, 5001);
        assertTrue(HomeDownload.readMarks(audio).isEmpty());
    }

    @Test
    public void withoutMarksOrWithBrokenOnesEverythingPlays() throws IOException {
        write(audio, 10);
        assertTrue(HomeDownload.readMarks(audio).isEmpty());
        HomeDownload.writeMarks(audio, 10, Collections.emptyList());
        assertTrue(HomeDownload.readMarks(audio).isEmpty());
        try (FileOutputStream out = new FileOutputStream(HomeDownload.marksFile(audio))) {
            out.write("bytes 10\n0 43100\n3076".getBytes()); // cut off while writing
        }
        assertTrue(HomeDownload.readMarks(audio).isEmpty());
    }
}
