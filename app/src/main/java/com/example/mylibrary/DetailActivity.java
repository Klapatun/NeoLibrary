package com.example.mylibrary;

import android.app.ActionBar;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.AsyncTask;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.meta.CoverExtractor;
import com.example.mylibrary.meta.MetaEnricher;
import com.example.mylibrary.model.Book;
import com.example.mylibrary.util.CoverLoader;
import com.example.mylibrary.util.EditionOpen;
import com.example.mylibrary.util.FileLocator;
import com.example.mylibrary.util.LocateResult;

import java.lang.ref.WeakReference;
import java.util.List;

/**
 * Shows a single book's details and offers to open it in Neo Reader.
 *
 * <p>The Edit metadata button on this screen opens {@link EditMetaActivity} with
 * the current book ({@code EXTRA_BOOK}). The same action stays in the per-book
 * kebab menu of the main screen ({@code BookAdapter} popup). Removing the book
 * from the library stays in that kebab.</p>
 */
public class DetailActivity extends Activity {

    public static final String EXTRA_BOOK_ID = "extra_book_id";

    private BookDatabase db;
    private Catalog catalog;
    private Book book;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_detail);

        // The app context, not the Activity's: the database is process-wide state,
        // and the in-flight enrichment task holds it — it must not pin the Activity.
        db = new BookDatabase(getApplicationContext());
        catalog = new Catalog(getApplicationContext(), db);
        long id = getIntent().getLongExtra(EXTRA_BOOK_ID, -1);
        book = db.getById(id);
        if (book == null) {
            finish();
            return;
        }

        // Holo up caret: one finish() of this screen. No parentActivityName —
        // hierarchical up would not match the real back stack.
        ActionBar bar = getActionBar();
        if (bar != null) {
            bar.setDisplayHomeAsUpEnabled(true);
            bar.setHomeActionContentDescription(R.string.navigate_back);
        }

        ((TextView) findViewById(R.id.detail_file)).setText(book.path);
        showBook(book);
        updateMissingMark(book);

        // Full-format cover (no circular crop) with the letter badge as fallback; same
        // mechanism as the list rows, square variant.
        TextView initial = (TextView) findViewById(R.id.detail_initial);
        ImageView cover = (ImageView) findViewById(R.id.detail_cover);
        initial.setText(book.initial());
        if (CoverExtractor.canHaveCover(book.format)) {
            cover.setVisibility(View.VISIBLE);
            initial.setVisibility(View.INVISIBLE);
            CoverLoader.load(book, cover, initial, CoverLoader.Shape.SQUARE);
        } else {
            cover.setVisibility(View.GONE);
            initial.setVisibility(View.VISIBLE);
        }

        if (!book.metaDone) {
            // Fast path: the background stage may not have reached this book yet.
            // enrichOne runs off the UI thread. If this id is already being parsed,
            // there is no second read — the task waits for that result and re-reads
            // the row. onResume still does not start another EnrichTask.
            new EnrichTask(this, book).execute();
        }

        ((Button) findViewById(R.id.btn_edit_meta)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent i = new Intent(DetailActivity.this, EditMetaActivity.class);
                i.putExtra(EditMetaActivity.EXTRA_BOOK, book);
                startActivity(i);
            }
        });

        ((Button) findViewById(R.id.btn_open)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openBook(); }
        });
    }

    /** Up caret closes this screen only. System Back stays the framework
     *  {@code finish()} — {@code onBackPressed} is not overridden. */
    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    /** Re-read the catalog row after the editor (or any other pause). A user edit
     *  of EPUB/FB2 can change {@code files.path}. No second {@link EnrichTask}:
     *  the fast path starts only from {@link #onCreate}. Cover and the letter
     *  badge are left as {@code onCreate} set them — {@link #showBook} does not
     *  write them. */
    @Override
    protected void onResume() {
        super.onResume();
        if (book == null) return;
        Book fresh = db.getById(book.id);
        if (fresh == null) {
            finish();
            return;
        }
        book = fresh;
        showBook(book);
        updateMissingMark(book);
    }

    private void openBook() {
        // One edition goes through the locator. Several ask for a format first.
        // A remote edition with no file asks to download. markRead stays here,
        // and only after the viewer starts.
        EditionOpen.openWork(this, db, catalog, book.id, new EditionOpen.Launch() {
            @Override public void onLaunched(long workId) {
                catalog.markRead(workId);
            }
        });
    }

    /** Refreshes the on-screen title, author and the "other" block from a book.
     *  Genre is always shown: the parsed value, or an em dash when metadata
     *  parsing found none. */
    private void showBook(Book b) {
        ((TextView) findViewById(R.id.detail_title)).setText(nz(b.title));
        ((TextView) findViewById(R.id.detail_author)).setText(nz(b.author));

        StringBuilder other = new StringBuilder();
        if (b.format != null) other.append("Format: ").append(b.format).append("\n");
        other.append("Genre: ").append(formatGenres(b.genres)).append("\n");
        if (b.publisher != null && b.publisher.length() > 0)
            other.append("Publisher: ").append(b.publisher).append("\n");
        other.append("Size: ").append(humanSize(b.sizeBytes)).append("\n");
        if (b.description != null && b.description.length() > 0)
            other.append("\n").append(b.description);
        ((TextView) findViewById(R.id.detail_other)).setText(other.toString());
        showSyncStatus(b);
    }

    /**
     * Server status of the edition this screen is showing (matched by format).
     * A non-empty {@code remote_key} means the file exists on the server.
     * A known work with no key, or a local book after an index has been applied,
     * means the file is not on the server. Before that first successful index,
     * a local book is not synchronized yet — the index is not matched by title.
     */
    private void showSyncStatus(Book b) {
        TextView sync = (TextView) findViewById(R.id.detail_sync);
        String remoteKey = remoteKeyOfShownEdition(b);
        if (remoteKey != null && remoteKey.length() > 0) {
            sync.setText(R.string.sync_status_present);
            sync.setTextColor(0xFF1B7A3A);
            return;
        }
        String remoteId = db.remoteIdOf(b.id);
        boolean knownOnServer = remoteId != null || catalog.hasSeenRemoteIndex();
        if (knownOnServer) {
            sync.setText(R.string.sync_status_absent);
            sync.setTextColor(0xFFE74C3C);
        } else {
            sync.setText(R.string.sync_status_unsynced);
            sync.setTextColor(0xFF909090);
        }
    }

    /** {@code remote_key} of the edition {@code getById} showed, or null. */
    private String remoteKeyOfShownEdition(Book b) {
        List<BookDatabase.FileEdition> editions = db.listFileEditions(b.id);
        BookDatabase.FileEdition match = null;
        for (int i = 0; i < editions.size(); i++) {
            BookDatabase.FileEdition edition = editions.get(i);
            if (b.format != null && b.format.equals(edition.format)) {
                match = edition;
                break;
            }
        }
        if (match == null && !editions.isEmpty()) match = editions.get(0);
        if (match == null || match.remoteKey == null || match.remoteKey.length() == 0) {
            return null;
        }
        return match.remoteKey;
    }

    /** Shows {@code detail_missing} only when {@link FileLocator#locateWork} is
     *  {@link LocateResult#ABSENT}. Ready, downloading, and failed stay gone.
     *  Does not write the catalog or the cover cache. */
    private void updateMissingMark(Book b) {
        if (b == null || isFinishing()) return;
        LocateResult located = FileLocator.locateWork(db, b.id);
        View missing = findViewById(R.id.detail_missing);
        if (located.status == LocateResult.ABSENT) {
            missing.setVisibility(View.VISIBLE);
        } else {
            missing.setVisibility(View.GONE);
        }
    }

    /** The fast-path enrichment task. A STATIC nested class on purpose: an anonymous
     *  inner class would carry a synthetic strong reference to the Activity (javac
     *  emits it for every anonymous class inside an instance method, used or not),
     *  and the parse can run up to the enricher's per-file budget (2 minutes).
     *  Holds the app context for the work and the Activity weakly for the update. */
    private static final class EnrichTask extends AsyncTask<Void, Void, Book> {
        private final Context appContext;
        private final BookDatabase db;
        private final Book target;
        private final WeakReference<DetailActivity> self;

        EnrichTask(DetailActivity host, Book target) {
            this.appContext = host.getApplicationContext();
            this.db = host.db; // safe: it holds the app context
            this.target = target;
            this.self = new WeakReference<DetailActivity>(host);
        }

        @Override protected Book doInBackground(Void... v) {
            MetaEnricher.enrichOne(appContext, db, target);
            return db.getById(target.id);
        }

        @Override protected void onPostExecute(Book fresh) {
            DetailActivity a = self.get();
            if (a == null || a.isFinishing() || fresh == null) return;
            a.book = fresh;
            a.showBook(fresh);
            a.updateMissingMark(fresh);
        }
    }

    private static String nz(String s) {
        return (s == null || s.length() == 0) ? "—" : s;
    }

    private static String formatGenres(java.util.ArrayList<String> genres) {
        if (genres == null || genres.isEmpty()) return "—";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < genres.size(); i++) {
            if (i > 0) sb.append(", ");
            String g = genres.get(i);
            if (g != null) sb.append(g);
        }
        return sb.length() == 0 ? "—" : sb.toString();
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
