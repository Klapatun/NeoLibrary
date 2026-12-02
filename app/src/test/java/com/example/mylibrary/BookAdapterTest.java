package com.example.mylibrary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.model.Book;
import com.example.mylibrary.util.SyncStatus;
import org.robolectric.fakes.BaseCursor;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Tests for {@link BookAdapter} (now cursor-driven): binding in both view modes and
 * — the part that broke in the past — re-inflating recycled views whose
 * {@code view_mode} tag no longer matches after a list/grid toggle. Rows are fed
 * through a minimal in-memory cursor over the books-table columns.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class BookAdapterTest {

    private Context app;

    private static final String SYNC_PRESENT =
            "\u0441\u0443\u0449\u0435\u0441\u0442\u0432\u0443\u0435\u0442";
    private static final String SYNC_ABSENT =
            "\u043e\u0442\u0441\u0443\u0442\u0441\u0442\u0432\u0443\u0435\u0442";
    private static final String SYNC_UNSYNCED =
            "\u043d\u0435 \u0441\u0438\u043d\u0445\u0440\u043e\u043d\u0438\u0437\u0438\u0440\u043e\u0432\u0430\u043d";

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
    }

    private void clearRemoteIndexSeen() {
        app.getSharedPreferences(Catalog.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .remove(Catalog.PREF_REMOTE_INDEX_SEEN).commit();
    }

    private static Book book(String path, String format, String title, String author) {
        Book b = new Book();
        b.path = path;
        b.format = format;
        b.title = title;
        b.author = author;
        b.id = 1;
        return b;
    }

    /** A row with an explicit _id (the default helper above uses 1 for every book;
     *  tests that assert {@code getItemId} need distinct ids). */
    private static Book book(int id, String path, String format, String title, String author) {
        Book b = book(path, format, title, author);
        b.id = id;
        return b;
    }

    /** A minimal in-memory cursor exposing the books-table columns BookAdapter reads. */
    private static final class BooksCursor extends BaseCursor {
        private static final String[] COLUMNS = {
                "_id", "path", "format", "title", "author", "publisher", "description",
                "series", "size_bytes", "exported", "meta_done", "meta_failed",
                "user_edited"
        };
        private final Book[] rows;
        private int pos = -1;

        BooksCursor(Book... rows) {
            this.rows = rows;
        }

        @Override public int getCount() { return rows.length; }
        @Override public int getPosition() { return pos; }
        @Override public boolean moveToPosition(int position) {
            if (position < -1 || position >= rows.length) return false;
            pos = position;
            return true;
        }
        @Override public boolean moveToFirst() { return moveToPosition(0); }
        @Override public boolean moveToNext() { return moveToPosition(pos + 1); }
        @Override public boolean moveToPrevious() { return moveToPosition(pos - 1); }
        @Override public boolean isBeforeFirst() { return pos < 0; }
        @Override public boolean isAfterLast() { return pos >= rows.length; }
        @Override public boolean isFirst() { return pos == 0; }
        @Override public boolean isLast() { return pos == rows.length - 1; }
        @Override public int getColumnIndex(String columnName) {
            if (columnName == null) return -1;
            for (int i = 0; i < COLUMNS.length; i++) {
                if (COLUMNS[i].equals(columnName)) return i;
            }
            return -1;
        }

        /** Robolectric's BaseCursor leaves this unimplemented; CursorAdapter's
         *  constructor calls it, so provide a real one. */
        @Override public int getColumnIndexOrThrow(String columnName) {
            int i = getColumnIndex(columnName);
            if (i < 0) throw new IllegalArgumentException("Unknown column " + columnName);
            return i;
        }
        // BaseCursor throws UnsupportedOperationException for observer registration
        // (CursorAdapter's init/swapCursor call it); a fake cursor needs no observers.
        @Override public void registerContentObserver(android.database.ContentObserver o) {}
        @Override public void unregisterContentObserver(android.database.ContentObserver o) {}
        @Override public String getString(int column) {
            Book b = rows[pos];
            switch (column) {
                case 0: return String.valueOf(b.id);
                case 1: return b.path;
                case 2: return b.format;
                case 3: return b.title;
                case 4: return b.author;
                case 5: return b.publisher;
                case 6: return b.description;
                case 7: return b.series;
                case 8: return String.valueOf(b.sizeBytes);
                case 9: return b.exported ? "1" : "0";
                case 10: return b.metaDone ? "1" : "0";
                case 11: return b.metaFailed ? "1" : "0";
                case 12: return b.userEdited ? "1" : "0";
                default: return null;
            }
        }
        @Override public int getInt(int column) {
            String s = getString(column);
            return s == null ? 0 : Integer.parseInt(s);
        }
        @Override public long getLong(int column) {
            String s = getString(column);
            return s == null ? 0L : Long.parseLong(s);
        }
        @Override public void registerDataSetObserver(android.database.DataSetObserver o) {}
        @Override public void unregisterDataSetObserver(android.database.DataSetObserver o) {}
        @Override public void close() {}
    }

    /**
     * Same book columns as {@link BooksCursor} plus {@code remote_key} and
     * {@code remote_id} for catalog sync-mark tests.
     */
    private static final class SyncBooksCursor extends BaseCursor {
        private static final String[] COLUMNS = {
                "_id", "path", "format", "title", "author", "publisher", "description",
                "series", "size_bytes", "exported", "meta_done", "meta_failed",
                "user_edited", "remote_key", "remote_id"
        };
        private final Book[] rows;
        private final String[] remoteKeys;
        private final String[] remoteIds;
        private int pos = -1;

        SyncBooksCursor(String[] remoteKeys, String[] remoteIds, Book... rows) {
            this.rows = rows;
            this.remoteKeys = remoteKeys;
            this.remoteIds = remoteIds;
        }

        @Override public int getCount() { return rows.length; }
        @Override public int getPosition() { return pos; }
        @Override public boolean moveToPosition(int position) {
            if (position < -1 || position >= rows.length) return false;
            pos = position;
            return true;
        }
        @Override public boolean moveToFirst() { return moveToPosition(0); }
        @Override public boolean moveToNext() { return moveToPosition(pos + 1); }
        @Override public boolean moveToPrevious() { return moveToPosition(pos - 1); }
        @Override public boolean isBeforeFirst() { return pos < 0; }
        @Override public boolean isAfterLast() { return pos >= rows.length; }
        @Override public boolean isFirst() { return pos == 0; }
        @Override public boolean isLast() { return pos == rows.length - 1; }
        @Override public int getColumnIndex(String columnName) {
            if (columnName == null) return -1;
            for (int i = 0; i < COLUMNS.length; i++) {
                if (COLUMNS[i].equals(columnName)) return i;
            }
            return -1;
        }
        @Override public int getColumnIndexOrThrow(String columnName) {
            int i = getColumnIndex(columnName);
            if (i < 0) throw new IllegalArgumentException("Unknown column " + columnName);
            return i;
        }
        @Override public void registerContentObserver(android.database.ContentObserver o) {}
        @Override public void unregisterContentObserver(android.database.ContentObserver o) {}
        @Override public String getString(int column) {
            Book b = rows[pos];
            if (column == 13) {
                return remoteKeys == null ? null : remoteKeys[pos];
            }
            if (column == 14) {
                return remoteIds == null ? null : remoteIds[pos];
            }
            switch (column) {
                case 0: return String.valueOf(b.id);
                case 1: return b.path;
                case 2: return b.format;
                case 3: return b.title;
                case 4: return b.author;
                case 5: return b.publisher;
                case 6: return b.description;
                case 7: return b.series;
                case 8: return String.valueOf(b.sizeBytes);
                case 9: return b.exported ? "1" : "0";
                case 10: return b.metaDone ? "1" : "0";
                case 11: return b.metaFailed ? "1" : "0";
                case 12: return b.userEdited ? "1" : "0";
                default: return null;
            }
        }
        @Override public int getInt(int column) {
            String s = getString(column);
            return s == null ? 0 : Integer.parseInt(s);
        }
        @Override public long getLong(int column) {
            String s = getString(column);
            return s == null ? 0L : Long.parseLong(s);
        }
        @Override public void registerDataSetObserver(android.database.DataSetObserver o) {}
        @Override public void unregisterDataSetObserver(android.database.DataSetObserver o) {}
        @Override public void close() {}
    }

    private static BookAdapter adapterWithSync(Context app, String[] remoteKeys,
            String[] remoteIds, Book... books) {
        BookAdapter adapter = new BookAdapter(app, null);
        adapter.changeCursor(new SyncBooksCursor(remoteKeys, remoteIds, books));
        return adapter;
    }

    private static void assertSyncMarkOn(View v, String expectedDescription, int expectedMarkRes) {
        ImageView sync = (ImageView) v.findViewById(R.id.book_sync);
        assertNotNull("each row must carry book_sync", sync);
        assertEquals(View.VISIBLE, sync.getVisibility());
        assertEquals(expectedDescription,
                sync.getContentDescription() == null ? null : sync.getContentDescription().toString());
        assertNull(sync.getColorFilter());
        Drawable mark = sync.getDrawable();
        assertNotNull(mark);
        assertEquals(expectedMarkRes, shadowOf(mark).getCreatedFromResId());
        Drawable plate = sync.getBackground();
        if (expectedMarkRes == R.drawable.sync_mark_unsynced) {
            assertNotNull(plate);
            assertEquals(R.drawable.sync_mark_plate, shadowOf(plate).getCreatedFromResId());
        } else {
            assertNull("filled discs have no white plate", plate);
        }
    }

    private static BookAdapter adapterWith(Context app, Book... books) {
        return adapterWith(app, null, books);
    }

    private static BookAdapter adapterWith(Context app, BookAdapter.BookMenuActions actions,
            Book... books) {
        // The adapter is built with a null cursor first (like the activity does
        // before its first loader load) and then driven by changeCursor() — the same
        // path the CursorLoader uses. This also keeps the test off CursorAdapter's
        // constructor auto-requery, which would demand a real cursor window.
        BookAdapter adapter = new BookAdapter(app, null, actions);
        adapter.changeCursor(new BooksCursor(books));
        return adapter;
    }

    /** A {@link BookAdapter.BookMenuActions} that records which pick arrived. */
    private static final class RecordingActions implements BookAdapter.BookMenuActions {
        Book details;
        Book edited;
        Book saved;
        Book removed;
        Book tapped;
        @Override public void onDetails(Book book) { details = book; }
        @Override public void onEditMetadata(Book book) { edited = book; }
        @Override public void onSaveToServer(Book book) { saved = book; }
        @Override public void onRemove(Book book) { removed = book; }
        @Override public void onBookTapped(Book book) { tapped = book; }
    }

    @Test
    public void listModeBindsTitleFormatAndLetterBadge() {
        BookAdapter adapter = adapterWith(app, book("/sdcard/a.pdf", "PDF", "Alpha", "The Author"));

        View v = adapter.getView(0, null, new FrameLayout(app));

        assertEquals("Alpha", ((TextView) v.findViewById(R.id.book_title)).getText().toString());
        assertEquals("PDF", ((TextView) v.findViewById(R.id.book_format)).getText().toString());
        assertEquals("The Author", ((TextView) v.findViewById(R.id.book_subtitle)).getText().toString());

        // PDF cannot carry a cover: badge visible with the initial, cover gone.
        TextView initial = v.findViewById(R.id.book_initial);
        ImageView cover = v.findViewById(R.id.book_cover);
        assertEquals("A", initial.getText().toString());
        assertEquals(View.VISIBLE, initial.getVisibility());
        assertEquals(View.GONE, cover.getVisibility());
    }

    @Test
    public void listModeSubtitleFallsBackToPathAndUntitledToPlaceholder() {
        BookAdapter adapter = adapterWith(app,
                book("/sdcard/b.pdf", "PDF", "Beta", null),
                book("/sdcard/c.epub", "EPUB", null, "Ghost"));

        View v0 = adapter.getView(0, null, new FrameLayout(app));
        assertEquals("/sdcard/b.pdf",
                ((TextView) v0.findViewById(R.id.book_subtitle)).getText().toString());

        // An EPUB row kicks off an async cover load; only assert the synchronous text.
        View v1 = adapter.getView(1, null, new FrameLayout(app));
        assertEquals("(untitled)",
                ((TextView) v1.findViewById(R.id.book_title)).getText().toString());
        assertEquals("EPUB", ((TextView) v1.findViewById(R.id.book_format)).getText().toString());
    }

    @Test
    public void gridModeReinflatesListRowAndBack() {
        BookAdapter adapter = adapterWith(app, book("/sdcard/a.pdf", "PDF", "Alpha", null));
        FrameLayout parent = new FrameLayout(app);

        View listRow = adapter.getView(0, null, parent);
        assertEquals(BookAdapter.MODE_LIST, adapter.getMode());

        adapter.setMode(BookAdapter.MODE_GRID);
        View tile = adapter.getView(0, listRow, parent);
        assertNotSame("a list row must be re-inflated for grid mode", listRow, tile);
        // The tile is one unit: cover slot + format label at its corner + title below.
        assertNotNull(tile.findViewById(R.id.book_grid_cover));
        assertEquals("Alpha",
                ((TextView) tile.findViewById(R.id.book_grid_title)).getText().toString());
        assertEquals("PDF",
                ((TextView) tile.findViewById(R.id.book_grid_format)).getText().toString());
        // A PDF carries no cover, so the letter badge shows.
        assertEquals("A",
                ((TextView) tile.findViewById(R.id.book_grid_initial)).getText().toString());

        adapter.setMode(BookAdapter.MODE_LIST);
        View row2 = adapter.getView(0, tile, parent);
        assertNotSame("a grid tile must be re-inflated for list mode", tile, row2);
        assertNotNull(row2.findViewById(R.id.book_title));
        assertEquals("Alpha",
                ((TextView) row2.findViewById(R.id.book_title)).getText().toString());
    }

    @Test
    public void gridModeShowsBadgeForFormatsWithoutCover() {
        BookAdapter adapter = adapterWith(app, book("/sdcard/a.pdf", "PDF", "Alpha", null));
        adapter.setMode(BookAdapter.MODE_GRID);

        View tile = adapter.getView(0, null, new FrameLayout(app));

        ImageView cover = tile.findViewById(R.id.book_grid_cover);
        TextView initial = tile.findViewById(R.id.book_grid_initial);
        assertEquals(View.GONE, cover.getVisibility());
        assertEquals(View.VISIBLE, initial.getVisibility());
        assertEquals("A", initial.getText().toString());
    }

    @Test
    public void changeCursorWithNullEmptiesTheAdapter() {
        BookAdapter adapter = adapterWith(app, book("/sdcard/cover.epub", "EPUB", "Covered", null));
        assertEquals(1, adapter.getCount());

        adapter.changeCursor(null);
        assertEquals(0, adapter.getCount());
    }

    @Test
    public void getItemMapsCursorPositionToBook() {
        Book a = book("/sdcard/a.pdf", "PDF", "Alpha", null);
        Book b = book("/sdcard/b.epub", "EPUB", "Beta", "Ghost");
        BookAdapter adapter = adapterWith(app, a, b);

        assertEquals(1, adapter.getItemId(0));
        Book got = adapter.getItem(1);
        assertNotNull(got);
        assertEquals("/sdcard/b.epub", got.path);
        assertEquals("Beta", got.title);
    }

    // ------------------------------------------------------------------
    // pagination (a client-side window over the whole cursor)
    // ------------------------------------------------------------------

    @Test
    public void paginationServesOnePageAtATime() {
        BookAdapter adapter = adapterWith(app,
                book("/sdcard/1.txt", "TXT", "One", null),
                book("/sdcard/2.txt", "TXT", "Two", null),
                book("/sdcard/3.txt", "TXT", "Three", null),
                book("/sdcard/4.txt", "TXT", "Four", null),
                book("/sdcard/5.txt", "TXT", "Five", null),
                book("/sdcard/6.txt", "TXT", "Six", null),
                book("/sdcard/7.txt", "TXT", "Seven", null),
                book("/sdcard/8.txt", "TXT", "Eight", null));

        adapter.setPagination(true, 6, 0);
        assertTrue(adapter.isPaginationEnabled());
        assertEquals(2, adapter.getPageCount());
        assertEquals(0, adapter.getPage());
        assertEquals(6, adapter.getCount());
        assertEquals("One", adapter.getItem(0).title);
        assertEquals("Six", adapter.getItem(5).title);

        adapter.setPage(1);
        assertEquals(1, adapter.getPage());
        assertEquals(2, adapter.getCount());
        assertEquals("Seven", adapter.getItem(0).title);
        assertEquals("Eight", adapter.getItem(1).title);

        // Off again: the whole cursor is served.
        adapter.setPagination(false, 0, 0);
        assertFalse(adapter.isPaginationEnabled());
        assertEquals(8, adapter.getCount());
        assertEquals("One", adapter.getItem(0).title);
    }

    /** The page-2 position 0 must bind the 4th CURSOR row (the offset by the page
     *  start), not the 1st — the regression the windowing exists for. (Distinct _ids:
     *  the default book() helper gives every row id 1.) */
    @Test
    public void paginationBindsViewsToTheCursorRowOfTheCurrentPage() {
        BookAdapter adapter = adapterWith(app,
                book(1, "/sdcard/1.txt", "TXT", "One", null),
                book(2, "/sdcard/2.txt", "TXT", "Two", null),
                book(3, "/sdcard/3.txt", "TXT", "Three", null),
                book(4, "/sdcard/4.txt", "TXT", "Four", null));

        adapter.setPagination(true, 3, 1);
        assertEquals(1, adapter.getCount());

        View v = adapter.getView(0, null, new FrameLayout(app));
        assertEquals("the page-2 row must bind the 4th cursor row",
                "Four", ((TextView) v.findViewById(R.id.book_title)).getText().toString());
        assertEquals(4, adapter.getItemId(0));
    }

    @Test
    public void paginationClampsThePageToTheLastExistingOne() {
        BookAdapter adapter = adapterWith(app,
                book("/sdcard/1.txt", "TXT", "One", null),
                book("/sdcard/2.txt", "TXT", "Two", null),
                book("/sdcard/3.txt", "TXT", "Three", null),
                book("/sdcard/4.txt", "TXT", "Four", null));

        // Only 2 pages exist (3 + 1) — page 9 walks back to the last one.
        adapter.setPagination(true, 3, 9);
        assertEquals(1, adapter.getPage());
        assertEquals(1, adapter.getCount());
        assertEquals("Four", adapter.getItem(0).title);

        // A cursor that shrinks past the current page walks it back to 0.
        adapter.changeCursor(new BooksCursor(book("/sdcard/1.txt", "TXT", "One", null)));
        assertEquals(0, adapter.getPage());
        assertEquals(1, adapter.getCount());
        assertEquals("One", adapter.getItem(0).title);
    }

    /** A shrunk cursor must not only walk the page back — the dataset callback
     *  that changeCursor fires (which the screen's pager bar listens to) must
     *  ALREADY see the clamped page. Without the clamp-before-swap, the callback
     *  would carry the stale page and the strip would briefly read "2 / 1".
     *  (On API 19 a non-null swap goes through CursorAdapter.swapCursor's
     *  notifyDataSetChanged — i.e. onChanged; only changeCursor(null) fires
     *  onInvalidated — so the probe listens to onChanged.) */
    @Test
    public void changeCursorFiresDatasetCallbacksWithTheClampedPage() {
        BookAdapter adapter = adapterWith(app,
                book("/sdcard/1.txt", "TXT", "One", null),
                book("/sdcard/2.txt", "TXT", "Two", null),
                book("/sdcard/3.txt", "TXT", "Three", null),
                book("/sdcard/4.txt", "TXT", "Four", null));

        adapter.setPagination(true, 3, 1); // 2 pages; the second holds one row
        assertEquals(1, adapter.getPage());

        final int[] pageOnChanged = {-1};
        adapter.registerDataSetObserver(new android.database.DataSetObserver() {
            @Override public void onChanged() {
                pageOnChanged[0] = adapter.getPage();
            }
        });

        // The catalog shrinks to a single row: the current page (1) no longer exists.
        adapter.changeCursor(new BooksCursor(book("/sdcard/1.txt", "TXT", "One", null)));

        assertEquals("the page must walk back to 0", 0, adapter.getPage());
        assertEquals(1, adapter.getCount());
        assertEquals("the callback the pager bar listens to must see the CLAMPED page",
                0, pageOnChanged[0]);
    }

    @Test
    public void paginationOverAnEmptyCursorShowsNoPages() {
        BookAdapter adapter = new BookAdapter(app, null);
        adapter.changeCursor(new BooksCursor());
        adapter.setPagination(true, 6, 0);
        assertEquals(0, adapter.getCount());
        assertEquals(0, adapter.getPageCount());
        assertEquals(0, adapter.getPage());
    }

    // ------------------------------------------------------------------
    // per-book kebab (Details / Edit metadata / Remove)
    // ------------------------------------------------------------------

    @Test
    public void kebabIsPresentAndClickableInListRowsAndGridTiles() {
        BookAdapter adapter = adapterWith(app, new RecordingActions(),
                book("/sdcard/a.pdf", "PDF", "Alpha", null));
        FrameLayout parent = new FrameLayout(app);

        View listRow = adapter.getView(0, null, parent);
        View kebabInList = listRow.findViewById(R.id.book_more);
        assertNotNull("the list row must carry the kebab button", kebabInList);
        assertTrue("the kebab must be clickable", kebabInList.isClickable());

        adapter.setMode(BookAdapter.MODE_GRID);
        View tile = adapter.getView(0, listRow, parent);
        View kebabInTile = tile.findViewById(R.id.book_more);
        assertNotNull("the grid tile must carry the kebab button", kebabInTile);
        assertTrue("the kebab must be clickable", kebabInTile.isClickable());
    }

    @Test
    public void kebabClickOpensThePerBookMenu() {
        BookAdapter adapter = adapterWith(app, new RecordingActions(),
                book("/sdcard/a.pdf", "PDF", "Alpha", null));
        View row = adapter.getView(0, null, new FrameLayout(app));
        View kebab = row.findViewById(R.id.book_more);

        assertNull("no menu shown yet", adapter.getLastPopupMenu());
        kebab.performClick();

        assertNotNull("the kebab click must open the menu", adapter.getLastPopupMenu());
    }

    @Test
    public void kebabMenuOffersDetailsEditAndRemoveAndDispatchesToActions() {
        Book b = book("/sdcard/a.pdf", "PDF", "Alpha", null);
        RecordingActions rec = new RecordingActions();
        BookAdapter adapter = adapterWith(app, rec, b);
        View row = adapter.getView(0, null, new FrameLayout(app));
        View kebab = row.findViewById(R.id.book_more);

        PopupMenu menu = adapter.showBookMenu(kebab, b);

        assertEquals("Details",
                menu.getMenu().findItem(R.id.book_menu_details).getTitle().toString());
        assertEquals("Edit metadata",
                menu.getMenu().findItem(R.id.book_menu_edit).getTitle().toString());
        assertEquals("Save to server",
                menu.getMenu().findItem(R.id.book_menu_save).getTitle().toString());
        assertEquals("Remove",
                menu.getMenu().findItem(R.id.book_menu_remove).getTitle().toString());

        // The framework MenuItem has no public click method — drive the pick through
        // Menu.performIdentifierAction, the same path a popup item tap goes through.
        menu.getMenu().performIdentifierAction(R.id.book_menu_details, 0);
        menu.getMenu().performIdentifierAction(R.id.book_menu_edit, 0);
        menu.getMenu().performIdentifierAction(R.id.book_menu_save, 0);
        menu.getMenu().performIdentifierAction(R.id.book_menu_remove, 0);

        assertEquals(b, rec.details);
        assertEquals(b, rec.edited);
        assertEquals(b, rec.saved);
        assertEquals(b, rec.removed);
    }

    @Test
    public void kebabMenuPicksAreDroppedSilentlyWithoutAnActionsListener() {
        // The 2-arg constructor (no actions wired) must not crash on a menu pick —
        // the pick is simply dropped, not NPE'd.
        Book b = book("/sdcard/a.pdf", "PDF", "Alpha", null);
        BookAdapter adapter = new BookAdapter(app, null);
        adapter.changeCursor(new BooksCursor(b));
        View row = adapter.getView(0, null, new FrameLayout(app));
        View kebab = row.findViewById(R.id.book_more);

        adapter.showBookMenu(kebab, b)
                .getMenu().performIdentifierAction(R.id.book_menu_remove, 0);
    }

    // ------------------------------------------------------------------
    // catalog sync mark (list + grid)
    // ------------------------------------------------------------------

    @Test
    public void syncMarkShowsPresentAbsentAndUnsyncedInListAndGrid() {
        clearRemoteIndexSeen();
        Book row = book("/sdcard/a.epub", "EPUB", "Alpha", null);
        FrameLayout parent = new FrameLayout(app);

        // present: non-empty remote_key
        BookAdapter present = adapterWithSync(app,
                new String[]{"e9.epub"}, new String[]{null}, row);
        View listPresent = present.getView(0, null, parent);
        assertSyncMarkOn(listPresent, SYNC_PRESENT, R.drawable.sync_mark_present);
        present.setMode(BookAdapter.MODE_GRID);
        View gridPresent = present.getView(0, listPresent, parent);
        assertSyncMarkOn(gridPresent, SYNC_PRESENT, R.drawable.sync_mark_present);

        // absent: remote_id without key
        BookAdapter absent = adapterWithSync(app,
                new String[]{null}, new String[]{"11111111-1111-4111-8111-111111111111"}, row);
        View listAbsent = absent.getView(0, null, parent);
        assertSyncMarkOn(listAbsent, SYNC_ABSENT, R.drawable.sync_mark_absent);
        absent.setMode(BookAdapter.MODE_GRID);
        View gridAbsent = absent.getView(0, listAbsent, parent);
        assertSyncMarkOn(gridAbsent, SYNC_ABSENT, R.drawable.sync_mark_absent);

        // absent: index seen, no key or id
        app.getSharedPreferences(Catalog.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(Catalog.PREF_REMOTE_INDEX_SEEN, true).commit();
        BookAdapter indexAbsent = adapterWithSync(app,
                new String[]{null}, new String[]{null}, row);
        View listIndexAbsent = indexAbsent.getView(0, null, parent);
        assertSyncMarkOn(listIndexAbsent, SYNC_ABSENT, R.drawable.sync_mark_absent);
        indexAbsent.setMode(BookAdapter.MODE_GRID);
        View gridIndexAbsent = indexAbsent.getView(0, listIndexAbsent, parent);
        assertSyncMarkOn(gridIndexAbsent, SYNC_ABSENT, R.drawable.sync_mark_absent);

        clearRemoteIndexSeen();
        // unsynced: no key, no id, index not seen
        BookAdapter unsynced = adapterWithSync(app,
                new String[]{null}, new String[]{null}, row);
        View listUnsynced = unsynced.getView(0, null, parent);
        assertSyncMarkOn(listUnsynced, SYNC_UNSYNCED, R.drawable.sync_mark_unsynced);
        unsynced.setMode(BookAdapter.MODE_GRID);
        View gridUnsynced = unsynced.getView(0, listUnsynced, parent);
        assertSyncMarkOn(gridUnsynced, SYNC_UNSYNCED, R.drawable.sync_mark_unsynced);
    }

    @Test
    public void syncMarkUsesShapeResourcesNotColorAcrossBothModes() {
        clearRemoteIndexSeen();
        Book row = book("/sdcard/a.epub", "EPUB", "Alpha", null);
        FrameLayout parent = new FrameLayout(app);
        BookAdapter adapter = adapterWithSync(app,
                new String[]{"e9.epub"}, new String[]{null}, row);

        assertNotEquals(R.drawable.sync_mark_present, R.drawable.sync_mark_absent);
        assertNotEquals(R.drawable.sync_mark_present, R.drawable.sync_mark_unsynced);
        assertNotEquals(R.drawable.sync_mark_absent, R.drawable.sync_mark_unsynced);
        assertNotEquals(SyncStatus.markRes(SyncStatus.PRESENT),
                SyncStatus.markRes(SyncStatus.ABSENT));
        assertNotEquals(SyncStatus.markRes(SyncStatus.PRESENT),
                SyncStatus.markRes(SyncStatus.UNSYNCED));
        assertNotEquals(SyncStatus.markRes(SyncStatus.ABSENT),
                SyncStatus.markRes(SyncStatus.UNSYNCED));

        View listRow = adapter.getView(0, null, parent);
        ImageView syncList = (ImageView) listRow.findViewById(R.id.book_sync);
        assertNotNull(syncList);
        assertNull(syncList.getColorFilter());
        assertNull("a present disc has no white plate", syncList.getBackground());

        adapter.setMode(BookAdapter.MODE_GRID);
        View tile = adapter.getView(0, listRow, parent);
        ImageView syncGrid = (ImageView) tile.findViewById(R.id.book_sync);
        assertNotNull(syncGrid);
        assertNull(syncGrid.getColorFilter());
        assertNull("a present disc has no white plate", syncGrid.getBackground());
    }

    @Test
    public void recycledRowRebindsSyncMarkWhenRemoteKeyClears() {
        clearRemoteIndexSeen();
        Book row = book("/sdcard/a.epub", "EPUB", "Alpha", null);
        FrameLayout parent = new FrameLayout(app);
        BookAdapter adapter = adapterWithSync(app,
                new String[]{"e9.epub"}, new String[]{null}, row);

        View listRow = adapter.getView(0, null, parent);
        assertSyncMarkOn(listRow, SYNC_PRESENT, R.drawable.sync_mark_present);

        adapter.changeCursor(new SyncBooksCursor(
                new String[]{""}, new String[]{null}, row));
        View rebound = adapter.getView(0, listRow, parent);
        assertSyncMarkOn(rebound, SYNC_UNSYNCED, R.drawable.sync_mark_unsynced);

        adapter.setMode(BookAdapter.MODE_GRID);
        View tile = adapter.getView(0, rebound, parent);
        assertSyncMarkOn(tile, SYNC_UNSYNCED, R.drawable.sync_mark_unsynced);
    }

    @Test
    public void paginationServesDifferentSyncMarksOnEachPage() {
        clearRemoteIndexSeen();
        Book a = book(1, "/sdcard/1.epub", "EPUB", "One", null);
        Book b = book(2, "/sdcard/2.epub", "EPUB", "Two", null);
        BookAdapter adapter = adapterWithSync(app,
                new String[]{null, "e9.epub"}, new String[]{null, null}, a, b);
        adapter.setPagination(true, 1, 0);
        FrameLayout parent = new FrameLayout(app);

        View page0 = adapter.getView(0, null, parent);
        assertSyncMarkOn(page0, SYNC_UNSYNCED, R.drawable.sync_mark_unsynced);

        adapter.setPage(1);
        View page1 = adapter.getView(0, null, parent);
        assertSyncMarkOn(page1, SYNC_PRESENT, R.drawable.sync_mark_present);
    }

    @Test
    public void syncMarkIsNotClickableInListRowsAndGridTiles() {
        clearRemoteIndexSeen();
        BookAdapter adapter = adapterWithSync(app,
                new String[]{null}, new String[]{null},
                book("/sdcard/a.epub", "EPUB", "Alpha", null));
        FrameLayout parent = new FrameLayout(app);

        View listRow = adapter.getView(0, null, parent);
        ImageView syncList = listRow.findViewById(R.id.book_sync);
        assertNotNull(syncList);
        assertFalse("sync mark must not steal taps", syncList.isClickable());

        adapter.setMode(BookAdapter.MODE_GRID);
        View tile = adapter.getView(0, listRow, parent);
        ImageView syncGrid = tile.findViewById(R.id.book_sync);
        assertNotNull(syncGrid);
        assertFalse("sync mark must not steal taps", syncGrid.isClickable());
    }
}
