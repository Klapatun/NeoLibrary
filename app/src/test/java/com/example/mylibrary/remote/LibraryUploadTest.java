package com.example.mylibrary.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.testutil.TestFixtures;

import org.json.JSONException;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Step 1: {@code POST /works} and {@code POST …/editions} through
 * {@link LibraryClient}, single-work {@link IndexParser#parseWork}, and
 * multipart encoding. No socket: {@link LibraryClient#uploadSource} replaces
 * the HTTP call.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class LibraryUploadTest {

    private static final String ID =
            "11111111-1111-4111-8111-111111111111";
    /** "Фэнтези" / "фэнтези" — escapes so the source file's encoding cannot change the test. */
    private static final String GENRE_RAW = "\u0424\u044d\u043d\u0442\u0435\u0437\u0438";
    private static final String GENRE = "\u0444\u044d\u043d\u0442\u0435\u0437\u0438";
    private static final String GENRE_TWO = "sci-fi";
    private static final String TITLE = "\u041d\u0430\u0437\u0432\u0430\u043d\u0438\u0435";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Before
    public void setUp() {
        LibraryClient.uploadSource = null;
    }

    @After
    public void tearDown() {
        LibraryClient.uploadSource = null;
    }

    @Test
    public void worksEndpointUsesDebugHostAndPort() throws Exception {
        URL url = LibraryClient.endpoint("/works");
        assertEquals("http", url.getProtocol());
        assertEquals("10.0.2.2", url.getHost());
        assertEquals(8080, url.getPort());
        assertEquals("/works", url.getPath());
    }

    @Test
    public void editionsEndpointUsesThreeSegmentsOnTheSameHost() throws Exception {
        String path = "/works/" + ID + "/editions";
        URL url = LibraryClient.endpoint(path);
        assertEquals("http", url.getProtocol());
        assertEquals("10.0.2.2", url.getHost());
        assertEquals(8080, url.getPort());
        assertEquals(path, url.getPath());
    }

    @Test
    public void v1WorksAndBadEditionPathsAreRefusedBeforeConnection() throws Exception {
        String[] bad = new String[] {
                "/v1/works",
                "/works/nested/extra/editions",
                "/works/../editions",
                "/works/a.b/editions"
        };
        for (int i = 0; i < bad.length; i++) {
            try {
                LibraryClient.endpoint(bad[i]);
                fail("refused before any connection: " + bad[i]);
            } catch (IOException expected) {
                // refused before any connection
            }
        }
    }

    @Test
    public void parseWorkKeepsRemoteIdRevisionFormatAndKeyWithGenre() throws Exception {
        String body = work(ID, 17, false, TITLE, null, GENRE_RAW, null,
                edition("EPUB", "e9.epub", 12345, null));
        BookDatabase.RemoteWork parsed = IndexParser.parseWork(body);
        assertEquals(ID, parsed.remoteId);
        assertEquals(17L, parsed.revision);
        assertEquals(1, parsed.genres.size());
        assertEquals(GENRE_RAW, parsed.genres.get(0));
        assertEquals(1, parsed.editions.size());
        assertEquals("EPUB", parsed.editions.get(0).format);
        assertEquals("e9.epub", parsed.editions.get(0).remoteKey);
    }

    @Test
    public void parseWorkThrowsWithoutRemoteId() throws Exception {
        String body = work(null, 1, false, TITLE, null, "", null,
                edition("EPUB", "e9.epub", 1, null));
        try {
            IndexParser.parseWork(body);
            fail("remote_id is required");
        } catch (JSONException expected) {
            // required field
        }
    }

    @Test
    public void parseWorkThrowsWithoutEditions() throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"remote_id\":\"").append(ID).append("\"");
        sb.append(",\"revision\":1,\"deleted\":false");
        sb.append(",\"title\":null,\"author\":null,\"publisher\":null");
        sb.append(",\"description\":null,\"series\":null");
        sb.append(",\"genres\":[],\"last_read\":null}");
        try {
            IndexParser.parseWork(sb.toString());
            fail("editions is required");
        } catch (JSONException expected) {
            // required field
        }
    }

    @Test
    public void writeMultipartIncludesFilePartAndTwoGenresInOrder() throws Exception {
        File payload = folder.newFile("note.fb2.zip");
        TestFixtures.writeBytes(payload, new byte[] { 'z', 'i', 'p' });
        File outFile = folder.newFile("multipart.out");
        String boundary = "----NeoLibraryTestBoundary";
        String[][] parts = new String[][] {
                {"genres", GENRE},
                {"genres", GENRE_TWO}
        };
        FileOutputStream out = new FileOutputStream(outFile);
        try {
            LibraryClient.writeMultipart(out, boundary, "note.fb2.zip", payload, parts);
        } finally {
            out.close();
        }
        byte[] bytes = readAllBytes(outFile);
        String text = new String(bytes, "UTF-8");
        assertTrueContains(text, "name=\"file\"");
        assertTrueContains(text, "filename=\"note.fb2.zip\"");
        int first = text.indexOf("name=\"genres\"");
        assertTrue("first genre part", first >= 0);
        int second = text.indexOf("name=\"genres\"", first + 1);
        assertTrue("second genre part", second > first);
        int genreOne = text.indexOf(GENRE);
        int genreTwo = text.indexOf(GENRE_TWO);
        assertTrue(genreOne >= 0 && genreTwo > genreOne);
        int thirdGenre = text.indexOf("name=\"genres\"", second + 1);
        assertEquals("only two genre parts", -1, thirdGenre);
    }

    @Test
    public void uploadReturnsKeyOn201FromTheSeam() throws Exception {
        final String body = work(ID, 18, false, TITLE, null, "", null,
                edition("EPUB", "e9.epub", 10, null));
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                assertEquals("/works", path);
                return new LibraryClient.IndexFetch(201, body);
            }
        };
        File file = folder.newFile("note.epub");
        TestFixtures.writeBytes(file, new byte[] { 1, 2, 3 });
        BookDatabase.RemoteWork result = LibraryClient.upload(
                "/works", file, "note.epub", null);
        assertNotNull(result);
        assertEquals(ID, result.remoteId);
        assertEquals(1, result.editions.size());
        assertEquals("e9.epub", result.editions.get(0).remoteKey);
    }

    @Test
    public void uploadReturnsNullOn409AndCallsTheSeamOnce() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) throws IOException {
                calls.incrementAndGet();
                return new LibraryClient.IndexFetch(409, "{\"error\":\"format_exists\"}");
            }
        };
        File file = folder.newFile("dup.epub");
        TestFixtures.writeBytes(file, new byte[] { 9 });
        BookDatabase.RemoteWork result = LibraryClient.upload(
                "/works", file, "dup.epub", null);
        assertNull(result);
        assertEquals(1, calls.get());
    }

    @Test
    public void uploadPropagatesIOExceptionFromTheSeam() throws Exception {
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) throws IOException {
                throw new IOException("reset");
            }
        };
        File file = folder.newFile("drop.epub");
        TestFixtures.writeBytes(file, new byte[] { 0 });
        try {
            LibraryClient.upload("/works", file, "drop.epub", null);
            fail("IOException from the seam should propagate");
        } catch (IOException expected) {
            assertEquals("reset", expected.getMessage());
        }
    }

    @Test
    public void uploadWithoutSeamThrowsUnderRobolectric() throws Exception {
        LibraryClient.uploadSource = null;
        File file = folder.newFile("noseam.epub");
        TestFixtures.writeBytes(file, new byte[] { 7 });
        try {
            LibraryClient.upload("/works", file, "noseam.epub", null);
            fail("Robolectric without a seam must not open a socket");
        } catch (IOException expected) {
            // refused before any connection
        }
    }

    private static String work(String id, long revision, boolean deleted, String title,
                               String author, String genre, Long lastRead, String editions) {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        if (id != null) {
            sb.append("\"remote_id\":\"").append(id).append("\"");
        } else {
            sb.append("\"remote_id\":null");
        }
        sb.append(",\"revision\":").append(revision);
        sb.append(",\"deleted\":").append(deleted ? "true" : "false");
        sb.append(",\"title\":").append(jsonString(title));
        sb.append(",\"author\":").append(jsonString(author));
        sb.append(",\"publisher\":null,\"description\":null,\"series\":null");
        sb.append(",\"genres\":[");
        if (genre != null && genre.length() > 0) sb.append(jsonString(genre));
        sb.append("]");
        sb.append(",\"last_read\":");
        if (lastRead == null) sb.append("null");
        else sb.append(lastRead.longValue());
        sb.append(",\"editions\":[").append(editions).append("]}");
        return sb.toString();
    }

    private static String edition(String format, String remoteKey, Integer size, String hash) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"format\":\"").append(format).append("\"");
        if (remoteKey != null) sb.append(",\"remote_key\":\"").append(remoteKey).append("\"");
        if (size != null) sb.append(",\"size_bytes\":").append(size.intValue());
        if (hash != null) sb.append(",\"content_hash\":\"").append(hash).append("\"");
        sb.append('}');
        return sb.toString();
    }

    private static String jsonString(String value) {
        if (value == null) return "null";
        return "\"" + value + "\"";
    }

    private static void assertTrueContains(String haystack, String needle) {
        if (haystack.indexOf(needle) < 0) {
            fail("expected to find \"" + needle + "\" in multipart body");
        }
    }

    private static byte[] readAllBytes(File file) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) >= 0) {
                if (n > 0) buf.write(chunk, 0, n);
            }
            return buf.toByteArray();
        } finally {
            in.close();
        }
    }
}