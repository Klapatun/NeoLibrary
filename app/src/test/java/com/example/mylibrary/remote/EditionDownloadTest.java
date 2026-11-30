package com.example.mylibrary.remote;

import static org.junit.Assert.assertArrayEquals;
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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Edition bytes come from a substituted source. These tests do not open a socket.
 * A finished file is {@code availability=local}; a failure is {@code failed} and
 * leaves no {@code .tmp}. A second start while {@code downloading} does not run.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class EditionDownloadTest {

    private static final long WAIT_MS = 30000;
    private static final String KEY = "note.txt";
    private static final byte[] PAYLOAD = new byte[] {'h', 'e', 'l', 'l', 'o', '\n'};

    private Context context;
    private BookDatabase db;
    private Catalog catalog;
    private CountDownLatch release;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("library.db");
        db = new BookDatabase(context);
        catalog = new Catalog(context, db);
        EditionDownload.byteSource = null;
        catalog.applyRemoteIndex(IndexParser.parseIndex(
                "{\"works\":[{\"remote_id\":\"11111111-1111-4111-8111-111111111111\","
                        + "\"revision\":1,\"deleted\":false,\"title\":\"Note\","
                        + "\"author\":null,\"publisher\":null,\"description\":null,"
                        + "\"series\":null,\"genres\":[],\"last_read\":null,"
                        + "\"editions\":[{\"format\":\"TXT\",\"remote_key\":\"" + KEY
                        + "\",\"size_bytes\":6}]}]}"));
    }

    @After
    public void tearDown() throws Exception {
        if (release != null) release.countDown();
        awaitNoThread("edition-download");
        EditionDownload.byteSource = null;
        if (db != null) db.close();
    }

    @Test
    public void downloadWritesTheRemoteKeyAndMarksTheEditionLocal() throws Exception {
        EditionDownload.byteSource = new EditionDownload.ByteSource() {
            @Override public byte[] read(String remoteKey) {
                assertEquals(KEY, remoteKey);
                return PAYLOAD;
            }
        };
        assertTrue(EditionDownload.start(context, catalog, db, fileId()));
        awaitAvailability("local");
        awaitNoThread("edition-download");

        String path = pathOf();
        assertNotNull(path);
        assertTrue(path.endsWith(KEY));
        assertEquals("books", new File(path).getParentFile().getName());
        assertArrayEquals(PAYLOAD, readFile(new File(path)));
        assertEquals("local", availabilityOf());
        assertFalse(new File(new File(path).getParentFile(), KEY + ".tmp").exists());
        assertNull("download does not mark the book read", lastRead());
    }

    @Test
    public void aNetworkErrorMarksTheEditionFailedAndLeavesNoPartialFile() throws Exception {
        EditionDownload.byteSource = new EditionDownload.ByteSource() {
            @Override public byte[] read(String remoteKey) throws IOException {
                throw new IOException("reset");
            }
        };
        assertTrue(EditionDownload.start(context, catalog, db, fileId()));
        awaitAvailability("failed");
        awaitNoThread("edition-download");

        assertEquals("failed", availabilityOf());
        assertNull(pathOf());
        assertNoPartialFile();
        assertEquals(1, catalogCount());
    }

    @Test
    public void aMissingServerFileMarksTheEditionFailed() throws Exception {
        EditionDownload.byteSource = new EditionDownload.ByteSource() {
            @Override public byte[] read(String remoteKey) throws IOException {
                throw new FileNotFoundException(remoteKey);
            }
        };
        assertTrue(EditionDownload.start(context, catalog, db, fileId()));
        awaitAvailability("failed");
        awaitNoThread("edition-download");
        assertEquals("failed", availabilityOf());
        assertNull(pathOf());
        assertNoPartialFile();
    }

    @Test
    public void aSecondDownloadWhileDownloadingDoesNotStart() throws Exception {
        release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        EditionDownload.byteSource = new EditionDownload.ByteSource() {
            @Override public byte[] read(String remoteKey) throws IOException {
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
                return PAYLOAD;
            }
        };

        assertTrue(EditionDownload.start(context, catalog, db, fileId()));
        assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS));
        assertEquals("downloading", availabilityOf());
        assertFalse(EditionDownload.start(context, catalog, db, fileId()));
        assertEquals(1, calls.get());
        release.countDown();
        awaitAvailability("local");
        awaitNoThread("edition-download");
        assertEquals(1, calls.get());
        assertEquals("local", availabilityOf());
    }

    private void assertNoPartialFile() {
        File dir = context.getExternalFilesDir("books");
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (int i = 0; i < files.length; i++) {
            String name = files[i].getName();
            assertFalse(name.equals(KEY));
            assertFalse(name.endsWith(".tmp"));
        }
    }

    private void awaitAvailability(String expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        ShadowLooper looper = shadowOf(Looper.getMainLooper());
        while (System.currentTimeMillis() < deadline) {
            looper.idle();
            if (expected.equals(availabilityOf())) return;
            Thread.sleep(10);
        }
        assertEquals(expected, availabilityOf());
    }

    private void awaitNoThread(String name) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            if (!threadNamed(name)) return;
            Thread.sleep(10);
        }
        if (threadNamed(name)) fail("thread still running: " + name);
    }

    private static boolean threadNamed(String name) {
        Thread[] threads = new Thread[Thread.activeCount() + 8];
        int n = Thread.enumerate(threads);
        for (int i = 0; i < n; i++) {
            if (threads[i] != null && name.equals(threads[i].getName())
                    && threads[i].isAlive()) {
                return true;
            }
        }
        return false;
    }

    private long fileId() {
        Cursor c = db.getReadableDatabase().rawQuery("SELECT _id FROM files", null);
        try {
            assertTrue(c.moveToFirst());
            return c.getLong(0);
        } finally {
            c.close();
        }
    }

    private String availabilityOf() {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT availability FROM files", null);
        try {
            assertTrue(c.moveToFirst());
            return c.getString(0);
        } finally {
            c.close();
        }
    }

    private String pathOf() {
        Cursor c = db.getReadableDatabase().rawQuery("SELECT path FROM files", null);
        try {
            assertTrue(c.moveToFirst());
            if (c.isNull(0)) return null;
            return c.getString(0);
        } finally {
            c.close();
        }
    }

    private Long lastRead() {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT last_read FROM works", null);
        try {
            assertTrue(c.moveToFirst());
            if (c.isNull(0)) return null;
            return Long.valueOf(c.getLong(0));
        } finally {
            c.close();
        }
    }

    private int catalogCount() {
        return db.all(null).size();
    }

    private static byte[] readFile(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        try {
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            in.close();
        }
        return out.toByteArray();
    }
}
