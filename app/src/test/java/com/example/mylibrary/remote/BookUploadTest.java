package com.example.mylibrary.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Looper;

import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.model.Book;
import com.example.mylibrary.testutil.TestFixtures;
import com.example.mylibrary.util.SyncStatus;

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
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Step 3: {@link BookUpload} drives {@link LibraryClient#upload} and
 * {@link Catalog#attachUploadedEdition}. The upload seam replaces the socket.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class BookUploadTest {

    private static final long WAIT_MS = 30000;
    private static final String REMOTE_ID =
            "11111111-1111-4111-8111-111111111111";
    private static final String GENRE = "\u0444\u044d\u043d\u0442\u0435\u0437\u0438";
    private static final String TITLE = "Catalog title";
    private static final long LAST_READ = 1730000000000L;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Context context;
    private BookDatabase db;
    private Catalog catalog;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("library.db");
        db = new BookDatabase(context);
        catalog = new Catalog(context, db);
        LibraryClient.uploadSource = null;
        BookUpload.resetForTest();
    }

    @After
    public void tearDown() {
        LibraryClient.uploadSource = null;
        BookUpload.resetForTest();
        if (db != null) db.close();
    }

    @Test
    public void localEpubWithoutRemoteIdPostsWorksAndLandsSavedWithPresentStatus()
            throws Exception {
        long workId = insertLocalEpub("fresh.epub");
        long lastRead = lastReadOf(workId);
        final AtomicReference<String> seenPath = new AtomicReference<String>();
        final AtomicReference<String> seenName = new AtomicReference<String>();
        final AtomicReference<String[][]> seenParts = new AtomicReference<String[][]>();
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                seenPath.set(path);
                seenName.set(fileName);
                seenParts.set(textParts);
                String body = work(REMOTE_ID, 17L, false, TITLE, null, "", null,
                        edition("EPUB", "e9.epub", 10, null));
                return new LibraryClient.IndexFetch(201, body);
            }
        };

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.SAVED, recorder.outcome);
        assertEquals("/works", seenPath.get());
        assertTrue(seenName.get().endsWith(".epub"));
        assertTextPartValue(seenParts.get(), "title", 0, TITLE);
        assertTextPartValue(seenParts.get(), "genres", 0, GENRE);
        assertGenrePartBeforeSecondTitleOrNothing(seenParts.get());
        assertEquals(REMOTE_ID, remoteIdOf(workId));
        assertEquals("e9.epub", remoteKeyOf(workId, "EPUB"));
        assertEquals(SyncStatus.PRESENT, SyncStatus.resolve(
                remoteKeyOf(workId, "EPUB"), remoteIdOf(workId), false));
        assertFalse(catalog.hasSeenRemoteIndex());
        assertEquals(lastRead, lastReadOf(workId));
    }

    @Test
    public void uploadIOExceptionYieldsFailedWithoutTouchingRemoteFields() throws Exception {
        long workId = insertLocalEpub("drop.epub");
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) throws IOException {
                throw new IOException("reset");
            }
        };

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.FAILED, recorder.outcome);
        assertEquals(1, workCount());
        assertNull(remoteIdOf(workId));
        assertNull(remoteKeyOf(workId, "EPUB"));
    }

    @Test
    public void upload409YieldsFailedAndLeavesRowUnchanged() throws Exception {
        long workId = insertLocalEpub("conflict.epub");
        final String titleBefore = db.getById(workId).title;
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                return new LibraryClient.IndexFetch(409, "{\"error\":\"format_exists\"}");
            }
        };

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.FAILED, recorder.outcome);
        assertNull(remoteIdOf(workId));
        assertNull(remoteKeyOf(workId, "EPUB"));
        assertEquals(titleBefore, db.getById(workId).title);
    }

    @Test
    public void responsePdfForEpubRowYieldsFailedWithoutKey() throws Exception {
        long workId = insertLocalEpub("mismatch.epub");
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                String body = work(REMOTE_ID, 1L, false, TITLE, null, "", null,
                        edition("PDF", "e9.pdf", 1, null));
                return new LibraryClient.IndexFetch(201, body);
            }
        };

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.FAILED, recorder.outcome);
        assertNull(remoteKeyOf(workId, "EPUB"));
    }

    @Test
    public void nonEmptyRemoteKeyYieldsAlreadyWithoutCallingSeam() throws Exception {
        long workId = insertLocalEpub("already.epub");
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE files SET remote_key='e9.epub' WHERE work_id=" + workId
                + " AND format='EPUB'");
        final AtomicInteger calls = new AtomicInteger();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                calls.incrementAndGet();
                return new LibraryClient.IndexFetch(201, "{}");
            }
        };
        final OutcomeRecorder recorder = new OutcomeRecorder();

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.ALREADY, recorder.outcome);
        assertEquals(0, calls.get());
    }

    @Test
    public void missingPathYieldsMissingWithoutCallingSeam() throws Exception {
        long workId = insertLocalEpub("gone.epub");
        Book row = menuRow(workId);
        row.path = "/no/such/file.epub";
        final AtomicInteger calls = new AtomicInteger();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                calls.incrementAndGet();
                return new LibraryClient.IndexFetch(201, "{}");
            }
        };
        final OutcomeRecorder recorder = new OutcomeRecorder();

        BookUpload.start(catalog, db, row, recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.MISSING, recorder.outcome);
        assertEquals(0, calls.get());
    }

    @Test
    public void formatMismatchYieldsMissingWithoutCallingSeam() throws Exception {
        File file = folder.newFile("note.txt");
        TestFixtures.writeBytes(file, new byte[] { 't' });
        Book b = new Book();
        b.path = file.getAbsolutePath();
        b.format = "EPUB";
        b.title = TITLE;
        b.genres = new ArrayList<String>();
        long workId = db.upsert(b);
        final AtomicInteger calls = new AtomicInteger();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                calls.incrementAndGet();
                return new LibraryClient.IndexFetch(201, "{}");
            }
        };
        final OutcomeRecorder recorder = new OutcomeRecorder();

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.MISSING, recorder.outcome);
        assertEquals(0, calls.get());
    }

    @Test
    public void existingRemoteIdPostsEditionPathAndSavesKey() throws Exception {
        long workId = insertLocalEpub("edition.epub");
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE works SET remote_id='" + REMOTE_ID + "' WHERE _id=" + workId);
        final AtomicReference<String> seenPath = new AtomicReference<String>();
        final AtomicReference<String[][]> seenParts = new AtomicReference<String[][]>();
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                seenPath.set(path);
                seenParts.set(textParts);
                String body = work(REMOTE_ID, 4L, false, TITLE, null, "", null,
                        edition("EPUB", "e9.epub", 12, null));
                return new LibraryClient.IndexFetch(201, body);
            }
        };

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.SAVED, recorder.outcome);
        assertEquals("/works/" + REMOTE_ID + "/editions", seenPath.get());
        assertNull(seenParts.get());
        assertEquals("e9.epub", remoteKeyOf(workId, "EPUB"));
    }

    @Test
    public void secondStartWhileUploadRunsYieldsBusyWithOneSeamCall() throws Exception {
        long workId = insertLocalEpub("busy.epub");
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final String body = work(REMOTE_ID, 5L, false, TITLE, null, "", null,
                edition("EPUB", "e9.epub", 1, null));
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) throws IOException {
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
                return new LibraryClient.IndexFetch(201, body);
            }
        };
        final OutcomeRecorder first = new OutcomeRecorder();
        final OutcomeRecorder second = new OutcomeRecorder();

        BookUpload.start(catalog, db, menuRow(workId), first);
        assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS));
        BookUpload.start(catalog, db, menuRow(workId), second);
        assertEquals(BookUpload.BUSY, second.outcome);
        assertEquals(1, calls.get());
        release.countDown();
        awaitRecorder(first);
    }

    @Test
    public void nonAsciiFileNameSendsBookEpubToTheSeam() throws Exception {
        String cyrillicName = "\u043a\u043d\u0438\u0433\u0430.epub";
        long workId = insertLocalEpub(cyrillicName);
        final AtomicReference<String> seenName = new AtomicReference<String>();
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                seenName.set(fileName);
                String body = work(REMOTE_ID, 6L, false, TITLE, null, "", null,
                        edition("EPUB", "e9.epub", 1, null));
                return new LibraryClient.IndexFetch(201, body);
            }
        };

        BookUpload.start(catalog, db, menuRow(workId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.SAVED, recorder.outcome);
        assertEquals("book.epub", seenName.get());
    }

    @Test
    public void secondLocalBookStaysUnlinkedAfterFirstBookSaves() throws Exception {
        long firstId = insertLocalEpub("one.epub");
        long secondId = insertLocalEpub("two.epub");
        final OutcomeRecorder recorder = new OutcomeRecorder();
        LibraryClient.uploadSource = new LibraryClient.UploadSource() {
            @Override public LibraryClient.IndexFetch upload(String path, File file,
                    String fileName, String[][] textParts) {
                String body = work(REMOTE_ID, 7L, false, TITLE, null, "", null,
                        edition("EPUB", "e9.epub", 1, null));
                return new LibraryClient.IndexFetch(201, body);
            }
        };

        BookUpload.start(catalog, db, menuRow(firstId), recorder);
        awaitRecorder(recorder);

        assertEquals(BookUpload.SAVED, recorder.outcome);
        assertEquals(REMOTE_ID, remoteIdOf(firstId));
        assertEquals("e9.epub", remoteKeyOf(firstId, "EPUB"));
        assertEquals(2, workCount());
        assertNull(remoteIdOf(secondId));
        assertNull(remoteKeyOf(secondId, "EPUB"));
    }

    private long insertLocalEpub(String fileName) throws Exception {
        File file = folder.newFile(fileName);
        TestFixtures.writeBytes(file, new byte[] { 1, 2, 3 });
        Book b = new Book();
        b.path = file.getAbsolutePath();
        b.format = "EPUB";
        b.title = TITLE;
        b.genres = new ArrayList<String>();
        b.genres.add(GENRE);
        long id = db.upsert(b);
        setLastRead(id, LAST_READ);
        return id;
    }

    private Book menuRow(long workId) {
        Book stored = db.getById(workId);
        Book row = new Book();
        row.id = workId;
        row.path = stored.path;
        row.format = stored.format;
        return row;
    }

    private void setLastRead(long id, long ts) {
        db.getWritableDatabase().execSQL(
                "UPDATE works SET last_read = " + ts + " WHERE _id = " + id);
    }

    private long lastReadOf(long id) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT last_read FROM works WHERE _id=?", new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            return c.getLong(0);
        } finally {
            c.close();
        }
    }

    private String remoteIdOf(long workId) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT remote_id FROM works WHERE _id=?",
                new String[]{String.valueOf(workId)});
        try {
            assertTrue(c.moveToFirst());
            if (c.isNull(0)) return null;
            return c.getString(0);
        } finally {
            c.close();
        }
    }

    private String remoteKeyOf(long workId, String format) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT remote_key FROM files WHERE work_id=? AND format=?",
                new String[]{String.valueOf(workId), format});
        try {
            assertTrue(c.moveToFirst());
            if (c.isNull(0)) return null;
            return c.getString(0);
        } finally {
            c.close();
        }
    }

    private int workCount() {
        Cursor c = db.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM works", null);
        try {
            assertTrue(c.moveToFirst());
            return c.getInt(0);
        } finally {
            c.close();
        }
    }

    private static void assertTextPartValue(String[][] parts, String name, int index,
                                            String expected) {
        assertNotNull(parts);
        int seen = 0;
        for (int i = 0; i < parts.length; i++) {
            if (name.equals(parts[i][0])) {
                if (seen == index) {
                    assertEquals(expected, parts[i][1]);
                    return;
                }
                seen++;
            }
        }
        assertTrue("missing text part " + name, false);
    }

    private static void assertGenrePartBeforeSecondTitleOrNothing(String[][] parts) {
        int title = -1;
        int genre = -1;
        for (int i = 0; i < parts.length; i++) {
            if ("title".equals(parts[i][0])) title = i;
            if ("genres".equals(parts[i][0]) && genre < 0) genre = i;
        }
        assertTrue(genre >= 0);
        if (title >= 0) {
            assertTrue("genre follows title in part order", genre > title);
        }
    }

    private void awaitRecorder(final OutcomeRecorder recorder) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        ShadowLooper looper = shadowOf(Looper.getMainLooper());
        while (System.currentTimeMillis() < deadline && !recorder.done) {
            looper.idle();
            Thread.sleep(10);
        }
        looper.idle();
        assertTrue("upload did not finish", recorder.done);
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
        sb.append('}');
        return sb.toString();
    }

    private static String jsonString(String value) {
        if (value == null) return "null";
        return "\"" + value + "\"";
    }

    private static final class OutcomeRecorder implements BookUpload.Listener {
        volatile int outcome = -1;
        volatile boolean done;

        @Override public void onResult(int result) {
            outcome = result;
            done = true;
        }
    }
}