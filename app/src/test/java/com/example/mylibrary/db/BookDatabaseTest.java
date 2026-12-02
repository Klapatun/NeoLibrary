package com.example.mylibrary.db;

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

import com.example.mylibrary.meta.MetaData;
import com.example.mylibrary.model.Book;
import com.example.mylibrary.scan.LibraryScanner;
import com.example.mylibrary.testutil.TestFixtures;
import com.example.mylibrary.util.CoverCache;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Robolectric tests for {@link BookDatabase} (real SQLite in-process).
 *
 * <p>The headline invariant: {@code upsert} must preserve {@code last_read} across
 * rescans — the "Recently read" view depends on it. Run at {@code sdk = 19}, the
 * project's API floor.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class BookDatabaseTest {

    private static final String REMOTE_ID =
            "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_REMOTE_ID =
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Context context;
    private BookDatabase db;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("library.db");
        db = new BookDatabase(context);
    }

    private static Book book(String path, String format, String title, String author) {
        Book b = new Book();
        b.path = path;
        b.format = format;
        b.title = title;
        b.author = author;
        b.publisher = "Some Publisher";
        b.description = "A description";
        b.series = "A Series";
        b.sizeBytes = 12345;
        b.exported = true;
        b.genres = new ArrayList<String>();
        return b;
    }

    private static ArrayList<String> genres(String... names) {
        ArrayList<String> g = new ArrayList<String>();
        for (int i = 0; i < names.length; i++) g.add(names[i]);
        return g;
    }

    private static void assertGenresEquals(String[] expected, ArrayList<String> actual) {
        assertNotNull("genres must not be null after read", actual);
        assertEquals(expected.length, actual.size());
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual.get(i));
        }
    }

    private static boolean tableExists(SQLiteDatabase raw, String name) {
        Cursor c = raw.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
                new String[]{name});
        try {
            return c.moveToFirst();
        } finally {
            c.close();
        }
    }

    private static boolean columnExists(SQLiteDatabase raw, String table, String column) {
        Cursor c = raw.rawQuery("PRAGMA table_info(" + table + ")", null);
        try {
            while (c.moveToNext()) {
                if (column.equals(c.getString(1))) return true;
            }
            return false;
        } finally {
            c.close();
        }
    }

    private static int rowCount(SQLiteDatabase raw, String table) {
        Cursor c = raw.rawQuery("SELECT COUNT(*) FROM " + table, null);
        try {
            c.moveToFirst();
            return c.getInt(0);
        } finally {
            c.close();
        }
    }

    private static int workGenreRowCount(SQLiteDatabase raw, long workId) {
        Cursor c = raw.rawQuery(
                "SELECT COUNT(*) FROM work_genres WHERE work_id=?",
                new String[]{String.valueOf(workId)});
        try {
            c.moveToFirst();
            return c.getInt(0);
        } finally {
            c.close();
        }
    }

    // ------------------------------------------------------------------
    // upsert
    // ------------------------------------------------------------------

    @Test
    public void upsertInsertsNewBookAndReturnsId() {
        Book b = book("/storage/emulated/0/a.epub", "EPUB", "Title A", "Author A");
        long id = db.upsert(b);
        assertTrue("row id must be positive", id > 0);
        assertEquals(id, b.id);

        Book got = db.getById(id);
        assertNotNull(got);
        assertEquals("/storage/emulated/0/a.epub", got.path);
        assertEquals("EPUB", got.format);
        assertEquals("Title A", got.title);
        assertEquals("Author A", got.author);
    }

    @Test
    public void upsertUpdatesExistingBookKeepingSameId() {
        Book b = book("/storage/emulated/0/a.epub", "EPUB", "Title A", "Author A");
        long id = db.upsert(b);

        Book rescanned = book("/storage/emulated/0/a.epub", "EPUB", "Title A2", "Author A2");
        long id2 = db.upsert(rescanned);

        assertEquals("same path -> same row", id, id2);
        assertEquals("exactly one row", 1, db.all(null).size());

        Book got = db.getById(id);
        assertEquals("Title A2", got.title);
        assertEquals("Author A2", got.author);
    }

    /**
     * Regression for re-importing a different file under the same path: pending metadata
     * must not retain the old file's user-edited lock, otherwise enrichment preserves
     * stale values from the previous file instead of applying the new file metadata.
     */
    @Test
    public void reimportClearsOldUserEditsBeforeApplyingNewFileMetadata() {
        Book oldBook = book("/storage/emulated/0/reimport.epub", "EPUB",
                "Old File Title", "Old File Author");
        long id = db.upsert(oldBook);
        db.markUserEdited(id);

        db.markMetaPending(id);
        MetaData newFile = new MetaData();
        newFile.found = true;
        newFile.title = "New File Title";
        newFile.author = "New File Author";
        newFile.publisher = "New Publisher";
        newFile.description = "New Description";
        newFile.series = "New Series";
        db.updateMetadata(id, newFile, true);

        Book got = db.getById(id);
        assertEquals("New File Title", got.title);
        assertEquals("New File Author", got.author);
        assertEquals("New Publisher", got.publisher);
        assertEquals("New Description", got.description);
        assertEquals("New Series", got.series);
        assertTrue(got.metaDone);
    }

    /** Re-importing a file under the same path must not touch the row's
     *  last_read: the ImportTask flow is upsertBasic (skeleton — only
     *  format/size) -> markMetaPending (resets the enrichment flags) ->
     *  updateMetadata (the new file's metadata). None of these steps may
     *  write last_read, or the book's place in the "Recently read" view would
     *  jump when a user merely re-imports a file. The sibling test above pins
     *  the metadata half; this one pins the timestamp half. */
    @Test
    public void reimportPreservesLastReadTimestamp() {
        Book oldBook = book("/x/reimport-lastread.epub", "EPUB", "Filename", "Old Author");
        long id = db.upsertBasic(oldBook);
        db.markRead(id);
        long lastReadBefore = lastReadOf(id);
        assertTrue("the book must be read before the reimport", lastReadBefore > 0);

        // Simulate the reimport path (MainActivity.ImportTask.doInBackground):
        // skeleton upsert for the same path, reset of the enrichment state
        // (the import overwrote the file), then stage 2 applies the new
        // file's extracted metadata.
        db.upsertBasic(book("/x/reimport-lastread.epub", "EPUB", "Filename", null));
        db.markMetaPending(id);
        MetaData newFile = new MetaData();
        newFile.found = true;
        newFile.title = "In-File Title";
        newFile.author = "In-File Author";
        db.updateMetadata(id, newFile, true);

        assertEquals("last_read must survive the whole reimport flow",
                lastReadBefore, lastReadOf(id));
        Book got = db.getById(id);
        assertEquals("In-File Title", got.title);
        assertEquals("In-File Author", got.author);
        assertTrue(got.metaDone);
    }

    @Test
    public void upsertPreservesLastReadAcrossRescans() {
        Book b = book("/storage/emulated/0/b.fb2", "FB2", "Title", "Author");
        long id = db.upsert(b);
        db.markRead(id);

        // Simulate two rescan cycles (metadata may change, path stays).
        Book r1 = book("/storage/emulated/0/b.fb2", "FB2", "Title v2", "Author v2");
        assertEquals(id, db.upsert(r1));
        Book r2 = book("/storage/emulated/0/b.fb2", "FB2", "Title v3", "Author v3");
        assertEquals(id, db.upsert(r2));

        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT last_read FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue("row must exist", c.moveToFirst());
            long lastRead = c.getLong(0);
            assertTrue("last_read must survive upserts", lastRead > 0);
        } finally {
            c.close();
        }
    }

    /** {@code upsert} round-trips the genre list; an empty list clears it.
     *  {@code last_read} stays put across that second upsert. */
    @Test
    public void upsertPersistsGenreAndClearsItWithNull() {
        Book b = book("/storage/emulated/0/genre.fb2", "FB2", "Title", "Author");
        b.genres = genres("prose");
        long id = db.upsert(b);

        assertGenresEquals(new String[]{"prose"}, db.getById(id).genres);

        db.markRead(id);
        long lastRead = lastReadOf(id);

        Book cleared = book("/storage/emulated/0/genre.fb2", "FB2", "Title", "Author");
        cleared.genres = new ArrayList<String>();
        assertEquals(id, db.upsert(cleared));

        assertEquals("exactly one row", 1, db.all(null).size());
        assertTrue("an empty list clears genres",
                db.getById(id).genres.isEmpty());
        assertNotNull(db.getById(id).genres);
        assertEquals("last_read must survive the genre upsert", lastRead, lastReadOf(id));
    }

    // ------------------------------------------------------------------
    // Missing-file cleanup
    // ------------------------------------------------------------------

    @Test
    public void removeMissingUnderRootDeletesOrphanAndItsCover() throws Exception {
        File root = new File(context.getCacheDir(), "cleanup-root");
        assertTrue(root.mkdirs());
        File orphan = new File(root, "orphan.pdf");
        writeBytes(orphan, new byte[]{1, 2, 3});
        long id = db.upsert(book(orphan.getAbsolutePath(), "PDF", "Orphan", null));
        CoverCache.save(context, orphan.getAbsolutePath(), new byte[]{9, 8, 7});
        assertTrue(CoverCache.fileFor(context, orphan.getAbsolutePath()).exists());

        assertTrue(orphan.delete());
        db.removeMissingUnderRoot(root.getAbsolutePath(), new HashSet<String>());

        assertNull(db.getById(id));
        assertFalse(CoverCache.fileFor(context, orphan.getAbsolutePath()).exists());
    }

    @Test
    public void removeMissingUnderRootKeepsExistingAndOutsideRootBooks() throws Exception {
        File root = new File(context.getCacheDir(), "cleanup-root");
        File outside = new File(context.getCacheDir(), "other-root");
        assertTrue(root.mkdirs());
        assertTrue(outside.mkdirs());
        File existing = new File(root, "existing.pdf");
        File outsideFile = new File(outside, "outside.pdf");
        writeBytes(existing, new byte[]{1});
        writeBytes(outsideFile, new byte[]{2});
        long existingId = db.upsert(book(existing.getAbsolutePath(), "PDF", "Existing", null));
        long outsideId = db.upsert(book(outsideFile.getAbsolutePath(), "PDF", "Outside", null));

        db.removeMissingUnderRoot(root.getAbsolutePath(),
                new HashSet<String>(Arrays.asList(existing.getAbsolutePath())));

        assertNotNull(db.getById(existingId));
        assertNotNull(db.getById(outsideId));
    }

    @Test
    public void removeMissingUnderRootDoesNotTreatSiblingPrefixAsChild() {
        String root = new File(context.getCacheDir(), "root").getAbsolutePath();
        File sibling = new File(context.getCacheDir(), "root-old/book.pdf");
        long id = db.upsert(book(sibling.getAbsolutePath(), "PDF", "Sibling", null));

        db.removeMissingUnderRoot(root, new HashSet<String>());

        assertNotNull(db.getById(id));
    }

    @Test
    public void removeMissingUnderRootKeepsFileThatAppearedAfterScan() throws Exception {
        File root = new File(context.getCacheDir(), "cleanup-root");
        assertTrue(root.mkdirs());
        File appeared = new File(root, "appeared.pdf");
        long id = db.upsert(book(appeared.getAbsolutePath(), "PDF", "Appeared", null));
        writeBytes(appeared, new byte[]{1, 2, 3});

        db.removeMissingUnderRoot(root.getAbsolutePath(), new HashSet<String>());

        assertNotNull(db.getById(id));
    }

    @Test
    public void removeMissingUnderRootIsSafeToRepeat() throws Exception {
        File root = new File(context.getCacheDir(), "cleanup-root");
        assertTrue(root.mkdirs());
        File orphan = new File(root, "orphan.pdf");
        writeBytes(orphan, new byte[]{1});
        long id = db.upsert(book(orphan.getAbsolutePath(), "PDF", "Orphan", null));
        assertTrue(orphan.delete());

        db.removeMissingUnderRoot(root.getAbsolutePath(), new HashSet<String>());
        db.removeMissingUnderRoot(root.getAbsolutePath(), new HashSet<String>());

        assertNull(db.getById(id));
    }

    private static void writeBytes(File file, byte[] bytes) throws Exception {
        java.io.FileOutputStream out = new java.io.FileOutputStream(file);
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    // ------------------------------------------------------------------
    // queries
    // ------------------------------------------------------------------

    @Test
    public void allWithoutFilterReturnsEverythingOrderedByTitleCaseInsensitively() {
        db.upsert(book("/x/zebra.pdf", "PDF", "zeta", null));
        db.upsert(book("/x/apple.pdf", "PDF", "Apple", null));
        db.upsert(book("/x/mango.pdf", "PDF", "mango", null));

        List<Book> all = db.all(null);
        assertEquals(3, all.size());
        assertEquals("Apple", all.get(0).title);
        assertEquals("mango", all.get(1).title);
        assertEquals("zeta", all.get(2).title);
    }

    @Test
    public void allWithFormatFilterReturnsOnlyThatFormat() {
        db.upsert(book("/x/a.epub", "EPUB", "Epub Book", null));
        db.upsert(book("/x/b.epub", "EPUB", "Another Epub", null));
        db.upsert(book("/x/c.pdf", "PDF", "Pdf Book", null));

        List<Book> epubs = db.all("EPUB");
        assertEquals(2, epubs.size());
        for (Book b : epubs) assertEquals("EPUB", b.format);

        assertEquals(1, db.all("PDF").size());
        assertEquals(0, db.all("DOCX").size());
    }

    /** The format-SET overload of the catalog cursor (the modal filter's
     *  query, the plan's step 2): a non-empty array becomes
     *  {@code format IN (…)}; null / an empty array mean no selection (all
     *  books). The row order stays the same — title COLLATE NOCASE — and the
     *  old single-value {@code cursorAll(String)} keeps working. */
    @Test
    public void cursorAllWithASingleFormatArrayReturnsOnlyThatFormat() {
        db.upsert(book("/x/a.txt", "TXT", "Alpha", null));
        db.upsert(book("/x/b.txt", "TXT", "Beta", null));
        db.upsert(book("/x/c.pdf", "PDF", "Gamma", null));

        Cursor c = db.cursorAll(new String[]{"TXT"});
        try {
            assertEquals(2, c.getCount());
            assertEquals("Alpha", titleOf(c, 0));
            assertEquals("Beta", titleOf(c, 1));
        } finally {
            c.close();
        }
    }

    @Test
    public void cursorAllWithAnEmptyOrNullArrayReturnsAllBooks() {
        db.upsert(book("/x/a.txt", "TXT", "Alpha", null));
        db.upsert(book("/x/b.pdf", "PDF", "Beta", null));
        db.upsert(book("/x/c.epub", "EPUB", "Gamma", null));

        assertEquals("an empty array must mean 'all books'",
                3, count(db.cursorAll(new String[0])));
        assertEquals("a null array must mean 'all books'",
                3, count(db.cursorAll((String[]) null)));
    }

    @Test
    public void cursorAllWithSeveralFormatsReturnsTheUnionInTitleOrder() {
        // The order is the case-insensitive title order over the whole union —
        // not the order of the formats in the array.
        db.upsert(book("/x/a.txt", "TXT", "Delta", null));
        db.upsert(book("/x/b.pdf", "PDF", "beta", null));
        db.upsert(book("/x/c.epub", "EPUB", "Alpha", null));
        db.upsert(book("/x/d.pdf", "PDF", "Epsilon", null));
        db.upsert(book("/x/e.txt", "TXT", "gamma", null));

        Cursor c = db.cursorAll(new String[]{"EPUB", "PDF", "TXT"});
        try {
            assertEquals("the union of the three formats", 5, c.getCount());
            assertEquals("Alpha", titleOf(c, 0));
            assertEquals("beta", titleOf(c, 1));
            assertEquals("Delta", titleOf(c, 2));
            assertEquals("Epsilon", titleOf(c, 3));
            assertEquals("gamma", titleOf(c, 4));
        } finally {
            c.close();
        }

        // The same overload with a subset: only the union of the two formats.
        Cursor c2 = db.cursorAll(new String[]{"EPUB", "PDF"});
        try {
            assertEquals(3, c2.getCount());
            assertEquals("Alpha", titleOf(c2, 0));
            assertEquals("beta", titleOf(c2, 1));
            assertEquals("Epsilon", titleOf(c2, 2));
        } finally {
            c2.close();
        }
    }

    @Test
    public void cursorAllWithTheSingleFormatStringBehavesAsBefore() {
        db.upsert(book("/x/a.txt", "TXT", "Alpha", null));
        db.upsert(book("/x/b.txt", "TXT", "Beta", null));
        db.upsert(book("/x/c.pdf", "PDF", "Gamma", null));

        Cursor c = db.cursorAll("TXT");
        try {
            assertEquals("the old single-value signature must keep working",
                    2, c.getCount());
        } finally {
            c.close();
        }
    }

    /** The title of the cursor's row at {@code row} (in row order). */
    private static String titleOf(Cursor c, int row) {
        assertTrue("the cursor must have at least " + (row + 1) + " row(s)",
                c.moveToPosition(row));
        return c.getString(c.getColumnIndexOrThrow("title"));
    }

    /** The row count of a cursor (closed after the read). */
    private static int count(Cursor c) {
        try {
            return c.getCount();
        } finally {
            c.close();
        }
    }

    @Test
    public void recentReturnsNewestFirstAndHonoursLimit() {
        Book a = book("/x/a.txt", "TXT", "A", null);
        Book b = book("/x/b.txt", "TXT", "B", null);
        Book c = book("/x/c.txt", "TXT", "C", null);
        long idA = db.upsert(a);
        long idB = db.upsert(b);
        long idC = db.upsert(c);

        // Give each row a distinct, explicit timestamp (newest = C, then B, then A).
        setLastRead(idA, 1000L);
        setLastRead(idB, 2000L);
        setLastRead(idC, 3000L);

        List<Book> top2 = db.recent(2);
        assertEquals(2, top2.size());
        assertEquals("C", top2.get(0).title);
        assertEquals("B", top2.get(1).title);

        List<Book> all = db.recent(0); // limit<=0 -> default
        assertEquals(3, all.size());
        assertEquals("C", all.get(0).title);
        assertEquals("A", all.get(2).title);
    }

    private void setLastRead(long id, long ts) {
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE works SET last_read = " + ts + " WHERE _id = " + id);
    }

    @Test
    public void markReadSetsTimestamp() {
        long id = db.upsert(book("/x/a.txt", "TXT", "A", null));
        assertNullLastRead(id);
        db.markRead(id);
        assertNonNullLastRead(id);
    }

    private void assertNullLastRead(long id) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT last_read FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            assertTrue("last_read must be NULL initially", c.isNull(0));
        } finally {
            c.close();
        }
    }

    private void assertNonNullLastRead(long id) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT last_read FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            assertTrue("last_read must be set", !c.isNull(0) && c.getLong(0) > 0);
        } finally {
            c.close();
        }
    }

    /** The row's current last_read value (0 when never read) — used to assert
     *  that a whole flow (reimport, rescan) did not touch the timestamp. */
    private long lastReadOf(long id) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT last_read FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            return c.isNull(0) ? 0L : c.getLong(0);
        } finally {
            c.close();
        }
    }

    @Test
    public void deleteByPathRemovesOnlyThatRow() {
        long keep = db.upsert(book("/x/keep.pdf", "PDF", "Keep", null));
        long drop = db.upsert(book("/x/drop.pdf", "PDF", "Drop", null));

        db.deleteByPath("/x/drop.pdf");

        assertNull(db.getById(drop));
        assertNotNull(db.getById(keep));
        assertEquals(1, db.all(null).size());
    }

    /** Removing a book from the catalog must also drop its cached cover file —
     *  otherwise "covers/&lt;hash&gt;.img" orphans grow forever on disk. */
    @Test
    public void deleteByPathAlsoDropsTheCachedCover() {
        CoverCache.save(context, "/x/drop.epub", new byte[]{9, 9, 9});
        assertTrue(CoverCache.fileFor(context, "/x/drop.epub").exists());
        db.upsert(book("/x/drop.epub", "EPUB", "Drop", null));
        CoverCache.save(context, "/x/keep.epub", new byte[]{8, 8, 8});
        db.upsert(book("/x/keep.epub", "EPUB", "Keep", null));

        db.deleteByPath("/x/drop.epub");

        assertFalse("removed book's cover must be gone",
                CoverCache.fileFor(context, "/x/drop.epub").exists());
        assertNull(CoverCache.load(context, "/x/drop.epub"));
        assertNotNull("the other book's cover must survive",
                CoverCache.load(context, "/x/keep.epub"));
    }

    @Test
    public void clearRemovesEverything() {
        db.upsert(book("/x/a.pdf", "PDF", "A", null));
        db.upsert(book("/x/b.pdf", "PDF", "B", null));
        db.clear();
        assertTrue(db.all(null).isEmpty());
    }

    /** Wiping the catalog must wipe the whole cover cache with it (no orphan
     *  "covers/*.img" files left on disk). */
    @Test
    public void clearDropsTheWholeCoverCache() {
        CoverCache.save(context, "/x/a.epub", new byte[]{1});
        CoverCache.save(context, "/x/b.epub", new byte[]{2});
        db.upsert(book("/x/a.epub", "EPUB", "A", null));
        db.upsert(book("/x/b.epub", "EPUB", "B", null));

        db.clear();

        assertNull(CoverCache.load(context, "/x/a.epub"));
        assertNull(CoverCache.load(context, "/x/b.epub"));
    }

    @Test
    public void getIdForPathReturnsRowIdOrMinusOne() {
        long id = db.upsert(book("/x/a.pdf", "PDF", "A", null));
        assertEquals(id, db.getIdForPath("/x/a.pdf"));
        assertEquals(-1, db.getIdForPath("/x/unknown.pdf"));
    }

    // ------------------------------------------------------------------
    // round-trip
    // ------------------------------------------------------------------

    @Test
    public void allFieldsRoundTripThroughCursor() {
        Book b = book("/storage/emulated/0/cyr.epub", "EPUB", "Мастер и Маргарита", "М. А. Булгаков");
        b.genres = genres("sf");
        long id = db.upsert(b);
        // The stage flags are row-owned state (upsert no longer writes them from the
        // model) — set them through their own channels, then verify the full row
        // round-trips through the cursor (genres are not in the list cursor).
        db.markUserEdited(id);
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE files SET meta_done = 1 WHERE work_id = " + id);

        raw.execSQL("UPDATE files SET meta_failed = 1 WHERE work_id = " + id);

        Book got = db.getById(id);
        assertGenresEquals(new String[]{"sf"}, got.genres);
        assertEquals(b.path, got.path);
        assertEquals(b.format, got.format);
        assertEquals("Мастер и Маргарита", got.title);
        assertEquals("М. А. Булгаков", got.author);
        assertEquals("Some Publisher", got.publisher);
        assertEquals("A description", got.description);
        assertEquals("A Series", got.series);
        assertEquals(12345, got.sizeBytes);
        assertTrue("exported flag must round-trip", got.exported);
        assertTrue("meta_done flag must round-trip", got.metaDone);
        assertTrue("meta_failed flag must round-trip", got.metaFailed);
        assertTrue("user_edited flag must round-trip", got.userEdited);
    }

    // ------------------------------------------------------------------
    // migration (v1 -> v2)
    // ------------------------------------------------------------------

    /** Old (v1) table definition, exactly as shipped in version 1. */
    private static final String V1_CREATE =
            "CREATE TABLE books ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "path TEXT UNIQUE NOT NULL, "
            + "format TEXT, "
            + "title TEXT, "
            + "author TEXT, "
            + "publisher TEXT, "
            + "description TEXT, "
            + "series TEXT, "
            + "size_bytes INTEGER, "
            + "exported INTEGER DEFAULT 0, "
            + "last_read INTEGER"
            + ")";

    /**
     * Opening a v1 database (created with the old schema, holding a row with a
     * last_read timestamp) must upgrade it in place: the two new columns appear and
     * the existing row, including last_read, survives. The old onUpgrade dropped the
     // table, so this test guards the invariant directly.
     */
    @Test
    public void openingAV1DatabaseUpgradesInPlacePreservingData() {
        db.close(); // release setUp()'s connection so the raw open below can proceed
        java.io.File f = context.getDatabasePath("library.db");
        // The helper normally creates this directory; do it explicitly for the raw open.
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        // Open the raw file with the PUBLIC API (no hidden classes) and create the
        // old v1 schema + a row, leaving user_version at 0.
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V1_CREATE);
            rawDb.execSQL("INSERT INTO books (path, format, title, last_read) VALUES "
                    + "('/x/old.pdf', 'PDF', 'Old Title', 99999)");
            // The old app's helper would have stamped version 1; without it the new
            // helper treats the file as brand-new and runs onCreate (not onUpgrade).
            rawDb.execSQL("PRAGMA user_version = 1");
        } finally {
            rawDb.close();
        }

        // First open at the new version: upgrades in place through v7 without DROP.
        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();
        assertFalse("books table must be gone after v7", tableExists(raw, "books"));
        Cursor c = raw.rawQuery(
                "SELECT w._id, w.title, w.last_read, w.user_edited, f.meta_done, f.path, f.format"
                        + " FROM works w INNER JOIN files f ON f.work_id = w._id",
                null);
        try {
            assertTrue("row must survive the upgrade", c.moveToFirst());
            assertEquals("Old Title", c.getString(1));
            assertEquals(99999L, c.getLong(2));
            assertEquals(0, c.getInt(3)); // user_edited defaults to 0
            assertEquals(0, c.getInt(4)); // meta_done defaults to 0
            assertEquals("/x/old.pdf", c.getString(5));
            assertEquals("PDF", c.getString(6));
        } finally {
            c.close();
        }
    }

    // ------------------------------------------------------------------
    // migration (v2 -> v3: indexes)
    // ------------------------------------------------------------------

    /** Old (v2) table definition, exactly as shipped in version 2 (with the
     *  meta_done / user_edited columns, no indexes). */
    private static final String V2_CREATE =
            "CREATE TABLE books ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "path TEXT UNIQUE NOT NULL, "
            + "format TEXT, "
            + "title TEXT, "
            + "author TEXT, "
            + "publisher TEXT, "
            + "description TEXT, "
            + "series TEXT, "
            + "size_bytes INTEGER, "
            + "exported INTEGER DEFAULT 0, "
            + "meta_done INTEGER NOT NULL DEFAULT 0, "
            + "user_edited INTEGER NOT NULL DEFAULT 0, "
            + "last_read INTEGER"
            + ")";

    /**
     * Opening a v2 database must upgrade it in place to v3: the existing row (with
     * last_read) survives and both hot-path indexes are created.
     */
    @Test
    public void openingAV2DatabaseUpgradesInPlaceAndAddsIndexes() {
        db.close(); // release setUp()'s connection so the raw open below can proceed
        java.io.File f = context.getDatabasePath("library.db");
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V2_CREATE);
            rawDb.execSQL("INSERT INTO books (path, format, title, last_read) VALUES "
                    + "('/x/v2.pdf', 'PDF', 'V2 Title', 42424)");
            rawDb.execSQL("PRAGMA user_version = 2");
        } finally {
            rawDb.close();
        }

        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();
        assertFalse(tableExists(raw, "books"));
        Cursor c = raw.rawQuery(
                "SELECT w.title, w.last_read, f.path FROM works w"
                        + " INNER JOIN files f ON f.work_id = w._id",
                null);
        try {
            assertTrue("row must survive the upgrade", c.moveToFirst());
            assertEquals("V2 Title", c.getString(0));
            assertEquals(42424L, c.getLong(1));
            assertEquals("/x/v2.pdf", c.getString(2));
        } finally {
            c.close();
        }
        List<String> fileIndexes = indexNames(raw, "files");
        List<String> workIndexes = indexNames(raw, "works");
        assertTrue(fileIndexes.contains("idx_files_meta_done"));
        assertTrue(workIndexes.contains("idx_works_last_read"));
    }

    /** v7 onCreate: new tables, no books, expected indexes. */
    @Test
    public void freshDatabaseHasWorksAndFilesAndNoBooksTable() {
        SQLiteDatabase raw = db.getReadableDatabase();
        assertFalse(tableExists(raw, "books"));
        assertTrue(tableExists(raw, "works"));
        assertTrue(tableExists(raw, "files"));
        assertTrue(tableExists(raw, "work_genres"));
        assertFalse(columnExists(raw, "works", "genre"));

        List<String> files = indexNames(raw, "files");
        List<String> works = indexNames(raw, "works");
        List<String> wg = indexNames(raw, "work_genres");
        assertTrue(files.contains("idx_files_meta_done"));
        assertTrue(files.contains("idx_files_work_format"));
        assertTrue(works.contains("idx_works_last_read"));
        assertTrue(works.contains("idx_works_title_nocase"));
        assertTrue(wg.contains("idx_work_genres_work_pos"));
        assertTrue(wg.contains("idx_work_genres_work_name"));
        assertTrue(wg.contains("idx_work_genres_name"));
    }

    /** The index names of a table (PRAGMA index_list, name = column 1). */
    private static List<String> indexNames(SQLiteDatabase db, String table) {
        List<String> names = new ArrayList<String>();
        Cursor c = db.rawQuery("PRAGMA index_list(" + table + ")", null);
        try {
            while (c.moveToNext()) names.add(c.getString(1));
        } finally {
            c.close();
        }
        return names;
    }

    // ------------------------------------------------------------------
    // migration (v3 -> v4: meta_failed column)
    // ------------------------------------------------------------------

    /** Old (v3) table definition, exactly as shipped in version 3 (with the
     *  meta_done / user_edited columns but no meta_failed column). */
    private static final String V3_CREATE =
            "CREATE TABLE books ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "path TEXT UNIQUE NOT NULL, "
            + "format TEXT, "
            + "title TEXT, "
            + "author TEXT, "
            + "publisher TEXT, "
            + "description TEXT, "
            + "series TEXT, "
            + "size_bytes INTEGER, "
            + "exported INTEGER DEFAULT 0, "
            + "meta_done INTEGER NOT NULL DEFAULT 0, "
            + "user_edited INTEGER NOT NULL DEFAULT 0, "
            + "last_read INTEGER"
            + ")";

    /**
     * Opening a v3 database must upgrade it in place to v4: the existing row
     * (including last_read) survives and the new {@code meta_failed} column
     * appears with a 0 default (no book is "un-enriched" by default).
     */
    @Test
    public void openingAV3DatabaseUpgradesInPlaceAndAddsMetaFailedColumn() {
        db.close(); // release setUp()'s connection so the raw open below can proceed
        java.io.File f = context.getDatabasePath("library.db");
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V3_CREATE);
            rawDb.execSQL("INSERT INTO books (path, format, title, last_read) VALUES "
                    + "('/x/v3.epub', 'EPUB', 'V3 Title', 55555)");
            rawDb.execSQL("PRAGMA user_version = 3");
        } finally {
            rawDb.close();
        }

        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();
        assertFalse(tableExists(raw, "books"));
        Cursor c = raw.rawQuery(
                "SELECT w.title, w.last_read, f.meta_failed FROM works w"
                        + " INNER JOIN files f ON f.work_id = w._id",
                null);
        try {
            assertTrue("row must survive the upgrade", c.moveToFirst());
            assertEquals("V3 Title", c.getString(0));
            assertEquals(55555L, c.getLong(1));
            assertEquals("meta_failed must default to 0 on upgrade", 0, c.getInt(2));
        } finally {
            c.close();
        }
    }

    // ------------------------------------------------------------------
    // stage-1 / stage-2 methods
    // ------------------------------------------------------------------

    @Test
    public void upsertBasicInsertsSkeletonAndKeepsExistingMetadataOnRescan() {
        Book b = book("/x/a.epub", "EPUB", "Filename Title", null);
        long id = db.upsertBasic(b);
        Book got = db.getById(id);
        assertEquals("Filename Title", got.title);
        assertFalse(got.metaDone);

        // Simulate stage 2 having enriched the row...
        MetaData md = new MetaData();
        md.title = "Embedded Title";
        md.author = "Embedded Author";
        md.found = true;
        db.updateMetadata(id, md, true);
        Book enriched = db.getById(id);
        assertEquals("Embedded Title", enriched.title);
        assertTrue(enriched.metaDone);

        // ...then a rescan (upsertBasic with the skeleton again) must not clobber it.
        Book rescanned = book("/x/a.epub", "EPUB", "Filename Title", null);
        assertEquals(id, db.upsertBasic(rescanned));
        Book after = db.getById(id);
        assertEquals("Embedded Title", after.title);
        assertEquals("Embedded Author", after.author);
        assertTrue(after.metaDone);
    }

    @Test
    public void upsertBasicRefreshesOnlyFormatAndSizeOnExistingRow() {
        db.upsertBasic(book("/x/a.pdf", "PDF", "T", null));
        long id = db.getIdForPath("/x/a.pdf");
        db.markRead(id);

        Book b = book("/x/a.pdf", "PDF", "T", null);
        b.sizeBytes = 777;
        b.format = "PDF";
        db.upsertBasic(b);

        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery(
                "SELECT w.title, f.size_bytes, w.last_read FROM works w"
                        + " INNER JOIN files f ON f.work_id = w._id WHERE w._id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            assertEquals("T", c.getString(0));
            assertEquals(777L, c.getLong(1));
            assertTrue("last_read must survive upsertBasic", c.getLong(2) > 0);
        } finally {
            c.close();
        }
    }

    @Test
    public void updateMetadataPreservesLastReadAndMarksDone() {
        long id = db.upsertBasic(book("/x/b.fb2", "FB2", "B", null));
        db.markRead(id);

        MetaData md = new MetaData();
        md.title = "Real Title";
        md.author = "Real Author";
        md.found = true;
        db.updateMetadata(id, md, true);

        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery(
                "SELECT w.title, w.author, w.last_read, f.meta_done FROM works w"
                        + " INNER JOIN files f ON f.work_id = w._id WHERE w._id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            assertEquals("Real Title", c.getString(0));
            assertEquals("Real Author", c.getString(1));
            assertTrue("last_read must survive updateMetadata", c.getLong(2) > 0);
            assertEquals(1, c.getInt(3));
        } finally {
            c.close();
        }
    }

    @Test
    public void updateMetadataNeverClobbersUserEditsButFillsEmptyFields() {
        Book b = book("/x/c.epub", "EPUB", "User Title", "User Author");
        b.publisher = null;   // left empty by the user -> the enricher may fill it
        b.description = null; // left empty by the user -> the enricher may fill it
        long id = db.upsert(b);
        db.markUserEdited(id); // what the editor does after the upsert

        // Background extraction finds different in-file values.
        MetaData md = new MetaData();
        md.title = "File Title";
        md.author = "File Author";
        md.publisher = "File Publisher";
        md.description = "File Desc";
        md.found = true;
        db.updateMetadata(id, md, true);

        Book got = db.getById(id);
        assertEquals("User Title", got.title);          // user value kept
        assertEquals("User Author", got.author);        // user value kept
        assertEquals("File Publisher", got.publisher);  // empty field filled
        assertEquals("File Desc", got.description);     // empty field filled
        assertTrue(got.metaDone);
    }

    /** A whitespace-only catalog value counts as blank (same rule as before the
     *  single-cursor rewrite): the enricher may fill it even when user_edited=1. */
    @Test
    public void updateMetadataTreatsWhitespaceOnlyFieldsAsBlank() {
        Book b = book("/x/w.epub", "EPUB", "  ", "Real Author");
        long id = db.upsert(b);
        db.markUserEdited(id);

        MetaData md = new MetaData();
        md.title = "File Title";
        md.author = "File Author";
        md.found = true;
        db.updateMetadata(id, md, true);

        Book got = db.getById(id);
        assertEquals("whitespace-only title is filled by the enricher", "File Title", got.title);
        assertEquals("non-blank user author is kept", "Real Author", got.author);
        assertTrue(got.metaDone);
    }

    @Test
    public void updateMetadataWithoutFoundMetaLeavesTitleInPlaceAndMarksDone() {
        long id = db.upsertBasic(book("/x/d.pdf", "PDF", "d", null));
        MetaData md = new MetaData();
        md.found = false;
        db.updateMetadata(id, md, true);

        Book got = db.getById(id);
        assertEquals("d", got.title); // file-name title survives
        assertTrue(got.metaDone);     // but the book is marked enriched
    }

    /** {@code found=false} with genres and author in meta must still reach the catalog
     *  (skeleton title from scan is not overwritten by the file-name hint in {@code md}). */
    @Test
    public void updateMetadataWritesAuthorAndGenresWithoutFoundTitle() {
        long id = db.upsertBasic(book("/x/novel.fb2", "FB2", "Skeleton", null));
        db.markRead(id);
        long lastRead = lastReadOf(id);

        MetaData md = new MetaData();
        md.found = false;
        md.title = "novel";
        md.author = "Author";
        md.genres = genres("sf");
        db.updateMetadata(id, md, true);

        Book got = db.getById(id);
        assertEquals("Skeleton", got.title);
        assertEquals("Author", got.author);
        assertGenresEquals(new String[]{"sf"}, got.genres);
        assertTrue(got.metaDone);
        assertEquals(lastRead, lastReadOf(id));
    }

    @Test
    public void updateMetadataWithoutFoundKeepsUserTitleAndAuthorButFillsGenres() {
        long id = db.upsert(book("/x/user.fb2", "FB2", "User Title", "User Author"));
        db.markUserEdited(id);

        MetaData md = new MetaData();
        md.found = false;
        md.title = "user";
        md.author = "File Author";
        md.genres = genres("sf");
        db.updateMetadata(id, md, true);

        Book got = db.getById(id);
        assertEquals("User Title", got.title);
        assertEquals("User Author", got.author);
        assertGenresEquals(new String[]{"sf"}, got.genres);
        assertTrue(got.metaDone);
    }

  @Test
  public void updateMetadataWithEmptyMetaDataKeepsExistingFieldsAndMarksDone() {
    Book seeded = book("/x/keep.fb2", "FB2", "Keep Title", "Keep Author");
    seeded.genres = genres("prose");
    long id = db.upsert(seeded);

    MetaData md = new MetaData();
    md.found = false;
    db.updateMetadata(id, md, true);

    Book got = db.getById(id);
    assertEquals("Keep Title", got.title);
    assertEquals("Keep Author", got.author);
    assertGenresEquals(new String[]{"prose"}, got.genres);
    assertTrue(got.metaDone);
  }

  @Test
  public void updateMetadataWithFoundTitleButNullGenresKeepsCatalogGenres() {
    Book seeded = book("/x/real.epub", "EPUB", "Old", "A");
    seeded.genres = genres("mystery");
    long id = db.upsert(seeded);

    MetaData md = new MetaData();
    md.found = true;
    md.title = "Real";
    db.updateMetadata(id, md, true);

    Book got = db.getById(id);
    assertEquals("Real", got.title);
    assertGenresEquals(new String[]{"mystery"}, got.genres);
    assertTrue(got.metaDone);
  }

  @Test
  public void updateMetadataWithEmptyGenreListReplacesCatalogGenres() {
    Book seeded = book("/x/clear.epub", "EPUB", "T", "A");
    seeded.genres = genres("old");
    long id = db.upsert(seeded);

    MetaData md = new MetaData();
    md.found = true;
    md.title = "T";
    md.genres = new ArrayList<String>();
    db.updateMetadata(id, md, true);

    assertGenresEquals(new String[]{}, db.getById(id).genres);
    assertTrue(db.getById(id).metaDone);
  }

  @Test
  public void updateMetadataWhenFileMissingLeavesCatalogUntouched() {
    Book seeded = book("/x/missing.fb2", "FB2", "Catalog", "Auth");
    seeded.genres = genres("prose");
    long id = db.upsert(seeded);

    MetaData md = new MetaData();
    md.found = true;
    md.title = "File";
    md.author = "New";
    md.genres = genres("sf");
    db.updateMetadata(id, md, false);

    Book got = db.getById(id);
    assertEquals("Catalog", got.title);
    assertEquals("Auth", got.author);
    assertGenresEquals(new String[]{"prose"}, got.genres);
    assertTrue(got.metaDone);
  }

    /** upsert must not clobber the stage flags from a stale in-memory model:
     *  meta_done / user_edited are row-owned state, like last_read. */
    @Test
    public void upsertDoesNotTouchMetaFlagsOnExistingRow() {
        long id = db.upsertBasic(book("/x/a.epub", "EPUB", "A", null));
        // Simulate stage 2 having enriched the row and the user having edited it.
        MetaData md = new MetaData();
        md.title = "Embedded";
        md.found = true;
        db.updateMetadata(id, md, true);
        db.markUserEdited(id);

        // A STALE model (both flags false) must not reset them.
        Book stale = book("/x/a.epub", "EPUB", "A2", null);
        stale.metaDone = false;
        stale.userEdited = false;
        assertEquals(id, db.upsert(stale));

        Book got = db.getById(id);
        assertEquals("metadata fields did update", "A2", got.title);
        assertTrue("meta_done must stay 1", got.metaDone);
        assertTrue("user_edited must stay 1", got.userEdited);
    }

    @Test
    public void markUserEditedSetsTheFlag() {
        long id = db.upsertBasic(book("/x/a.epub", "EPUB", "A", null));
        assertFalse(db.getById(id).userEdited);
        db.markUserEdited(id);
        assertTrue(db.getById(id).userEdited);
    }

    /** After the underlying file is overwritten (an import with the same name) the
     *  row must be flagged for re-enrichment instead of trusting the old metadata. */
    @Test
    public void markMetaPendingClearsTheDoneFlag() {
        long id = db.upsertBasic(book("/x/a.epub", "EPUB", "A", null));
        MetaData md = new MetaData();
        md.title = "Embedded";
        md.found = true;
        db.updateMetadata(id, md, true);
        assertTrue(db.getById(id).metaDone);

        db.markMetaPending(id);
        assertFalse("the row must be pending enrichment again", db.getById(id).metaDone);
    }

    @Test
    public void needMetaReturnsOnlyNotYetEnrichedBooks() {
        long done = db.upsertBasic(book("/x/a.txt", "TXT", "A", null));
        long pending = db.upsertBasic(book("/x/b.txt", "TXT", "B", null));
        MetaData md = new MetaData();
        md.title = "A2";
        md.found = true;
        db.updateMetadata(done, md, true);

        List<Book> pendingBooks = db.needMeta();
        assertEquals(1, pendingBooks.size());
        assertEquals(pending, pendingBooks.get(0).id);
    }

    @Test
    public void hasPendingMetaIsFalseWhenNothingIsPending() {
        assertFalse(db.hasPendingMeta());

        long id = db.upsertBasic(book("/x/done.epub", "EPUB", "Done", null));
        MetaData md = new MetaData();
        md.title = "Enriched";
        md.found = true;
        db.updateMetadata(id, md, true);
        assertFalse(db.hasPendingMeta());

        long pendingId = db.upsertBasic(book("/x/gone.epub", "EPUB", "Gone", null));
        db.getWritableDatabase().execSQL(
                "UPDATE works SET deleted=1 WHERE _id=" + pendingId);
        assertFalse("deleted works are not in the queue predicate",
                db.hasPendingMeta());
    }

    @Test
    public void hasPendingMetaIsTrueWhenAtLeastOneFileIsPending() {
        long id = db.upsertBasic(book("/x/fresh.fb2", "FB2", "Fresh", null));
        assertTrue(db.hasPendingMeta());

        db.markMetaFailed(id);
        assertTrue("meta_failed rows stay pending", db.hasPendingMeta());

        long doneId = db.upsertBasic(book("/x/other.fb2", "FB2", "Other", null));
        MetaData md = new MetaData();
        md.title = "Other";
        md.found = true;
        db.updateMetadata(doneId, md, true);
        assertTrue(db.hasPendingMeta());
    }

    @Test
    public void hasPendingMetaAgreesWithNeedMetaEmptiness() {
        long done = db.upsertBasic(book("/x/done.txt", "TXT", "Done", null));
        MetaData md = new MetaData();
        md.title = "Done";
        md.found = true;
        db.updateMetadata(done, md, true);

        long pending = db.upsertBasic(book("/x/pending.txt", "TXT", "Pending", null));
        long failed = db.upsertBasic(book("/x/failed.epub", "EPUB", "Failed", null));
        db.markMetaFailed(failed);

        long deletedPending = db.upsertBasic(
                book("/x/deleted.mobi", "MOBI", "Deleted", null));
        db.getWritableDatabase().execSQL(
                "UPDATE works SET deleted=1 WHERE _id=" + deletedPending);

        assertEquals(!db.needMeta().isEmpty(), db.hasPendingMeta());
    }

    @Test
    public void hasPendingMetaDoesNotBuildTheBookQueue() {
        BookDatabase probe = new BookDatabase(context) {
            @Override
            public List<Book> needMeta() {
                throw new AssertionError("hasPendingMeta must not materialize the queue");
            }
        };

        assertFalse(probe.hasPendingMeta());

        db.upsertBasic(book("/x/queued.txt", "TXT", "Queued", null));
        assertTrue(probe.hasPendingMeta());
    }

    /** A timed-out parse must leave the book in the stage-2 queue (meta_done stays 0)
     *  so that every rescan retries it — the flag only changes its priority. */
    @Test
    public void markMetaFailedFlagsTheRowAndKeepsItPending() {
        long id = db.upsertBasic(book("/x/slow.epub", "EPUB", "Slow", null));
        assertFalse("a fresh row is not un-enriched", db.getById(id).metaFailed);

        db.markMetaFailed(id);

        Book b = db.getById(id);
        assertTrue("the un-enriched flag must round-trip", b.metaFailed);
        assertFalse("a timed-out book must stay pending (retried on rescan)", b.metaDone);
        assertEquals("the flagged book must still be in the stage-2 queue", 1,
                db.needMeta().size());
    }

    /** The rescan rule: within the stage-2 queue, books whose last parse overran the
     *  time budget ({@code meta_failed = 1}) must be taken last, normal books first. */
    @Test
    public void needMetaOrdersUnEnrichedBooksLast() {
        long a = db.upsertBasic(book("/x/a.txt", "TXT", "A", null));
        long b = db.upsertBasic(book("/x/b.txt", "TXT", "B", null));
        long c = db.upsertBasic(book("/x/c.txt", "TXT", "C", null));
        db.markMetaFailed(a);
        db.markMetaFailed(c);

        List<Book> queue = db.needMeta();
        assertEquals(3, queue.size());
        assertEquals("the un-flagged book must come first", b, queue.get(0).id);
        assertEquals("flagged books come after, in id order", a, queue.get(1).id);
        assertEquals("...and last", c, queue.get(2).id);
    }

    /** A parse that completes normally (the retry succeeded) must clear the flag. */
    @Test
    public void updateMetadataClearsTheUnEnrichedFlag() {
        long id = db.upsertBasic(book("/x/retry.epub", "EPUB", "Retry", null));
        db.markMetaFailed(id);
        assertTrue(db.getById(id).metaFailed);

        MetaData md = new MetaData();
        md.title = "Real Title";
        md.found = true;
        db.updateMetadata(id, md, true);

        Book got = db.getById(id);
        assertTrue(got.metaDone);
        assertFalse("a successful enrichment clears the un-enriched flag", got.metaFailed);
    }

    /** An import with the same name replaces the file contents, so the old
     *  "too slow to parse" verdict must not keep the new file at the end of the
     *  queue: re-queuing (markMetaPending) clears the flag. */
    @Test
    public void markMetaPendingClearsTheUnEnrichedFlag() {
        long id = db.upsertBasic(book("/x/imported.epub", "EPUB", "Imported", null));
        db.markMetaFailed(id);

        db.markMetaPending(id);

        assertFalse("new file contents get normal queue priority",
                db.getById(id).metaFailed);
    }

    // ------------------------------------------------------------------
    // migration (v4 -> v5: title index)
    // ------------------------------------------------------------------

    /** Old (v4) table definition, exactly as shipped in version 4 (with the
     *  meta_failed column but no title index). */
    private static final String V4_CREATE =
            "CREATE TABLE books ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "path TEXT UNIQUE NOT NULL, "
            + "format TEXT, "
            + "title TEXT, "
            + "author TEXT, "
            + "publisher TEXT, "
            + "description TEXT, "
            + "series TEXT, "
            + "size_bytes INTEGER, "
            + "exported INTEGER DEFAULT 0, "
            + "meta_done INTEGER NOT NULL DEFAULT 0, "
            + "user_edited INTEGER NOT NULL DEFAULT 0, "
            + "meta_failed INTEGER NOT NULL DEFAULT 0, "
            + "last_read INTEGER"
            + ")";

    /**
     * Opening a v4 database must upgrade it in place to v5: the existing row
     * (including last_read) survives and the new {@code idx_books_title_nocase}
     * index appears (the older indexes are already there and are not re-created).
     */
    @Test
    public void openingAV4DatabaseUpgradesInPlaceAndAddsTitleIndex() {
        db.close(); // release setUp()'s connection so the raw open below can proceed
        java.io.File f = context.getDatabasePath("library.db");
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V4_CREATE);
            rawDb.execSQL("INSERT INTO books (path, format, title, last_read) VALUES "
                    + "('/x/v4.epub', 'EPUB', 'V4 Title', 66666)");
            rawDb.execSQL("PRAGMA user_version = 4");
        } finally {
            rawDb.close();
        }

        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();
        assertFalse(tableExists(raw, "books"));
        Cursor c = raw.rawQuery(
                "SELECT w.title, w.last_read FROM works w"
                        + " INNER JOIN files f ON f.work_id = w._id",
                null);
        try {
            assertTrue("row must survive the upgrade", c.moveToFirst());
            assertEquals("V4 Title", c.getString(0));
            assertEquals(66666L, c.getLong(1));
        } finally {
            c.close();
        }
        assertTrue(indexNames(raw, "works").contains("idx_works_title_nocase"));
        assertTrue(indexNames(raw, "files").contains("idx_files_meta_done"));
        assertTrue(indexNames(raw, "works").contains("idx_works_last_read"));
    }

    /** A brand-new database (onCreate path) must have the title index too. */
    @Test
    public void freshDatabaseHasTheTitleNocaseIndex() {
        assertTrue(indexNames(db.getReadableDatabase(), "works")
                .contains("idx_works_title_nocase"));
    }

    // ------------------------------------------------------------------
    // batch commits (groups of BATCH_SIZE books per transaction)
    // ------------------------------------------------------------------

    @Test
    public void upsertBasicBatchPersistsTheWholeGroup() {
        List<Book> group = new ArrayList<Book>();
        for (int i = 0; i < BookDatabase.BATCH_SIZE; i++) {
            group.add(book("/x/g" + i + ".txt", "TXT", "G" + i, null));
        }
        db.upsertBasicBatch(group);
        assertEquals("all rows of the group must be persisted",
                BookDatabase.BATCH_SIZE, db.all(null).size());
    }

    /** A list spanning several batch sizes must persist every row (the grouping
     *  is internal: 12 rows -> 5 + 5 + 2 transactions). */
    @Test
    public void upsertBasicBatchGroupsALargeListIntoBatches() {
        List<Book> all = new ArrayList<Book>();
        for (int i = 0; i < 12; i++) all.add(book("/x/l" + i + ".txt", "TXT", "L" + i, null));
        db.upsertBasicBatch(all);
        assertEquals(12, db.all(null).size());
    }

    /** Atomicity: a row that violates the schema (path is NOT NULL) rolls back the
     *  WHOLE group — none of the batch is persisted (the failed group's rows are
     *  simply picked up again on the next scan). */
    @Test
    public void upsertBasicBatchRollsTheWholeGroupBackWhenOneRowFails() {
        List<Book> group = new ArrayList<Book>();
        for (int i = 0; i < BookDatabase.BATCH_SIZE - 1; i++) {
            group.add(book("/x/ok" + i + ".txt", "TXT", "OK" + i, null));
        }
        group.add(book(null, "TXT", "Broken", null)); // path is NOT NULL in the schema
        db.upsertBasicBatch(group);
        assertTrue("no row of the failed group may be persisted", db.all(null).isEmpty());
    }

    @Test
    public void updateMetadataBatchPersistsTheWholeGroup() {
        List<Long> ids = new ArrayList<Long>();
        List<BookDatabase.MetaUpdate> updates = new ArrayList<BookDatabase.MetaUpdate>();
        for (int i = 0; i < BookDatabase.BATCH_SIZE; i++) {
            Book b = book("/x/m" + i + ".epub", "EPUB", "File " + i, null);
            long id = db.upsertBasic(b);
            ids.add(id);
            MetaData md = new MetaData();
            md.title = "Embedded " + i;
            md.author = "Author " + i;
            md.found = true;
            updates.add(new BookDatabase.MetaUpdate(id, md, true));
        }
        db.updateMetadataBatch(updates);

        assertEquals(BookDatabase.BATCH_SIZE, db.all(null).size());
        for (int i = 0; i < ids.size(); i++) {
            Book got = db.getById(ids.get(i));
            assertEquals("Embedded " + i, got.title);
            assertEquals("Author " + i, got.author);
            assertTrue("the book must be marked enriched", got.metaDone);
        }
    }

    // ------------------------------------------------------------------
    // schema v7 / work_genres (plan step 1)
    // ------------------------------------------------------------------

    /** v6 table shape (includes {@code genre}) for migration tests. */
    private static final String V6_CREATE =
            "CREATE TABLE books ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "path TEXT UNIQUE NOT NULL, "
            + "format TEXT, "
            + "title TEXT, "
            + "author TEXT, "
            + "publisher TEXT, "
            + "description TEXT, "
            + "series TEXT, "
            + "size_bytes INTEGER, "
            + "exported INTEGER DEFAULT 0, "
            + "meta_done INTEGER NOT NULL DEFAULT 0, "
            + "user_edited INTEGER NOT NULL DEFAULT 0, "
            + "meta_failed INTEGER NOT NULL DEFAULT 0, "
            + "last_read INTEGER, "
            + "genre TEXT"
            + ")";

    @Test
    public void upgradeFromV6SplitsRowKeepingWorkId() {
        db.close();
        java.io.File f = context.getDatabasePath("library.db");
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V6_CREATE);
            rawDb.execSQL("INSERT INTO books (_id, path, format, title, last_read, user_edited,"
                    + " meta_done, meta_failed, genre, size_bytes) VALUES "
                    + "(7, '/x/v6.epub', 'EPUB', 'V6 Title', 12345, 1, 1, 0, 'prose', 100)");
            rawDb.execSQL("INSERT INTO books (path, format, title, genre) VALUES "
                    + "('/x/blank-genre.epub', 'EPUB', 'Blank', NULL)");
            rawDb.execSQL("INSERT INTO books (path, format, title, genre) VALUES "
                    + "('/x/spaces-genre.epub', 'EPUB', 'Spaces', '   ')");
            rawDb.execSQL("INSERT INTO books (path, format, title, genre) VALUES "
                    + "('/x/cyr-genre.epub', 'EPUB', 'Cyr', '  Фэнтези  ')");
            rawDb.execSQL("PRAGMA user_version = 6");
        } finally {
            rawDb.close();
        }

        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();
        assertFalse(tableExists(raw, "books"));

        Cursor w = raw.rawQuery(
                "SELECT title, last_read, user_edited, remote_id, revision, deleted"
                        + " FROM works WHERE _id=7",
                null);
        try {
            assertTrue(w.moveToFirst());
            assertEquals("V6 Title", w.getString(0));
            assertEquals(12345L, w.getLong(1));
            assertEquals(1, w.getInt(2));
            assertTrue(w.isNull(3));
            assertEquals(0, w.getInt(4));
            assertEquals(0, w.getInt(5));
        } finally {
            w.close();
        }

        Cursor file = raw.rawQuery(
                "SELECT path, format, size_bytes, meta_done, availability, remote_key,"
                        + " content_hash FROM files WHERE work_id=7",
                null);
        try {
            assertTrue(file.moveToFirst());
            assertEquals("/x/v6.epub", file.getString(0));
            assertEquals("EPUB", file.getString(1));
            assertEquals(100L, file.getLong(2));
            assertEquals(1, file.getInt(3));
            assertEquals("local", file.getString(4));
            assertTrue(file.isNull(5));
            assertTrue(file.isNull(6));
        } finally {
            file.close();
        }

        assertEquals(1, workGenreRowCount(raw, 7));
        Cursor g = raw.rawQuery(
                "SELECT position, name FROM work_genres WHERE work_id=7", null);
        try {
            assertTrue(g.moveToFirst());
            assertEquals(0, g.getInt(0));
            assertEquals("prose", g.getString(1));
        } finally {
            g.close();
        }

        Book got = upgraded.getById(7);
        assertNotNull(got);
        assertEquals("V6 Title", got.title);
        assertEquals("/x/v6.epub", got.path);
        assertGenresEquals(new String[]{"prose"}, got.genres);

        long blankId = upgraded.getIdForPath("/x/blank-genre.epub");
        assertEquals(0, workGenreRowCount(raw, blankId));
        long spacesId = upgraded.getIdForPath("/x/spaces-genre.epub");
        assertEquals(0, workGenreRowCount(raw, spacesId));
        long cyrId = upgraded.getIdForPath("/x/cyr-genre.epub");
        assertEquals(1, workGenreRowCount(raw, cyrId));
        assertGenresEquals(new String[]{"фэнтези"}, upgraded.getById(cyrId).genres);
    }

    @Test
    public void upsertBasicOnNewPathCreatesOneWorkAndOneLocalFile() {
        Book b = book("/x/new-path.epub", "EPUB", "N", "A");
        long id = db.upsertBasic(b);
        SQLiteDatabase raw = db.getReadableDatabase();
        assertEquals(1, rowCount(raw, "works"));
        assertEquals(1, rowCount(raw, "files"));
        assertEquals(0, rowCount(raw, "work_genres"));
        Cursor c = raw.rawQuery("SELECT availability FROM files WHERE work_id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(c.moveToFirst());
            assertEquals("local", c.getString(0));
        } finally {
            c.close();
        }
        assertEquals(id, b.id);
        Cursor w = raw.rawQuery("SELECT _id FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(w.moveToFirst());
            assertEquals(id, w.getLong(0));
        } finally {
            w.close();
        }
    }

    @Test
    public void secondPathCreatesASecondWork() {
        db.upsertBasic(book("/x/one.pdf", "PDF", "One", null));
        db.upsertBasic(book("/x/two.pdf", "PDF", "Two", null));
        SQLiteDatabase raw = db.getReadableDatabase();
        assertEquals(2, rowCount(raw, "works"));
        assertEquals(2, rowCount(raw, "files"));
    }

    @Test
    public void schemaAllowsASecondFileOnTheSameWork() {
        long workId = db.upsertBasic(book("/x/dual.epub", "EPUB", "Dual", null));
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("INSERT INTO files (work_id, format, path, availability) VALUES ("
                + workId + ", 'PDF', '/x/dual.pdf', 'local')");

        Cursor c = db.cursorAll(null, null);
        try {
            assertEquals(2, c.getCount());
            c.moveToFirst();
            long id0 = c.getLong(c.getColumnIndexOrThrow("_id"));
            String fmt0 = c.getString(c.getColumnIndexOrThrow("format"));
            c.moveToNext();
            long id1 = c.getLong(c.getColumnIndexOrThrow("_id"));
            String fmt1 = c.getString(c.getColumnIndexOrThrow("format"));
            assertEquals(workId, id0);
            assertEquals(workId, id1);
            Set<String> formats = new HashSet<String>();
            formats.add(fmt0);
            formats.add(fmt1);
            assertTrue(formats.contains("EPUB"));
            assertTrue(formats.contains("PDF"));
        } finally {
            c.close();
        }
    }

    @Test
    public void listCursorExposesNullRemoteKeyAndRemoteIdForALocalFile() {
        db.upsertBasic(book("/x/local.epub", "EPUB", "Local", null));
        Cursor c = db.cursorAll(null, null);
        try {
            assertEquals(1, c.getCount());
            assertTrue(c.moveToFirst());
            int keyCol = c.getColumnIndex("remote_key");
            int idCol = c.getColumnIndex("remote_id");
            assertTrue("list cursor must expose remote_key", keyCol >= 0);
            assertTrue("list cursor must expose remote_id", idCol >= 0);
            assertTrue(c.isNull(keyCol));
            assertTrue(c.isNull(idCol));
        } finally {
            c.close();
        }
    }

    @Test
    public void listCursorCarriesRemoteKeyAndRemoteIdAfterIndexApply() {
        ArrayList<BookDatabase.RemoteEdition> editions =
                new ArrayList<BookDatabase.RemoteEdition>();
        editions.add(new BookDatabase.RemoteEdition("EPUB", "e9.epub", null, null));
        ArrayList<BookDatabase.RemoteWork> works = new ArrayList<BookDatabase.RemoteWork>();
        works.add(new BookDatabase.RemoteWork(
                "11111111-1111-4111-8111-111111111111", 1L, false,
                "Remote", null, null, null, null, null,
                new ArrayList<String>(), editions));
        new Catalog(context, db).applyRemoteIndex(works);
        Cursor c = db.cursorAll(null, null);
        try {
            assertTrue(c.moveToFirst());
            int keyCol = c.getColumnIndex("remote_key");
            int idCol = c.getColumnIndex("remote_id");
            assertTrue(keyCol >= 0);
            assertTrue(idCol >= 0);
            assertEquals("e9.epub", c.getString(keyCol));
            assertEquals("11111111-1111-4111-8111-111111111111", c.getString(idCol));
        } finally {
            c.close();
        }
    }

    @Test
    public void twoFilesOnOneWorkExposeDistinctRemoteKeysInTheListCursor() {
        long workId = db.upsertBasic(book("/x/dual.epub", "EPUB", "Dual", null));
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("INSERT INTO files (work_id, format, path, availability) VALUES ("
                + workId + ", 'PDF', '/x/dual.pdf', 'local')");
        raw.execSQL("UPDATE works SET remote_id='11111111-1111-4111-8111-111111111111' "
                + "WHERE _id=" + workId);
        raw.execSQL("UPDATE files SET remote_key='e9.epub' WHERE work_id=" + workId
                + " AND format='EPUB'");
        raw.execSQL("UPDATE files SET remote_key='e10.pdf' WHERE work_id=" + workId
                + " AND format='PDF'");
        Cursor c = db.cursorAll(null, null);
        try {
            assertEquals(2, c.getCount());
            String keyEpub = null;
            String keyPdf = null;
            while (c.moveToNext()) {
                int keyCol = c.getColumnIndex("remote_key");
                assertTrue(keyCol >= 0);
                String fmt = c.getString(c.getColumnIndexOrThrow("format"));
                String key = c.getString(keyCol);
                if ("EPUB".equals(fmt)) {
                    keyEpub = key;
                } else if ("PDF".equals(fmt)) {
                    keyPdf = key;
                }
            }
            assertEquals("e9.epub", keyEpub);
            assertEquals("e10.pdf", keyPdf);
        } finally {
            c.close();
        }
    }

    // ------------------------------------------------------------------
    // attachUploadedEdition (save-to-server step 2)
    // ------------------------------------------------------------------

    @Test
    public void attachUploadedEditionWritesRemoteFieldsWithoutTouchingLocalTitleOrReadState()
            throws Exception {
        long workId = prepareLocalUploadedRow("mine.epub");
        String path = db.getById(workId).path;
        long lastRead = lastReadOf(workId);
        BookDatabase.RemoteWork remote = remoteWorkWithEdition(
                REMOTE_ID, 18L, "Server title", "EPUB", "e9.epub", Long.valueOf(12345L));

        assertTrue(db.attachUploadedEdition(workId, "EPUB", remote));

        SQLiteDatabase raw = db.getReadableDatabase();
        assertEquals(1, rowCount(raw, "works"));
        assertEquals(workId, db.getById(workId).id);
        assertEquals(REMOTE_ID, remoteIdOf(workId));
        assertEquals("e9.epub", remoteKeyOf(workId, "EPUB"));
        assertEquals(path, db.getById(workId).path);
        assertEquals("Local title", db.getById(workId).title);
        assertEquals(lastRead, lastReadOf(workId));
        assertEquals(1, userEditedOf(workId));
        assertEquals("local", availabilityOf(workId, "EPUB"));
    }

    @Test
    public void attachUploadedEditionWithEmptyKeyLeavesRemoteFieldsUnchanged() throws Exception {
        long workId = prepareLocalUploadedRow("empty-key.epub");
        BookDatabase.RemoteWork remote = remoteWorkWithEdition(
                REMOTE_ID, 1L, "Server", "EPUB", null, null);

        assertFalse(db.attachUploadedEdition(workId, "EPUB", remote));

        assertNull(remoteIdOf(workId));
        assertNull(remoteKeyOf(workId, "EPUB"));
    }

    @Test
    public void attachUploadedEditionDoesNotReplaceWhenWorkHasDifferentRemoteId() throws Exception {
        long workId = prepareLocalUploadedRow("locked-id.epub");
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE works SET remote_id='" + OTHER_REMOTE_ID + "' WHERE _id=" + workId);
        BookDatabase.RemoteWork remote = remoteWorkWithEdition(
                REMOTE_ID, 2L, "Server", "EPUB", "e9.epub", Long.valueOf(10L));

        assertFalse(db.attachUploadedEdition(workId, "EPUB", remote));

        assertEquals(OTHER_REMOTE_ID, remoteIdOf(workId));
        assertNull(remoteKeyOf(workId, "EPUB"));
    }

    @Test
    public void attachUploadedEditionWritesKeyOnlyForTheGivenFormatWhenTwoFilesExist()
            throws Exception {
        long workId = prepareLocalUploadedRow("dual.epub");
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("INSERT INTO files (work_id, format, path, availability) VALUES ("
                + workId + ", 'PDF', '/x/dual.pdf', 'local')");
        BookDatabase.RemoteWork remote = remoteWorkWithEdition(
                REMOTE_ID, 3L, "Server", "EPUB", "e9.epub", Long.valueOf(11L));

        assertTrue(db.attachUploadedEdition(workId, "EPUB", remote));

        assertEquals("e9.epub", remoteKeyOf(workId, "EPUB"));
        assertNull(remoteKeyOf(workId, "PDF"));
    }

    @Test
    public void catalogAttachUploadedEditionNotifiesOnceAndDoesNotSetRemoteIndexSeen()
            throws Exception {
        long workId = prepareLocalUploadedRow("notify.epub");
        Catalog catalog = new Catalog(context, db);
        assertFalse(catalog.hasSeenRemoteIndex());
        BookDatabase.RemoteWork remote = remoteWorkWithEdition(
                REMOTE_ID, 4L, "Server", "EPUB", "e9.epub", Long.valueOf(12L));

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
                BookProvider.CONTENT_URI, false, contentObserver);
        context.getContentResolver().registerContentObserver(
                BookProvider.RECENT_URI, false, recentObserver);
        try {
            assertTrue(catalog.attachUploadedEdition(workId, "EPUB", remote));
            shadowOf(Looper.getMainLooper()).idle();
        } finally {
            context.getContentResolver().unregisterContentObserver(contentObserver);
            context.getContentResolver().unregisterContentObserver(recentObserver);
        }
        assertEquals("one announce for a successful attach", 1, content.get());
        assertEquals(1, recent.get());
        assertFalse(catalog.hasSeenRemoteIndex());
    }

    @Test
    public void catalogAttachUploadedEditionDoesNotNotifyWhenDatabaseReturnsFalse()
            throws Exception {
        long workId = prepareLocalUploadedRow("no-notify.epub");
        Catalog catalog = new Catalog(context, db);
        BookDatabase.RemoteWork remote = remoteWorkWithEdition(
                REMOTE_ID, 5L, "Server", "EPUB", null, null);

        final AtomicInteger content = new AtomicInteger();
        android.database.ContentObserver contentObserver =
                new android.database.ContentObserver(
                        new android.os.Handler(Looper.getMainLooper())) {
                    @Override public void onChange(boolean selfChange, android.net.Uri uri) {
                        content.incrementAndGet();
                    }
                };
        context.getContentResolver().registerContentObserver(
                BookProvider.CONTENT_URI, false, contentObserver);
        try {
            assertFalse(catalog.attachUploadedEdition(workId, "EPUB", remote));
            shadowOf(Looper.getMainLooper()).idle();
        } finally {
            context.getContentResolver().unregisterContentObserver(contentObserver);
        }
        assertEquals(0, content.get());
    }

    private long prepareLocalUploadedRow(String fileName) throws Exception {
        File file = folder.newFile(fileName);
        TestFixtures.writeText(file, "local bytes\n");
        Book b = book(file.getAbsolutePath(), "EPUB", "Local title", "Local author");
        long id = db.upsertBasic(b);
        setLastRead(id, 1730000000000L);
        db.markUserEdited(id);
        return id;
    }

    private static BookDatabase.RemoteWork remoteWorkWithEdition(
            String remoteId, long revision, String title, String format,
            String remoteKey, Long sizeBytes) {
        ArrayList<BookDatabase.RemoteEdition> editions = new ArrayList<BookDatabase.RemoteEdition>();
        editions.add(new BookDatabase.RemoteEdition(format, remoteKey, sizeBytes, null));
        return new BookDatabase.RemoteWork(
                remoteId, revision, false, title, null, null, null, null, null,
                new ArrayList<String>(), editions);
    }

    private String remoteIdOf(long workId) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT remote_id FROM works WHERE _id=?",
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
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery(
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

    private int userEditedOf(long workId) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT user_edited FROM works WHERE _id=?",
                new String[]{String.valueOf(workId)});
        try {
            assertTrue(c.moveToFirst());
            return c.getInt(0);
        } finally {
            c.close();
        }
    }

    private String availabilityOf(long workId, String format) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery(
                "SELECT availability FROM files WHERE work_id=? AND format=?",
                new String[]{String.valueOf(workId), format});
        try {
            assertTrue(c.moveToFirst());
            return c.getString(0);
        } finally {
            c.close();
        }
    }

    @Test
    public void duplicatePathIsRejected() {
        long workId = db.upsertBasic(book("/x/dup.epub", "EPUB", "One", null));
        long otherWork = db.upsertBasic(book("/x/other.epub", "EPUB", "Two", null));
        SQLiteDatabase raw = db.getWritableDatabase();
        boolean failed = false;
        try {
            raw.execSQL("INSERT INTO files (work_id, format, path, availability) VALUES "
                    + "(" + otherWork + ", 'PDF', '/x/dup.epub', 'local')");
        } catch (android.database.SQLException e) {
            failed = true;
        }
        assertTrue("duplicate path must violate UNIQUE", failed);
        assertEquals(workId, db.getIdForPath("/x/dup.epub"));
    }

    @Test
    public void deletedWorkIsHiddenFromCatalogReads() {
        Book b = book("/x/hidden.epub", "EPUB", "Hidden", null);
        b.genres = genres("prose");
        long id = db.upsert(b);
        db.getWritableDatabase().execSQL("UPDATE works SET deleted=1 WHERE _id=" + id);

        assertEquals(0, count(db.cursorAll(null, null)));
        assertEquals(0, db.recent(10).size());
        assertNull(db.getById(id));
        assertTrue(db.needMeta().isEmpty());
        assertTrue(db.distinctGenres().isEmpty());
    }

    @Test
    public void newColumnsStayAtDefaults() {
        long id = db.upsertBasic(book("/x/defaults.epub", "EPUB", "D", null));
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor w = raw.rawQuery(
                "SELECT remote_id, revision, deleted FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(w.moveToFirst());
            assertTrue(w.isNull(0));
            assertEquals(0, w.getInt(1));
            assertEquals(0, w.getInt(2));
        } finally {
            w.close();
        }
        Cursor f = raw.rawQuery(
                "SELECT remote_key, content_hash, availability FROM files WHERE work_id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(f.moveToFirst());
            assertTrue(f.isNull(0));
            assertTrue(f.isNull(1));
            assertEquals("local", f.getString(2));
        } finally {
            f.close();
        }

        Book up = book("/x/defaults.epub", "EPUB", "D2", null);
        db.upsert(up);
        MetaData md = new MetaData();
        md.title = "T";
        md.found = true;
        db.updateMetadata(id, md, true);

        w = raw.rawQuery(
                "SELECT remote_id, revision, deleted FROM works WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(w.moveToFirst());
            assertTrue(w.isNull(0));
            assertEquals(0, w.getInt(1));
            assertEquals(0, w.getInt(2));
        } finally {
            w.close();
        }
    }

    @Test
    public void markMetaPendingClearsFileFlagsAndUserEditedTogether() {
        Book b = book("/x/pending.epub", "EPUB", "P", null);
        b.genres = genres("stay");
        long id = db.upsert(b);
        db.markUserEdited(id);
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE files SET meta_done=1, meta_failed=1 WHERE work_id=" + id);
        db.markRead(id);
        long lastRead = lastReadOf(id);
        assertEquals(1, workGenreRowCount(raw, id));

        db.markMetaPending(id);

        Cursor f = raw.rawQuery(
                "SELECT meta_done, meta_failed FROM files WHERE work_id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(f.moveToFirst());
            assertEquals(0, f.getInt(0));
            assertEquals(0, f.getInt(1));
        } finally {
            f.close();
        }
        assertFalse(db.getById(id).userEdited);
        assertEquals(lastRead, lastReadOf(id));
        assertEquals(1, workGenreRowCount(db.getReadableDatabase(), id));
    }

    @Test
    public void foreignKeyRejectsFileWithoutWork() {
        SQLiteDatabase raw = db.getWritableDatabase();
        boolean fileFailed = false;
        try {
            raw.execSQL("INSERT INTO files (work_id, format, path, availability) VALUES "
                    + "(99999, 'PDF', '/x/orphan.pdf', 'local')");
        } catch (android.database.SQLException e) {
            fileFailed = true;
        }
        assertTrue(fileFailed);

        boolean genreFailed = false;
        try {
            raw.execSQL("INSERT INTO work_genres (work_id, position, name) VALUES "
                    + "(99999, 0, 'x')");
        } catch (android.database.SQLException e) {
            genreFailed = true;
        }
        assertTrue(genreFailed);
    }

    @Test
    public void upsertReplacesGenreListInOrder() {
        Book b = book("/x/order.fb2", "FB2", "T", "A");
        b.genres = genres("sf");
        long id = db.upsert(b);
        b.genres = genres("prose");
        db.upsert(b);

        Book next = book("/x/order.fb2", "FB2", "T", "A");
        next.genres = genres("Detective", "  Prose  ", "detective", "Фэнтези", "фэнтези");
        db.upsert(next);

        assertGenresEquals(new String[]{"detective", "prose", "фэнтези"},
                db.getById(id).genres);

        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery(
                "SELECT position, name FROM work_genres WHERE work_id=? ORDER BY position",
                new String[]{String.valueOf(id)});
        try {
            assertEquals(3, c.getCount());
            c.moveToFirst();
            assertEquals(0, c.getInt(0));
            assertEquals("detective", c.getString(1));
            c.moveToNext();
            assertEquals(1, c.getInt(0));
            assertEquals("prose", c.getString(1));
            c.moveToNext();
            assertEquals(2, c.getInt(0));
            assertEquals("фэнтези", c.getString(1));
        } finally {
            c.close();
        }
    }

    @Test
    public void genreFilterMatchesAnyGenreOfTheWork() {
        Book b = book("/x/filter.epub", "EPUB", "Filter", null);
        b.genres = genres("alpha", "beta");
        long id = db.upsert(b);

        Cursor hit = db.cursorAll(null, new String[]{"beta"});
        try {
            assertEquals(1, hit.getCount());
            hit.moveToFirst();
            assertEquals(id, hit.getLong(hit.getColumnIndexOrThrow("_id")));
        } finally {
            hit.close();
        }

        assertEquals(0, count(db.cursorAll(null, new String[]{"gamma"})));
        Cursor hitAlpha = db.cursorAll(null, new String[]{"alpha"});
        try {
            assertEquals(1, hitAlpha.getCount());
        } finally {
            hitAlpha.close();
        }

        b.genres = new ArrayList<String>();
        db.upsert(b);
        assertEquals(0, count(db.cursorAll(null, new String[]{"beta"})));
        assertEquals(1, count(db.cursorAll(null, null)));
    }

    @Test
    public void updateMetadataFillsEmptyGenreListAndKeepsUserList() {
        long id = db.upsert(book("/x/md-genre.epub", "EPUB", "T", "A"));
        db.markRead(id);
        long lastRead = lastReadOf(id);

        MetaData md = new MetaData();
        md.found = true;
        md.genres = genres("mystery");
        db.updateMetadata(id, md, true);
        assertGenresEquals(new String[]{"mystery"}, db.getById(id).genres);

        Book kept = book("/x/md-genre.epub", "EPUB", "T", "A");
        kept.genres = genres("user-pick");
        db.upsert(kept);
        db.markUserEdited(id);
        md.genres = genres("file-genre");
        db.updateMetadata(id, md, true);
        assertGenresEquals(new String[]{"user-pick"}, db.getById(id).genres);
        assertEquals(lastRead, lastReadOf(id));
    }

    @Test
    public void deleteByPathDropsGenresWithTheLastFile() {
        Book b = book("/x/last-file.epub", "EPUB", "L", null);
        b.genres = genres("prose");
        long id = db.upsert(b);
        SQLiteDatabase raw = db.getReadableDatabase();
        assertEquals(1, workGenreRowCount(raw, id));

        db.deleteByPath("/x/last-file.epub");
        assertEquals(0, workGenreRowCount(db.getReadableDatabase(), id));
        assertEquals(0, rowCount(db.getReadableDatabase(), "work_genres"));
    }

    @Test
    public void clearEmptiesWorkGenres() {
        Book b = book("/x/clear-genre.epub", "EPUB", "C", null);
        b.genres = genres("prose");
        db.upsert(b);
        db.clear();
        assertEquals(0, rowCount(db.getReadableDatabase(), "work_genres"));
    }

    // ------------------------------------------------------------------
    // schema v8 / adopted_from (fix edit-private-copy)
    // ------------------------------------------------------------------

    private static final String V7_WORKS_CREATE =
            "CREATE TABLE works ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "title TEXT, "
            + "author TEXT, "
            + "publisher TEXT, "
            + "description TEXT, "
            + "series TEXT, "
            + "user_edited INTEGER NOT NULL DEFAULT 0, "
            + "last_read INTEGER, "
            + "remote_id TEXT, "
            + "revision INTEGER NOT NULL DEFAULT 0, "
            + "deleted INTEGER NOT NULL DEFAULT 0"
            + ")";

    /** v7 {@code files} shape — no {@code adopted_from} column yet. */
    private static final String V7_FILES_CREATE =
            "CREATE TABLE files ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "work_id INTEGER NOT NULL REFERENCES works(_id), "
            + "format TEXT, "
            + "path TEXT UNIQUE, "
            + "remote_key TEXT, "
            + "size_bytes INTEGER, "
            + "content_hash TEXT, "
            + "exported INTEGER DEFAULT 0, "
            + "meta_done INTEGER NOT NULL DEFAULT 0, "
            + "meta_failed INTEGER NOT NULL DEFAULT 0, "
            + "availability TEXT NOT NULL DEFAULT 'local'"
            + ")";

    private static final String V7_WORK_GENRES_CREATE =
            "CREATE TABLE work_genres ("
            + "work_id INTEGER NOT NULL REFERENCES works(_id), "
            + "position INTEGER NOT NULL, "
            + "name TEXT NOT NULL"
            + ")";

    private String adoptedFromOf(long workId) {
        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor c = raw.rawQuery("SELECT adopted_from FROM files WHERE work_id=?",
                new String[]{String.valueOf(workId)});
        try {
            c.moveToFirst();
            return c.isNull(0) ? null : c.getString(0);
        } finally {
            c.close();
        }
    }

    /** v8 {@code files} — same as v7 plus {@code adopted_from} (already on disk at v8). */
    private static final String V8_FILES_CREATE =
            "CREATE TABLE files ("
            + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "work_id INTEGER NOT NULL REFERENCES works(_id), "
            + "format TEXT, "
            + "path TEXT UNIQUE, "
            + "remote_key TEXT, "
            + "size_bytes INTEGER, "
            + "content_hash TEXT, "
            + "exported INTEGER DEFAULT 0, "
            + "meta_done INTEGER NOT NULL DEFAULT 0, "
            + "meta_failed INTEGER NOT NULL DEFAULT 0, "
            + "availability TEXT NOT NULL DEFAULT 'local', "
            + "adopted_from TEXT"
            + ")";

    private static void assertFileMetaFlags(SQLiteDatabase raw, long workId,
                                            int expectedDone, int expectedFailed) {
        Cursor c = raw.rawQuery(
                "SELECT meta_done, meta_failed FROM files WHERE work_id=?",
                new String[]{String.valueOf(workId)});
        try {
            assertTrue(c.moveToFirst());
            assertEquals(expectedDone, c.getInt(0));
            assertEquals(expectedFailed, c.getInt(1));
        } finally {
            c.close();
        }
    }

    @Test
    public void upgradeFromV8ResetsMetaDoneForEligibleFormatsWithoutGenres() {
        db.close();
        java.io.File f = context.getDatabasePath("library.db");
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V7_WORKS_CREATE);
            rawDb.execSQL(V8_FILES_CREATE);
            rawDb.execSQL(V7_WORK_GENRES_CREATE);
            rawDb.execSQL("INSERT INTO works (_id, title, last_read, user_edited,"
                    + " revision, deleted) VALUES"
                    + " (1, 'Fb2 No Genre', 1001, 0, 0, 0),"
                    + " (2, 'Epub No Genre', 1002, 0, 0, 0),"
                    + " (3, 'Fb2 User', 1003, 1, 0, 0),"
                    + " (4, 'Fb2 Has Genre', 1004, 0, 0, 0),"
                    + " (5, 'Mobi No Genre', 1005, 0, 0, 0)");
            rawDb.execSQL("INSERT INTO files (work_id, path, format, size_bytes, meta_done,"
                    + " meta_failed, availability, adopted_from) VALUES"
                    + " (1, '/x/a.fb2', 'FB2', 10, 1, 1, 'local', NULL),"
                    + " (2, '/x/b.epub', 'EPUB', 10, 1, 1, 'local', NULL),"
                    + " (3, '/x/c.fb2', 'FB2', 10, 1, 1, 'local', NULL),"
                    + " (4, '/x/d.fb2', 'FB2', 10, 1, 1, 'local', '/old.fb2'),"
                    + " (5, '/x/e.mobi', 'MOBI', 10, 1, 1, 'local', NULL)");
            rawDb.execSQL("INSERT INTO work_genres (work_id, position, name) VALUES (4, 0, 'prose')");
            rawDb.execSQL("PRAGMA user_version = 8");
        } finally {
            rawDb.close();
        }

        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();

        assertFileMetaFlags(raw, 1L, 0, 0);
        assertFileMetaFlags(raw, 2L, 0, 0);
        assertFileMetaFlags(raw, 3L, 1, 1);
        assertFileMetaFlags(raw, 4L, 1, 1);
        assertFileMetaFlags(raw, 5L, 1, 1);

        Cursor w = raw.rawQuery(
                "SELECT _id, title, last_read FROM works ORDER BY _id", null);
        try {
            assertEquals(5, w.getCount());
            while (w.moveToNext()) {
                long wid = w.getLong(0);
                if (wid == 1L) {
                    assertEquals("Fb2 No Genre", w.getString(1));
                    assertEquals(1001L, w.getLong(2));
                } else if (wid == 2L) {
                    assertEquals("Epub No Genre", w.getString(1));
                    assertEquals(1002L, w.getLong(2));
                }
            }
        } finally {
            w.close();
        }

        Cursor a1 = raw.rawQuery(
                "SELECT adopted_from FROM files WHERE work_id=1", null);
        try {
            assertTrue(a1.moveToFirst());
            assertTrue(a1.isNull(0));
        } finally {
            a1.close();
        }
        Cursor a4 = raw.rawQuery(
                "SELECT adopted_from FROM files WHERE work_id=4", null);
        try {
            assertTrue(a4.moveToFirst());
            assertEquals("/old.fb2", a4.getString(0));
        } finally {
            a4.close();
        }
    }

  /**
   * v10: eligible FB3 rows (deleted=0, user_edited=0) get meta_done/meta_failed
   * cleared so stage 2 can re-enrich; user-edited, deleted and non-FB3 formats stay
   * untouched. No new column.
   */
  @Test
  public void upgradeFromV9ResetsMetaDoneForEligibleFb3Only() {
    db.close();
    java.io.File f = context.getDatabasePath("library.db");
    if (f.getParentFile() != null) f.getParentFile().mkdirs();
    SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
    try {
      rawDb.execSQL(V7_WORKS_CREATE);
      rawDb.execSQL(V8_FILES_CREATE);
      rawDb.execSQL(V7_WORK_GENRES_CREATE);
      rawDb.execSQL("INSERT INTO works (_id, title, last_read, user_edited,"
              + " revision, deleted) VALUES"
              + " (1, 'Fb3 Eligible', 2001, 0, 0, 0),"
              + " (2, 'Fb3 User Edit', 2002, 1, 0, 0),"
              + " (3, 'Fb3 Deleted', 2003, 0, 0, 1),"
              + " (4, 'Epub Done', 2004, 0, 0, 0)");
      rawDb.execSQL("INSERT INTO files (work_id, path, format, size_bytes, meta_done,"
              + " meta_failed, availability, adopted_from) VALUES"
              + " (1, '/x/a.fb3', 'FB3', 10, 1, 1, 'local', NULL),"
              + " (2, '/x/b.fb3', 'FB3', 10, 1, 1, 'local', NULL),"
              + " (3, '/x/c.fb3', 'FB3', 10, 1, 1, 'local', NULL),"
              + " (4, '/x/d.epub', 'EPUB', 10, 1, 1, 'local', NULL)");
      rawDb.execSQL("PRAGMA user_version = 9");
    } finally {
      rawDb.close();
    }

    BookDatabase upgraded = new BookDatabase(context);
    SQLiteDatabase raw = upgraded.getReadableDatabase();

    assertFileMetaFlags(raw, 1L, 0, 0);
    assertFileMetaFlags(raw, 2L, 1, 1);
    assertFileMetaFlags(raw, 3L, 1, 1);
    assertFileMetaFlags(raw, 4L, 1, 1);

    Cursor w = raw.rawQuery(
            "SELECT _id, title, last_read FROM works ORDER BY _id", null);
    try {
      assertEquals(4, w.getCount());
      while (w.moveToNext()) {
        long wid = w.getLong(0);
        if (wid == 1L) {
          assertEquals("Fb3 Eligible", w.getString(1));
          assertEquals(2001L, w.getLong(2));
        } else if (wid == 2L) {
          assertEquals("Fb3 User Edit", w.getString(1));
          assertEquals(2002L, w.getLong(2));
        } else if (wid == 3L) {
          assertEquals("Fb3 Deleted", w.getString(1));
          assertEquals(2003L, w.getLong(2));
        } else if (wid == 4L) {
          assertEquals("Epub Done", w.getString(1));
          assertEquals(2004L, w.getLong(2));
        }
      }
    } finally {
      w.close();
    }
  }

    @Test
    public void upgradeFromV7AddsAdoptedFromKeepingRow() {
        db.close();
        java.io.File f = context.getDatabasePath("library.db");
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(f.getAbsolutePath(), null);
        try {
            rawDb.execSQL(V7_WORKS_CREATE);
            rawDb.execSQL(V7_FILES_CREATE);
            rawDb.execSQL(V7_WORK_GENRES_CREATE);
            rawDb.execSQL("INSERT INTO works (_id, title, last_read, user_edited,"
                    + " revision, deleted) VALUES (5, 'V7 Title', 424242, 0, 0, 0)");
            rawDb.execSQL("INSERT INTO files (work_id, path, format, size_bytes, meta_done,"
                    + " meta_failed, availability, remote_key, content_hash) VALUES "
                    + "(5, '/x/v7.fb2', 'FB2', 50, 0, 0, 'local', NULL, NULL)");
            rawDb.execSQL("PRAGMA user_version = 7");
        } finally {
            rawDb.close();
        }

        BookDatabase upgraded = new BookDatabase(context);
        SQLiteDatabase raw = upgraded.getReadableDatabase();
        assertFalse(tableExists(raw, "books"));
        assertTrue(columnExists(raw, "files", "adopted_from"));

        Cursor w = raw.rawQuery(
                "SELECT title, last_read FROM works WHERE _id=5", null);
        try {
            assertTrue(w.moveToFirst());
            assertEquals("V7 Title", w.getString(0));
            assertEquals(424242L, w.getLong(1));
        } finally {
            w.close();
        }

        Cursor file = raw.rawQuery(
                "SELECT path, remote_key, content_hash, adopted_from FROM files WHERE work_id=5",
                null);
        try {
            assertTrue(file.moveToFirst());
            assertEquals("/x/v7.fb2", file.getString(0));
            assertTrue(file.isNull(1));
            assertTrue(file.isNull(2));
            assertTrue(file.isNull(3));
        } finally {
            file.close();
        }

        assertEquals(5L, upgraded.getIdForPath("/x/v7.fb2"));
    }

    // ------------------------------------------------------------------
    // saveUserEdit (UPDATE by work id — no INSERT when row is gone)
    // ------------------------------------------------------------------

    @Test
    public void saveUserEditUpdatesExistingRowByIdAndSetsUserEdited() {
        Book b = book("/x/user-edit.fb2", "FB2", "Old Title", "Old Author");
        b.genres = genres("prose");
        long id = db.upsert(b);
        db.markRead(id);
        long lastRead = lastReadOf(id);
        SQLiteDatabase raw = db.getWritableDatabase();
        raw.execSQL("UPDATE files SET meta_done = 1 WHERE work_id = " + id);

        Book edited = db.getById(id);
        edited.title = "Edited Title";
        edited.author = "Edited Author";
        edited.publisher = "Edited Publisher";
        edited.description = "Edited description";
        edited.series = "Edited Series";
        edited.genres = genres("Mystery");
        edited.format = "EPUB";
        edited.sizeBytes = 54321;
        edited.exported = false;
        db.saveUserEdit(edited);

        assertEquals(id, edited.id);
        assertEquals(id, db.getIdForPath("/x/user-edit.fb2"));
        SQLiteDatabase readable = db.getReadableDatabase();
        assertEquals(1, rowCount(readable, "works"));
        assertEquals(1, rowCount(readable, "files"));

        Book got = db.getById(id);
        assertNotNull(got);
        assertTrue(got.userEdited);
        assertEquals("Edited Title", got.title);
        assertEquals("Edited Author", got.author);
        assertEquals("Edited Publisher", got.publisher);
        assertEquals("Edited description", got.description);
        assertEquals("Edited Series", got.series);
        assertEquals("EPUB", got.format);
        assertEquals(54321, got.sizeBytes);
        assertFalse(got.exported);
        assertGenresEquals(new String[]{"mystery"}, got.genres);
        assertEquals(lastRead, lastReadOf(id));
        assertTrue("meta_done must stay 1", got.metaDone);
        assertEquals("/x/user-edit.fb2", got.path);

        Book clearNullGenres = db.getById(id);
        clearNullGenres.genres = null;
        db.saveUserEdit(clearNullGenres);
        assertEquals(0, workGenreRowCount(readable, id));

        Book clearEmptyGenres = db.getById(id);
        clearEmptyGenres.genres = new ArrayList<String>();
        db.saveUserEdit(clearEmptyGenres);
        assertEquals(0, workGenreRowCount(readable, id));
    }

    @Test
    public void saveUserEditDoesNotInsertWhenWorkIsGone() {
        Book b = book("/x/deleted-edit.fb2", "FB2", "Title", "Author");
        long id = db.upsert(b);
        Book edited = db.getById(id);
        long oldId = edited.id;
        String path = edited.path;
        db.deleteByPath(path);

        edited.title = "Ghost Title";
        db.saveUserEdit(edited);

        assertTrue(db.all(null).isEmpty());
        assertNull(db.getById(oldId));
        assertEquals(-1, db.getIdForPath(path));
        SQLiteDatabase raw = db.getReadableDatabase();
        assertEquals(0, rowCount(raw, "works"));
        assertEquals(0, rowCount(raw, "files"));
        assertEquals(0, rowCount(raw, "work_genres"));
        assertEquals(oldId, edited.id);
    }

    @Test
    public void saveUserEditDoesNotTouchAnotherWorkOnTheSamePath() {
        String path = "/x/shared-path.epub";
        Book bookA = book(path, "EPUB", "Title A", "Author A");
        long idA = db.upsert(bookA);
        Book snapshotA = db.getById(idA);
        snapshotA.title = "Stale Edit Title";

        db.deleteByPath(path);
        Book bookB = book(path, "EPUB", "Title B", "Author B");
        long idB = db.upsert(bookB);
        assertFalse(db.getById(idB).userEdited);

        db.saveUserEdit(snapshotA);

        assertEquals(1, db.all(null).size());
        assertEquals(idB, db.getIdForPath(path));
        assertNull(db.getById(idA));

        Book gotB = db.getById(idB);
        assertEquals("Title B", gotB.title);
        assertFalse(gotB.userEdited);
    }

    @Test
    public void saveUserEditAtNewPathUpdatesPathAdoptedFromAndGenres() {
        Book b = book("/x/old.fb2", "FB2", "Old", "Auth");
        b.genres = genres("prose");
        long id = db.upsert(b);
        db.markRead(id);
        long lastRead = lastReadOf(id);
        String newPath = "/x/app-copy.fb2";

        Book edited = db.getById(id);
        edited.title = "New Title";
        edited.author = "New Auth";
        edited.genres = genres("Mystery", "prose");

        assertTrue(db.saveUserEditAtNewPath(edited, newPath));
        assertEquals(newPath, edited.path);

        assertEquals(id, db.getIdForPath(newPath));
        assertEquals(-1, db.getIdForPath("/x/old.fb2"));
        assertEquals(1, rowCount(db.getReadableDatabase(), "works"));
        assertEquals(1, rowCount(db.getReadableDatabase(), "files"));
        assertEquals("/x/old.fb2", adoptedFromOf(id));
        assertEquals(lastRead, lastReadOf(id));

        Book got = db.getById(id);
        assertTrue(got.userEdited);
        assertEquals("New Title", got.title);
        assertGenresEquals(new String[]{"mystery", "prose"}, got.genres);

        SQLiteDatabase raw = db.getReadableDatabase();
        Cursor sync = raw.rawQuery(
                "SELECT remote_key, content_hash FROM files WHERE work_id=?",
                new String[]{String.valueOf(id)});
        try {
            assertTrue(sync.moveToFirst());
            assertTrue(sync.isNull(0));
            assertTrue(sync.isNull(1));
        } finally {
            sync.close();
        }
    }

    @Test
    public void saveUserEditAtNewPathReturnsFalseWhenRowMissing() {
        Book b = book("/x/real.fb2", "FB2", "T", "A");
        long id = db.upsert(b);
        int worksBefore = rowCount(db.getReadableDatabase(), "works");

        Book edited = db.getById(id);
        edited.path = "/x/ghost.fb2";
        assertFalse(db.saveUserEditAtNewPath(edited, "/x/new.fb2"));
        assertEquals(worksBefore, rowCount(db.getReadableDatabase(), "works"));
        assertNull(adoptedFromOf(id));
    }

    @Test
    public void saveUserEditAtNewPathReturnsFalseWhenNewPathEqualsOld() {
        Book b = book("/x/same.fb2", "FB2", "T", "A");
        long id = db.upsert(b);
        Book edited = db.getById(id);
        assertFalse(db.saveUserEditAtNewPath(edited, edited.path));
        assertNull(adoptedFromOf(id));
    }

    @Test
    public void upsertBasicAfterAdoptDoesNotCreateSecondWorkOrClearAdoptedFrom() {
        String oldPath = "/x/original.fb2";
        String copyPath = "/x/private.fb2";
        Book b = book(oldPath, "FB2", "Title", "Auth");
        long id = db.upsert(b);
        Book edited = db.getById(id);
        assertTrue(db.saveUserEditAtNewPath(edited, copyPath));
        String adopted = adoptedFromOf(id);

        Book scan = book(copyPath, "FB2", "Scan name", null);
        scan.sizeBytes = 9999;
        long again = db.upsertBasic(scan);
        assertEquals(id, again);
        assertEquals(1, rowCount(db.getReadableDatabase(), "works"));
        assertEquals(1, rowCount(db.getReadableDatabase(), "files"));
        assertEquals(adopted, adoptedFromOf(id));
        assertEquals(copyPath, db.getById(id).path);
    }

    @Test
    public void scanWithAdoptedFromSkipDoesNotCreateSecondBook() throws Exception {
        File root = folder.newFolder("scan-root");
        File original = new File(root, "original.fb2");
        File copy = new File(root, "adopted.fb2");
        TestFixtures.writeText(original, TestFixtures.FB2_FULL);
        TestFixtures.writeText(copy, TestFixtures.FB2_FULL);

        Book b = book(original.getAbsolutePath(), "FB2", "Title", "Auth");
        long id = db.upsert(b);
        db.markRead(id);
        long lastRead = lastReadOf(id);

        Book edited = db.getById(id);
        assertTrue(db.saveUserEditAtNewPath(edited, copy.getAbsolutePath()));

        java.util.Set<String> skip = db.adoptedFromPaths();
        LibraryScanner.ScanResult result = LibraryScanner.scanDetailed(
                Arrays.asList(root), null, skip);
        Catalog catalog = new Catalog(context, db);
        catalog.saveScanBatch(result.books);

        assertEquals(1, rowCount(db.getReadableDatabase(), "works"));
        assertEquals(id, db.getIdForPath(copy.getAbsolutePath()));
        assertEquals(original.getAbsolutePath(), adoptedFromOf(id));
        assertEquals(lastRead, lastReadOf(id));
        assertTrue(original.exists());
        assertTrue(copy.exists());
    }
}
