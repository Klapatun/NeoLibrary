package com.example.mylibrary.util;

import com.example.mylibrary.R;

/**
 * The three server statuses of one edition, shared by the detail screen and the
 * catalog mark. A non-empty {@code remote_key} is present. Otherwise a non-empty
 * {@code remote_id}, or an index that has already been applied, is absent.
 * Before that, the edition is not synchronized yet. The catalog draws present
 * and absent as filled discs (green and red, the same colors as the detail
 * text) and unsynced as a black square outline. This class only returns the
 * status and the resource ids.
 */
public final class SyncStatus {

    public static final int PRESENT = 0;
    public static final int ABSENT = 1;
    public static final int UNSYNCED = 2;

    private SyncStatus() {
    }

    /** Empty and null are the same. Whitespace is not trimmed: a space is present. */
    public static int resolve(String remoteKey, String remoteId, boolean indexSeen) {
        if (remoteKey != null && remoteKey.length() > 0) {
            return PRESENT;
        }
        if ((remoteId != null && remoteId.length() > 0) || indexSeen) {
            return ABSENT;
        }
        return UNSYNCED;
    }

    /** Unknown values use the unsynced string so a bind does not crash. */
    public static int labelRes(int status) {
        if (status == PRESENT) return R.string.sync_status_present;
        if (status == ABSENT) return R.string.sync_status_absent;
        return R.string.sync_status_unsynced;
    }

    /** Unknown values use the unsynced mark so a bind does not crash. */
    public static int markRes(int status) {
        if (status == PRESENT) return R.drawable.sync_mark_present;
        if (status == ABSENT) return R.drawable.sync_mark_absent;
        return R.drawable.sync_mark_unsynced;
    }
}
