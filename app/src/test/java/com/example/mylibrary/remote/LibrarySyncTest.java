package com.example.mylibrary.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.database.Cursor;
import android.os.Looper;

import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.model.Book;
import com.example.mylibrary.testutil.TestFixtures;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Index receive without a socket: the body is substituted, and a dropped or
 * non-2xx response does not touch the catalog. Works match on {@code remote_id}
 * only, editions on {@code (work_id, format)}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class LibrarySyncTest {

    private static final long WAIT_MS = 30000;
    private static final String ID =
            "11111111-1111-4111-8111-111111111111";
    private static final String HASH =
            "0123456789abcdef" + "0123456789abcdef"
                    + "0123456789abcdef" + "0123456789abcdef";
    /** "Фэнтези" / "фэнтези" — escapes so the source file's encoding cannot change the test. */
    private static final String GENRE_RAW = "\u0424\u044d\u043d\u0442\u0435\u0437\u0438";
    private static final String GENRE = "\u0444\u044d\u043d\u0442\u0435\u0437\u0438";
    private static final String TITLE = "\u041d\u0430\u0437\u0432\u0430\u043d\u0438\u0435";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Context context;
    private BookDatabase db;
    private Catalog catalog;
    private CountDownLatch release;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("library.db");
        db = new BookDatabase(context);
        catalog = new Catalog(context, db);
        LibraryClient.indexBodySource = null;
        EditionDownload.byteSource = null;
    }

    @After
    public void tearDown() throws Exception {
        if (release != null) release.countDown();
        long deadline = System.currentTimeMillis() + 5000;
        while (LibraryClient.syncInFlight() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        LibraryClient.indexBodySource = null;
        EditionDownload.byteSource = null;
        if (db != null) db.close();
    }

    @Test
    public void newRemoteIdLandsWithNullPathNormalizedGenresAndEmptyGenresClearTheList()
            throws Exception {
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 17, false, TITLE, null, GENRE_RAW, 1730000000000L,
                edition("EPUB", "e9.epub", 12345, HASH)))));

        assertEquals(1, db.all(null).size());
        Book book = db.all(null).get(0);
        assertEquals(TITLE, book.title);
        assertNull(book.author);
        assertNull(book.path);
        assertEquals("EPUB", book.format);
        assertEquals(1, book.genres.size());
        assertEquals(GENRE, book.genres.get(0));
        assertEquals(0, userEdited(book.id));
        assertEquals(Long.valueOf(1730000000000L), lastRead(book.id));
        assertFile(book.id, "EPUB", null, "absent", "e9.epub", 12345L, HASH);

        // user_edited stays 0, so the next payload replaces text and genres.
        // An earlier last_read does not replace the later local one.
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 18, false, TITLE, "Ann", "", 100L,
                edition("EPUB", "e9.epub", 12345, HASH)))));

        Book again = db.getById(book.id);
        assertEquals("Ann", again.author);
        assertEquals(0, again.genres.size());
        assertEquals(0, genreRows(book.id));
        assertEquals(Long.valueOf(1730000000000L), lastRead(book.id));
        assertEquals(0, userEdited(book.id));
        assertNull(again.path);
    }

    @Test
    public void applyRemoteIndexNotifiesOnceForTheWholePayload() throws Exception {
        final AtomicInteger content = new AtomicInteger();
        final AtomicInteger recent = new AtomicInteger();
        android.database.ContentObserver contentObserver =
                new android.database.ContentObserver(
                        new android.os.Handler(Looper.getMainLooper())) {
                    @Override public void onChange(boolean selfChange, android.net.Uri uri) {
                        content.incrementAndGet();
                    }
                };
        android.database.ContentObserver recentObserver =
                new android.database.ContentObserver(
                        new android.os.Handler(Looper.getMainLooper())) {
                    @Override public void onChange(boolean selfChange, android.net.Uri uri) {
                        recent.incrementAndGet();
                    }
                };
        context.getContentResolver().registerContentObserver(
                com.example.mylibrary.db.BookProvider.CONTENT_URI, false, contentObserver);
        context.getContentResolver().registerContentObserver(
                com.example.mylibrary.db.BookProvider.RECENT_URI, false, recentObserver);
        try {
            catalog.applyRemoteIndex(IndexParser.parseIndex(index(
                    work("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 1, false, "A", null,
                            "", null, edition("EPUB", "a.epub", 1, null)),
                    work("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 2, false, "B", null,
                            "", null, edition("PDF", "b.pdf", 2, null)))));
            shadowOf(Looper.getMainLooper()).idle();
        } finally {
            context.getContentResolver().unregisterContentObserver(contentObserver);
            context.getContentResolver().unregisterContentObserver(recentObserver);
        }
        assertEquals(2, db.all(null).size());
        assertEquals("one announce for the whole payload", 1, content.get());
        assertEquals(1, recent.get());
    }

    @Test
    public void userEditedWorkKeepsTextAndGenresWhileANewEditionIsAdded() throws Exception {
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 3, false, "Server", "Sam", GENRE_RAW, 5000L,
                edition("EPUB", "e9.epub", 10, null)))));
        long workId = soleWorkId();
        File local = folder.newFile("mine.epub");
        TestFixtures.writeText(local, "mine\n");
        catalog.markEditionLocal(fileId(workId, "EPUB"), local.getAbsolutePath());
        Book book = db.getById(workId);
        book.title = "Mine";
        book.author = "Me";
        book.genres = new ArrayList<String>();
        book.genres.add("KeepMe");
        catalog.saveUserEdit(book);

        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 4, false, "Other", "Other author", "Sci-Fi", 1L,
                edition("EPUB", "e9.epub", 10, null)
                        + "," + edition("PDF", "e2.pdf", 20, null)))));

        Book after = db.getById(book.id);
        assertEquals("Mine", after.title);
        assertEquals("Me", after.author);
        assertEquals(1, userEdited(book.id));
        assertEquals(1, after.genres.size());
        assertEquals("keepme", after.genres.get(0));
        assertEquals(Long.valueOf(5000L), lastRead(book.id));
        assertEquals(1, workCount());
        assertEquals(2, fileCount(book.id));
        assertFile(book.id, "EPUB", local.getAbsolutePath(), "local", "e9.epub", 10L, null);
        assertFile(book.id, "PDF", null, "absent", "e2.pdf", 20L, null);
        assertTrue(local.isFile());
    }

    @Test
    public void secondFormatOfTheSameRemoteIdKeepsTheLocalPath() throws Exception {
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 5, false, TITLE, null, "", null,
                edition("EPUB", "e9.epub", 10, null)))));
        long workId = soleWorkId();
        long epubId = fileId(workId, "EPUB");
        File local = folder.newFile("on-disk.epub");
        TestFixtures.writeText(local, "bytes\n");
        catalog.markEditionLocal(epubId, local.getAbsolutePath());

        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 6, false, "Renamed", null, "", null,
                edition("EPUB", "e9.epub", 10, null)
                        + "," + edition("FB2", "e10.fb2", 11, null)))));

        assertEquals(1, workCount());
        assertEquals(2, fileCount(workId));
        assertFile(workId, "EPUB", local.getAbsolutePath(), "local", "e9.epub", 10L, null);
        assertFile(workId, "FB2", null, "absent", "e10.fb2", 11L, null);
        assertTrue(local.isFile());
        assertEquals("Renamed", db.getById(workId).title);
    }

    @Test
    public void deletedWorkLeavesTheCursorAndKeepsTheFile() throws Exception {
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 7, false, TITLE, null, GENRE_RAW, null,
                edition("EPUB", "e9.epub", 10, null)))));
        long workId = soleWorkId();
        File local = folder.newFile("keep.epub");
        TestFixtures.writeText(local, "stay\n");
        catalog.markEditionLocal(fileId(workId, "EPUB"), local.getAbsolutePath());

        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 8, true, "Gone", null, "", null,
                edition("EPUB", null, null, null)))));

        assertEquals(0, db.all(null).size());
        Cursor cursor = db.cursorAll((String[]) null);
        try {
            assertEquals(0, cursor.getCount());
        } finally {
            cursor.close();
        }
        assertEquals(1, deletedFlag(workId));
        assertEquals(1, genreRows(workId));
        assertEquals(GENRE, genreAt(workId, 0));
        assertFile(workId, "EPUB", local.getAbsolutePath(), "local", "e9.epub", 10L, null);
        assertTrue(local.isFile());
        assertEquals(TITLE, titleOf(workId));
    }

    @Test
    public void localBookWithTheSameTitleStaysASeparateWork() throws Exception {
        File local = folder.newFile("local.epub");
        TestFixtures.writeText(local, "mine\n");
        Book book = new Book();
        book.path = local.getAbsolutePath();
        book.format = "EPUB";
        book.title = TITLE;
        book.genres = new ArrayList<String>();
        long localId = db.upsertBasic(book);

        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 9, false, TITLE, null, "", null,
                edition("EPUB", "e9.epub", 10, null)))));

        assertEquals(2, workCount());
        assertEquals(2, db.all(null).size());
        assertNull(remoteIdOf(localId));
        long remote = otherWork(localId);
        assertEquals(ID, remoteIdOf(remote));
        assertEquals(TITLE, titleOf(localId));
        assertEquals(TITLE, titleOf(remote));
    }

    @Test
    public void removeMissingKeepsARowWhosePathIsNull() throws Exception {
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 2, false, TITLE, null, "", null,
                edition("EPUB", "e9.epub", 10, null)))));
        File root = folder.newFolder("scan-root");
        catalog.removeMissing(root.getAbsolutePath(), new HashSet<String>());
        assertEquals(1, db.all(null).size());
        assertNull(db.all(null).get(0).path);
    }

    @Test
    public void aSecondSyncWhileTheFirstIsRunningAddsNothing() throws Exception {
        release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final String first = index(work(
                "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 1, false, "First", null,
                "", null, edition("TXT", "a.txt", 1, null)));
        final String second = index(work(
                "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 2, false, "Second", null,
                "", null, edition("TXT", "b.txt", 1, null)));
        LibraryClient.indexBodySource = new LibraryClient.IndexBodySource() {
            @Override public LibraryClient.IndexFetch fetch(String path) throws IOException {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    if (!release.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
                        throw new IOException("timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
                return new LibraryClient.IndexFetch(200, calls.get() == 1 ? first : second);
            }
        };

        assertTrue(LibraryClient.receiveIndex(catalog));
        assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS));
        assertFalse(LibraryClient.receiveIndex(catalog));
        release.countDown();
        awaitSyncFinished();

        assertEquals(1, calls.get());
        assertEquals(1, workCount());
        assertEquals("First", db.all(null).get(0).title);
    }

    @Test
    public void aDroppedIndexDoesNotChangeTheCatalog() throws Exception {
        catalog.applyRemoteIndex(IndexParser.parseIndex(index(work(
                ID, 4, false, "Keep", null, GENRE_RAW, 9L,
                edition("EPUB", "e9.epub", 10, null)))));
        final AtomicInteger calls = new AtomicInteger();
        LibraryClient.indexBodySource = new LibraryClient.IndexBodySource() {
            @Override public LibraryClient.IndexFetch fetch(String path) throws IOException {
                calls.incrementAndGet();
                assertEquals("/index?since=4", path);
                throw new IOException("reset");
            }
        };
        assertTrue(LibraryClient.receiveIndex(catalog));
        awaitStatus(LibraryClient.STATUS_FAILED);

        assertEquals(1, calls.get());
        assertEquals(1, workCount());
        assertEquals("Keep", titleOf(soleWorkId()));
        assertEquals(GENRE, db.getById(soleWorkId()).genres.get(0));
        assertEquals(4L, revisionOf(soleWorkId()));
    }

    @Test
    public void aNon2xxIndexDoesNotChangeTheCatalog() throws Exception {
        File local = folder.newFile("stay.txt");
        TestFixtures.writeText(local, "stay\n");
        Book book = new Book();
        book.path = local.getAbsolutePath();
        book.format = "TXT";
        book.title = "Stay";
        book.genres = new ArrayList<String>();
        long id = db.upsertBasic(book);

        LibraryClient.indexBodySource = new LibraryClient.IndexBodySource() {
            @Override public LibraryClient.IndexFetch fetch(String path) {
                assertEquals("/index", path);
                return new LibraryClient.IndexFetch(401, "{\"error\":\"unauthorized\"}");
            }
        };
        assertTrue(LibraryClient.receiveIndex(catalog));
        awaitStatus(LibraryClient.STATUS_HTTP);
        assertEquals(401, LibraryClient.lastHttpCode());
        assertEquals(1, workCount());
        assertEquals("Stay", titleOf(id));
        assertNull(remoteIdOf(id));
    }

    @Test
    public void sinceIsOmittedUntilARemoteWorkExistsThenUsesItsRevision() throws Exception {
        final ArrayList<String> paths = new ArrayList<String>();
        LibraryClient.indexBodySource = new LibraryClient.IndexBodySource() {
            @Override public LibraryClient.IndexFetch fetch(String path) {
                paths.add(path);
                if (paths.size() == 1) {
                    return new LibraryClient.IndexFetch(200, index(work(
                            ID, 17, false, TITLE, null, "", null,
                            edition("EPUB", "e9.epub", 1, null))));
                }
                return new LibraryClient.IndexFetch(200, "{\"works\":[]}");
            }
        };
        final AtomicInteger bytes = new AtomicInteger();
        EditionDownload.byteSource = new EditionDownload.ByteSource() {
            @Override public byte[] read(String remoteKey) {
                bytes.incrementAndGet();
                return new byte[0];
            }
        };

        assertTrue(LibraryClient.receiveIndex(catalog));
        awaitSyncFinished();
        assertTrue(LibraryClient.receiveIndex(catalog));
        awaitSyncFinished();

        assertEquals(2, paths.size());
        assertEquals("/index", paths.get(0));
        assertEquals("/index?since=17", paths.get(1));
        assertEquals("the index receive does not download bytes", 0, bytes.get());
        assertEquals(1, workCount());
    }

    @Test
    public void livePathsAreIndexAndFilesAndV1IsRefused() throws Exception {
        URL index = LibraryClient.endpoint("/index");
        assertEquals("http", index.getProtocol());
        assertEquals("10.0.2.2", index.getHost());
        assertEquals(8080, index.getPort());
        assertEquals("/index", index.getPath());

        URL since = LibraryClient.endpoint("/index?since=17");
        assertEquals("/index", since.getPath());
        assertEquals("since=17", since.getQuery());
        assertEquals("10.0.2.2", since.getHost());

        URL file = LibraryClient.endpoint("/files/e10.fb2.zip");
        assertEquals("/files/e10.fb2.zip", file.getPath());
        assertEquals(8080, file.getPort());

        try {
            LibraryClient.endpoint("/v1/index");
            fail("the live server has no /v1 prefix");
        } catch (IOException expected) {
            // refused before any connection
        }
        try {
            LibraryClient.endpoint("/files/nested/e9.epub");
            fail("a remote key is one segment");
        } catch (IOException expected) {
            // refused before any connection
        }
    }

    @Test
    public void debugRewritesLoopbackFileHostAndKeepsPortAndQuery() throws Exception {
        URL rewritten = LibraryClient.rewriteFileHost(
                new URL("http://127.0.0.1:8080/dl?sig=secret-token"));
        assertEquals("10.0.2.2", rewritten.getHost());
        assertEquals(8080, rewritten.getPort());
        assertEquals("/dl", rewritten.getPath());
        assertEquals("sig=secret-token", rewritten.getQuery());

        URL localhost = LibraryClient.rewriteFileHost(new URL("http://localhost:9/x.epub?q=1"));
        assertEquals("10.0.2.2", localhost.getHost());
        assertEquals(9, localhost.getPort());
        assertEquals("q=1", localhost.getQuery());

        URL other = LibraryClient.rewriteFileHost(
                new URL("https://cdn.example/book.epub?sig=1"));
        assertEquals("cdn.example", other.getHost());
        assertEquals("https", other.getProtocol());
        assertEquals("sig=1", other.getQuery());
    }

    private void awaitStatus(int status) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        ShadowLooper looper = shadowOf(Looper.getMainLooper());
        while (System.currentTimeMillis() < deadline) {
            looper.idle();
            if (!LibraryClient.syncInFlight() && LibraryClient.lastStatus() == status) {
                return;
            }
            Thread.sleep(10);
        }
        looper.idle();
        assertEquals(status, LibraryClient.lastStatus());
        assertFalse(LibraryClient.syncInFlight());
    }

    private void awaitSyncFinished() throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        ShadowLooper looper = shadowOf(Looper.getMainLooper());
        while (System.currentTimeMillis() < deadline) {
            looper.idle();
            if (!LibraryClient.syncInFlight()
                    && LibraryClient.lastStatus() != LibraryClient.STATUS_CONNECTING) {
                return;
            }
            Thread.sleep(10);
        }
        fail("index receive did not finish, status=" + LibraryClient.lastStatus());
    }

    private static String index(String... works) {
        StringBuilder sb = new StringBuilder("{\"works\":[");
        for (int i = 0; i < works.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(works[i]);
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String work(String id, long revision, boolean deleted, String title,
                               String author, String genre, Long lastRead, String editions) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"remote_id\":\"").append(id).append("\"");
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
        sb.append("}");
        return sb.toString();
    }

    private static String jsonString(String value) {
        if (value == null) return "null";
        return "\"" + value + "\"";
    }

    private long soleWorkId() {
        Cursor c = db.getReadableDatabase().rawQuery("SELECT _id FROM works", null);
        try {
            assertTrue(c.moveToFirst());
            long id = c.getLong(0);
            assertFalse(c.moveToNext());
            return id;
        } finally {
            c.close();
        }
    }

    private int workCount() {
        return scalarInt("SELECT COUNT(*) FROM works");
    }

    private int fileCount(long workId) {
        return scalarInt("SELECT COUNT(*) FROM files WHERE work_id=" + workId);
    }

    private int genreRows(long workId) {
        return scalarInt("SELECT COUNT(*) FROM work_genres WHERE work_id=" + workId);
    }

    private int userEdited(long workId) {
        return scalarInt("SELECT user_edited FROM works WHERE _id=" + workId);
    }

    private int deletedFlag(long workId) {
        return scalarInt("SELECT deleted FROM works WHERE _id=" + workId);
    }

    private long revisionOf(long workId) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT revision FROM works WHERE _id=" + workId, null);
        try {
            assertTrue(c.moveToFirst());
            return c.getLong(0);
        } finally {
            c.close();
        }
    }

    private Long lastRead(long workId) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT last_read FROM works WHERE _id=" + workId, null);
        try {
            assertTrue(c.moveToFirst());
            if (c.isNull(0)) return null;
            return Long.valueOf(c.getLong(0));
        } finally {
            c.close();
        }
    }

    private String titleOf(long workId) {
        return scalarString("SELECT title FROM works WHERE _id=" + workId);
    }

    private String remoteIdOf(long workId) {
        return scalarString("SELECT remote_id FROM works WHERE _id=" + workId);
    }

    private String genreAt(long workId, int position) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT name FROM work_genres WHERE work_id=" + workId
                        + " AND position=" + position, null);
        try {
            assertTrue(c.moveToFirst());
            return c.getString(0);
        } finally {
            c.close();
        }
    }

    private long otherWork(long notThis) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT _id FROM works WHERE _id<>" + notThis, null);
        try {
            assertTrue(c.moveToFirst());
            return c.getLong(0);
        } finally {
            c.close();
        }
    }

    private long fileId(long workId, String format) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT _id FROM files WHERE work_id=" + workId
                        + " AND format='" + format + "'", null);
        try {
            assertTrue(c.moveToFirst());
            return c.getLong(0);
        } finally {
            c.close();
        }
    }

    private void assertFile(long workId, String format, String path, String availability,
                            String remoteKey, Long size, String hash) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT path, availability, remote_key, size_bytes, content_hash "
                        + "FROM files WHERE work_id=" + workId
                        + " AND format='" + format + "'", null);
        try {
            assertTrue("missing " + format, c.moveToFirst());
            if (path == null) assertTrue(c.isNull(0));
            else assertEquals(path, c.getString(0));
            assertEquals(availability, c.getString(1));
            if (remoteKey == null) assertTrue(c.isNull(2));
            else assertEquals(remoteKey, c.getString(2));
            if (size == null) assertTrue(c.isNull(3));
            else assertEquals(size.longValue(), c.getLong(3));
            if (hash == null) assertTrue(c.isNull(4));
            else assertEquals(hash, c.getString(4));
        } finally {
            c.close();
        }
    }

    private int scalarInt(String sql) {
        Cursor c = db.getReadableDatabase().rawQuery(sql, null);
        try {
            assertTrue(c.moveToFirst());
            return c.getInt(0);
        } finally {
            c.close();
        }
    }

    private String scalarString(String sql) {
        Cursor c = db.getReadableDatabase().rawQuery(sql, null);
        try {
            assertTrue(c.moveToFirst());
            if (c.isNull(0)) return null;
            return c.getString(0);
        } finally {
            c.close();
        }
    }
}
