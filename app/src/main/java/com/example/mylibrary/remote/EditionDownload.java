package com.example.mylibrary.remote;

import android.content.Context;
import android.util.Log;

import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.meta.MetaEnricher;
import com.example.mylibrary.model.Book;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Downloads one edition's bytes into {@code getExternalFilesDir("books")}
 * under the remote key's own name. The index receive does not call this.
 * A second start while {@code availability} is {@code downloading} does nothing.
 */
public final class EditionDownload {

    private static final String TAG = "EditionDownload";

    /**
     * Test seam for the file bytes. When set, no socket is opened. Throw
     * {@link java.io.FileNotFoundException} for a 404 and {@link IOException}
     * for a dropped transfer.
     */
    public interface ByteSource {
        byte[] read(String remoteKey) throws IOException;
    }

    static volatile ByteSource byteSource;

    private EditionDownload() {}

    /**
     * Sets {@code downloading} and fetches the file off the UI thread.
     *
     * @return false when this call did not start a download
     */
    public static boolean start(Context context, final Catalog catalog,
                                final BookDatabase db, final long fileId) {
        if (context == null || catalog == null || db == null) return false;
        BookDatabase.FileEdition edition = db.getFileEdition(fileId);
        if (edition == null || !LibraryClient.isSafeRemoteKey(edition.remoteKey)) {
            return false;
        }
        if (!catalog.markEditionDownloading(fileId)) return false;
        final Context app = context.getApplicationContext();
        final String remoteKey = edition.remoteKey;
        final String format = edition.format;
        new Thread(new Runnable() {
            @Override public void run() {
                runDownload(app, catalog, db, fileId, remoteKey, format);
            }
        }, "edition-download").start();
        return true;
    }

    private static void runDownload(Context app, Catalog catalog, BookDatabase db,
                                    long fileId, String remoteKey, String format) {
        File dest = null;
        try {
            File dir = app.getExternalFilesDir("books");
            if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                throw new IOException("no books directory");
            }
            // The name is the key itself. It is one segment, so this does not
            // walk out of the books directory.
            dest = new File(dir, remoteKey);
            if (byteSource != null) {
                byte[] bytes = byteSource.read(remoteKey);
                if (bytes == null) throw new IOException("no bytes");
                writeBytes(dest, bytes);
            } else {
                LibraryClient.downloadTo(remoteKey, dest);
            }
            catalog.markEditionLocal(fileId, dest.getAbsolutePath());
        } catch (Exception e) {
            Log.w(TAG, "download failed for " + remoteKey, e);
            if (dest != null) {
                File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
                if (tmp.exists()) tmp.delete();
            }
            catalog.markEditionFailed(fileId);
            return;
        }
        enrich(app, db, fileId, dest, format);
    }

    /** Same single-book pass as import. A user edit is left alone by the enricher. */
    private static void enrich(Context app, BookDatabase db, long fileId,
                               File dest, String format) {
        try {
            long workId = db.workIdOfFile(fileId);
            if (workId < 0) return;
            Book book = db.getById(workId);
            if (book == null) return;
            book.path = dest.getAbsolutePath();
            book.format = format;
            MetaEnricher.enrichOne(app, db, book, false);
        } catch (Exception e) {
            Log.w(TAG, "enrich after download failed for " + dest.getName(), e);
        }
    }

    private static void writeBytes(File dest, byte[] bytes) throws IOException {
        File dir = dest.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IOException("no books directory");
        }
        File tmp = new File(dir, dest.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        boolean written = false;
        try {
            out.write(bytes);
            out.flush();
            try {
                out.getFD().sync();
            } catch (IOException ignored) {
                // The rename still publishes only a finished file.
            }
            written = true;
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
            if (!written && tmp.exists()) tmp.delete();
        }
        LibraryClient.publish(tmp, dest);
    }
}
