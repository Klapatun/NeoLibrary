package com.example.mylibrary.db;

import android.content.Context;

import com.example.mylibrary.meta.MetaData;
import com.example.mylibrary.model.Book;

import java.util.List;
import java.util.Set;

/**
 * The single write facade for the library catalog. Screens and {@link
 * com.example.mylibrary.meta.MetaEnricher} persist changes only through this class;
 * each successful write announces on both {@link BookProvider#CONTENT_URI} and
 * {@link BookProvider#RECENT_URI}. Reads stay on {@link BookDatabase}.
 */
public final class Catalog {

    /** Same file as {@code MainActivity}'s view mode. This key records that a
     *  whole index payload was applied, so a local book with no {@code remote_id}
     *  can be shown as absent from the server rather than not yet synchronized. */
    public static final String PREFS_NAME = "library_prefs";
    public static final String PREF_REMOTE_INDEX_SEEN = "remote_index_seen";

    private final Context context;
    private final BookDatabase db;

    public Catalog(Context context, BookDatabase db) {
        this.context = context.getApplicationContext();
        this.db = db;
    }

    public void saveScanBatch(List<Book> books) {
        db.upsertBasicBatch(books);
        BookProvider.notifyChangeAll(context);
    }

    public void removeMissing(String root, Set<String> foundPaths) {
        db.removeMissingUnderRoot(root, foundPaths);
        BookProvider.notifyChangeAll(context);
    }

    public void importFile(Book skeleton, boolean alreadyInCatalog, long existingWorkId) {
        if (existingWorkId >= 0) {
            skeleton.id = existingWorkId;
        }
        db.importSkeleton(skeleton, alreadyInCatalog);
        BookProvider.notifyChangeAll(context);
    }

    public void saveUserEdit(Book book) {
        db.saveUserEdit(book);
        BookProvider.notifyChangeAll(context);
    }

    /**
     * User edit that also retargets the existing file row. One
     * {@link BookProvider#notifyChangeAll} when the update commits; silence
     * when it does not (no insert).
     */
    public boolean saveUserEditAtNewPath(Book book, String newPath) {
        if (!db.saveUserEditAtNewPath(book, newPath)) return false;
        BookProvider.notifyChangeAll(context);
        return true;
    }

    public void markRead(long workId) {
        db.markRead(workId);
        BookProvider.notifyChangeAll(context);
    }

    public void deleteByPath(String path) {
        db.deleteByPath(path);
        BookProvider.notifyChangeAll(context);
    }

    public void clear() {
        db.clear();
        BookProvider.notifyChangeAll(context);
    }

    public void applyEnrichmentBatch(List<BookDatabase.MetaUpdate> updates) {
        db.updateMetadataBatch(updates);
        BookProvider.notifyChangeAll(context);
    }

    /**
     * Persists a metadata batch without notifying. The enricher worker pairs this with
     * throttled {@link #announceChangeAll()} calls so in-loop announces stay bounded.
     */
    public void persistEnrichmentBatch(List<BookDatabase.MetaUpdate> updates) {
        db.updateMetadataBatch(updates);
    }

    public void applyEnrichmentOne(long workId, MetaData md, boolean fileReadable) {
        db.updateMetadata(workId, md, fileReadable);
        BookProvider.notifyChangeAll(context);
    }

    public void markMetaFailed(long workId) {
        db.markMetaFailed(workId);
        BookProvider.notifyChangeAll(context);
    }

    /** Flags a timed-out parse without notifying (the enricher batch loop announces). */
    public void persistMetaFailed(long workId) {
        db.markMetaFailed(workId);
    }

    /** Announces catalog changes on both URIs (used by the throttled enricher loop). */
    public void announceChangeAll() {
        BookProvider.notifyChangeAll(context);
    }

    /** Read side of the index cursor. {@code -1} when no work has a remote id. */
    public long maxRemoteRevision() {
        return db.maxRemoteRevision();
    }

    /**
     * Applies a whole index payload, then announces once. Does not notify per
     * work. A failure inside the database write throws and does not announce,
     * so the caller can leave the cursor where it was.
     */
    public void applyRemoteIndex(List<BookDatabase.RemoteWork> works) {
        db.applyRemoteIndex(works);
        if (works != null) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(PREF_REMOTE_INDEX_SEEN, true).apply();
        }
        BookProvider.notifyChangeAll(context);
    }

    /**
     * Writes the server id, revision, and this format's key onto the existing
     * row. One announce when that write commits. Does not insert a work, does
     * not set {@code remote_index_seen}, and does not call
     * {@link #applyRemoteIndex}.
     */
    public boolean attachUploadedEdition(long workId, String format,
            BookDatabase.RemoteWork work) {
        if (!db.attachUploadedEdition(workId, format, work)) return false;
        BookProvider.notifyChangeAll(context);
        return true;
    }

    /** True after a successful {@link #applyRemoteIndex} of a real payload,
     *  including an empty one. A dropped or non-2xx receive does not call that
     *  method, so it stays false. */
    public boolean hasSeenRemoteIndex() {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_REMOTE_INDEX_SEEN, false);
    }

    /**
     * Marks one edition {@code downloading}. Only {@code availability} changes.
     * Returns false when that edition is already downloading (or gone), and
     * then nothing is announced.
     */
    public boolean markEditionDownloading(long fileId) {
        if (!db.markEditionDownloading(fileId)) return false;
        BookProvider.notifyChangeAll(context);
        return true;
    }

    /** Marks one edition {@code failed}. Does not change {@code path}. */
    public void markEditionFailed(long fileId) {
        if (!db.markEditionFailed(fileId)) return;
        BookProvider.notifyChangeAll(context);
    }

    /**
     * Records the file that a download just finished. Writes {@code path} and
     * {@code availability=local} and nothing else.
     */
    public void markEditionLocal(long fileId, String path) {
        if (!db.markEditionLocal(fileId, path)) return;
        BookProvider.notifyChangeAll(context);
    }
}
