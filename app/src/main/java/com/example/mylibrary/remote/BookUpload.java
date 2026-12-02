package com.example.mylibrary.remote;

import android.os.Handler;
import android.os.Looper;

import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.model.Book;
import com.example.mylibrary.scan.Formats;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Sends one catalog row's file to the library server. A second {@link #start}
 * while the first has not finished does nothing. Does not change
 * {@code availability} or {@code remote_index_seen}, and does not send
 * {@code last_read}.
 */
public final class BookUpload {

    public static final int SAVED = 1;
    public static final int FAILED = 2;
    public static final int ALREADY = 3;
    public static final int MISSING = 4;
    public static final int BUSY = 5;
    public static final int UNCONFIGURED = 6;

    /** Told the outcome. Held weakly: a dead screen still keeps a finished write. */
    public interface Listener {
        void onResult(int outcome);
    }

    private static final Object GATE = new Object();
    private static boolean uploadRunning;

    private BookUpload() {}

    /**
     * Starts one upload of {@code row} (the menu book's {@code path} and
     * {@code format}). Text and genres come from {@code db.getById}. Outcomes
     * that need no socket are delivered on the caller when that caller is the
     * main thread. {@code SAVED} and {@code FAILED} are delivered on the main
     * looper after the {@code book-upload} thread finishes.
     */
    public static void start(Catalog catalog, BookDatabase db, Book row, Listener listener) {
        final WeakReference<Listener> ref = new WeakReference<Listener>(listener);
        synchronized (GATE) {
            if (uploadRunning) {
                deliver(ref, BUSY);
                return;
            }
        }
        if (catalog == null || db == null || row == null) {
            deliver(ref, FAILED);
            return;
        }
        Book stored = db.getById(row.id);
        if (stored == null) {
            deliver(ref, FAILED);
            return;
        }
        if (hasKey(db, row.id, row.format)) {
            deliver(ref, ALREADY);
            return;
        }
        if (row.path == null || row.path.length() == 0) {
            deliver(ref, MISSING);
            return;
        }
        final File file = new File(row.path);
        if (!file.isFile()) {
            deliver(ref, MISSING);
            return;
        }
        final String partName = partFileName(file.getName());
        String detected = Formats.formatOf(partName);
        if (detected == null || !detected.equals(row.format)) {
            deliver(ref, MISSING);
            return;
        }
        if (LibraryClient.uploadSource == null && !LibraryClient.isConfigured()) {
            deliver(ref, UNCONFIGURED);
            return;
        }
        final String remoteId = db.remoteIdOf(row.id);
        final String apiPath = remoteId == null
                ? "/works"
                : "/works/" + remoteId + "/editions";
        final String[][] parts = remoteId == null ? textParts(stored) : null;
        final long workId = row.id;
        final String format = row.format;
        final Catalog catalogFinal = catalog;
        synchronized (GATE) {
            if (uploadRunning) {
                deliver(ref, BUSY);
                return;
            }
            uploadRunning = true;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                int outcome = FAILED;
                try {
                    outcome = uploadAndAttach(catalogFinal, apiPath, file, partName,
                            parts, workId, format);
                } catch (Exception ignored) {
                    outcome = FAILED;
                } finally {
                    synchronized (GATE) {
                        uploadRunning = false;
                    }
                }
                deliver(ref, outcome);
            }
        }, "book-upload").start();
    }

    /** Drops the in-flight flag so a later test does not see {@link #BUSY}. */
    static void resetForTest() {
        synchronized (GATE) {
            uploadRunning = false;
        }
    }

    private static int uploadAndAttach(Catalog catalog, String apiPath, File file,
            String partName, String[][] parts, long workId, String format)
            throws IOException, JSONException {
        BookDatabase.RemoteWork work = LibraryClient.upload(apiPath, file, partName, parts);
        if (work == null) return FAILED;
        if (!catalog.attachUploadedEdition(workId, format, work)) return FAILED;
        return SAVED;
    }

    private static boolean hasKey(BookDatabase db, long workId, String format) {
        if (format == null) return false;
        List<BookDatabase.FileEdition> editions = db.listFileEditions(workId);
        for (int i = 0; i < editions.size(); i++) {
            BookDatabase.FileEdition edition = editions.get(i);
            if (edition == null || !format.equals(edition.format)) continue;
            return edition.remoteKey != null && edition.remoteKey.length() > 0;
        }
        return false;
    }

    /**
     * {@link File#getName()} when it is printable ASCII without a quote, a
     * backslash, or a newline. Otherwise {@code book} plus {@code .fb2.zip}
     * when the lower-case name ends that way, else the tail from the last dot.
     */
    private static String partFileName(String name) {
        if (name != null && printableAsciiName(name)) return name;
        if (name == null) return "book";
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".fb2.zip")) return "book.fb2.zip";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot >= name.length() - 1) return "book";
        return "book" + name.substring(dot);
    }

    private static boolean printableAsciiName(String name) {
        if (name.length() == 0) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c > 0x7E) return false;
            if (c == '"' || c == '\\' || c == '\n') return false;
        }
        return true;
    }

    /** Non-empty text fields, then genres in catalog order. No {@code last_read}. */
    private static String[][] textParts(Book stored) {
        ArrayList<String[]> rows = new ArrayList<String[]>();
        addText(rows, "title", stored.title);
        addText(rows, "author", stored.author);
        addText(rows, "publisher", stored.publisher);
        addText(rows, "description", stored.description);
        addText(rows, "series", stored.series);
        if (stored.genres != null) {
            for (int i = 0; i < stored.genres.size(); i++) {
                String genre = stored.genres.get(i);
                if (genre != null && genre.length() > 0) {
                    rows.add(new String[] {"genres", genre});
                }
            }
        }
        if (rows.isEmpty()) return null;
        String[][] parts = new String[rows.size()][];
        for (int i = 0; i < rows.size(); i++) parts[i] = rows.get(i);
        return parts;
    }

    private static void addText(ArrayList<String[]> rows, String name, String value) {
        if (value == null || value.length() == 0) return;
        rows.add(new String[] {name, value});
    }

    private static void deliver(final WeakReference<Listener> ref, final int outcome) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            notifyListener(ref, outcome);
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                notifyListener(ref, outcome);
            }
        });
    }

    private static void notifyListener(WeakReference<Listener> ref, int outcome) {
        Listener listener = ref.get();
        if (listener != null) listener.onResult(outcome);
    }
}
