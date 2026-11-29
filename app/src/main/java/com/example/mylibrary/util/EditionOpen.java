package com.example.mylibrary.util;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.widget.Toast;

import com.example.mylibrary.R;
import com.example.mylibrary.db.BookDatabase;
import com.example.mylibrary.db.Catalog;
import com.example.mylibrary.remote.EditionDownload;
import com.example.mylibrary.remote.LibraryClient;
import com.example.mylibrary.scan.Formats;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Opens one work. A single edition goes through {@link FileLocator} as before.
 * Several editions ask which format, in {@link Formats#ALL} order, and then
 * that one edition is opened or offered for download. No new screen.
 */
public final class EditionOpen {

    /** Fired only after the viewer actually starts. Not fired for a download. */
    public interface Launch {
        void onLaunched(long workId);
    }

    private EditionOpen() {}

    public static void openWork(Activity activity, BookDatabase db, Catalog catalog,
                                long workId, Launch launch) {
        if (activity == null || db == null) return;
        List<BookDatabase.FileEdition> editions = db.listFileEditions(workId);
        if (editions.size() > 1) {
            showFormats(activity, db, catalog, workId, orderEditions(editions), launch);
            return;
        }
        BookDatabase.FileEdition only = editions.isEmpty() ? null : editions.get(0);
        openLocated(activity, db, catalog, workId, only,
                FileLocator.locateWork(db, workId), launch);
    }

    /**
     * Known formats in {@link Formats#ALL} order. A format that is not in that
     * list keeps its relative place at the end.
     */
    static List<BookDatabase.FileEdition> orderEditions(
            List<BookDatabase.FileEdition> editions) {
        ArrayList<BookDatabase.FileEdition> ordered =
                new ArrayList<BookDatabase.FileEdition>();
        boolean[] used = new boolean[editions.size()];
        for (int a = 0; a < Formats.ALL.length; a++) {
            for (int i = 0; i < editions.size(); i++) {
                if (used[i]) continue;
                if (Formats.ALL[a].equals(editions.get(i).format)) {
                    ordered.add(editions.get(i));
                    used[i] = true;
                }
            }
        }
        for (int i = 0; i < editions.size(); i++) {
            if (!used[i]) ordered.add(editions.get(i));
        }
        return ordered;
    }

    private static void showFormats(final Activity activity, final BookDatabase db,
                                    final Catalog catalog, final long workId,
                                    final List<BookDatabase.FileEdition> ordered,
                                    final Launch launch) {
        final CharSequence[] labels = new CharSequence[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            String format = ordered.get(i).format;
            labels[i] = format == null ? "" : format;
        }
        new AlertDialog.Builder(activity)
                .setTitle(R.string.choose_format)
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (which < 0 || which >= ordered.size()) return;
                        BookDatabase.FileEdition edition = ordered.get(which);
                        openLocated(activity, db, catalog, workId, edition,
                                FileLocator.locateFile(db, edition.id), launch);
                    }
                })
                .show();
    }

    private static void openLocated(final Activity activity, final BookDatabase db,
                                    final Catalog catalog, final long workId,
                                    final BookDatabase.FileEdition edition,
                                    LocateResult located, final Launch launch) {
        if (located.status == LocateResult.DOWNLOADING) {
            Toast.makeText(activity, R.string.file_downloading, Toast.LENGTH_LONG).show();
            return;
        }
        if ((located.status == LocateResult.ABSENT || located.status == LocateResult.FAILED)
                && canDownload(edition)) {
            confirmDownload(activity, db, catalog, edition.id);
            return;
        }
        if (located.status == LocateResult.FAILED) {
            Toast.makeText(activity, R.string.file_download_failed, Toast.LENGTH_LONG).show();
            return;
        }
        if (located.status != LocateResult.READY || located.file == null) {
            Toast.makeText(activity, R.string.file_not_found, Toast.LENGTH_LONG).show();
            return;
        }
        final File file = located.file;
        Openers.openFile(file, activity, new Openers.OpenOutcome() {
            @Override public void onLaunched() {
                if (launch != null) launch.onLaunched(workId);
            }
            @Override public void onMissingFile() {
                Toast.makeText(activity, R.string.file_not_found, Toast.LENGTH_LONG).show();
            }
            @Override public void onNoViewer() {
                showNoViewer(activity);
            }
        });
    }

    private static boolean canDownload(BookDatabase.FileEdition edition) {
        return edition != null && LibraryClient.isSafeRemoteKey(edition.remoteKey);
    }

    /** Cancel writes nothing. Download only flips availability, then fetches. */
    private static void confirmDownload(final Activity activity, final BookDatabase db,
                                        final Catalog catalog, final long fileId) {
        new AlertDialog.Builder(activity)
                .setTitle(R.string.download_confirm_title)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.download, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        EditionDownload.start(activity.getApplicationContext(),
                                catalog, db, fileId);
                    }
                })
                .show();
    }

    private static void showNoViewer(Activity activity) {
        new AlertDialog.Builder(activity)
                .setTitle(R.string.no_viewer_title)
                .setMessage(R.string.no_viewer_message)
                .setPositiveButton(R.string.ok, null)
                .show();
    }
}
