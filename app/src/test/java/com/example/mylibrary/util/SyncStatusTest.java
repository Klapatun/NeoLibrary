package com.example.mylibrary.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import com.example.mylibrary.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Pure resolve/label/mark contract for {@link SyncStatus}: the same three server
 * states as {@code detail_sync}, without catalog colors. Run at {@code sdk = 19}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19)
public class SyncStatusTest {

    @Test
    public void resolveMapsRemoteKeyRemoteIdAndIndexFlagToPresentAbsentOrUnsynced() {
        assertEquals(SyncStatus.PRESENT, SyncStatus.resolve("k", null, false));
        assertEquals(SyncStatus.PRESENT, SyncStatus.resolve("k", "id", true));
        assertEquals(SyncStatus.PRESENT, SyncStatus.resolve(" ", null, false));
        assertEquals(SyncStatus.ABSENT, SyncStatus.resolve("", "id", false));
        assertEquals(SyncStatus.ABSENT, SyncStatus.resolve(null, "id", false));
        assertEquals(SyncStatus.ABSENT, SyncStatus.resolve(null, "", true));
        assertEquals(SyncStatus.ABSENT, SyncStatus.resolve(null, null, true));
        assertEquals(SyncStatus.UNSYNCED, SyncStatus.resolve(null, null, false));
        assertEquals(SyncStatus.UNSYNCED, SyncStatus.resolve("", "", false));
        assertEquals(SyncStatus.UNSYNCED, SyncStatus.resolve(null, "", false));
    }

    @Test
    public void labelResMapsTheThreeStatusesToDistinctStringResources() {
        assertNotEquals(SyncStatus.labelRes(SyncStatus.PRESENT),
                SyncStatus.labelRes(SyncStatus.ABSENT));
        assertNotEquals(SyncStatus.labelRes(SyncStatus.PRESENT),
                SyncStatus.labelRes(SyncStatus.UNSYNCED));
        assertNotEquals(SyncStatus.labelRes(SyncStatus.ABSENT),
                SyncStatus.labelRes(SyncStatus.UNSYNCED));
        assertEquals(R.string.sync_status_present, SyncStatus.labelRes(SyncStatus.PRESENT));
        assertEquals(R.string.sync_status_absent, SyncStatus.labelRes(SyncStatus.ABSENT));
        assertEquals(R.string.sync_status_unsynced, SyncStatus.labelRes(SyncStatus.UNSYNCED));
    }

    @Test
    public void markResMapsTheThreeStatusesToDistinctDrawableResources() {
        assertNotEquals(SyncStatus.markRes(SyncStatus.PRESENT),
                SyncStatus.markRes(SyncStatus.ABSENT));
        assertNotEquals(SyncStatus.markRes(SyncStatus.PRESENT),
                SyncStatus.markRes(SyncStatus.UNSYNCED));
        assertNotEquals(SyncStatus.markRes(SyncStatus.ABSENT),
                SyncStatus.markRes(SyncStatus.UNSYNCED));
        assertEquals(R.drawable.sync_mark_present, SyncStatus.markRes(SyncStatus.PRESENT));
        assertEquals(R.drawable.sync_mark_absent, SyncStatus.markRes(SyncStatus.ABSENT));
        assertEquals(R.drawable.sync_mark_unsynced, SyncStatus.markRes(SyncStatus.UNSYNCED));
    }

    @Test
    public void unknownStatusFallsBackToUnsyncedInLabelAndMark() {
        assertEquals(R.string.sync_status_unsynced, SyncStatus.labelRes(99));
        assertEquals(R.drawable.sync_mark_unsynced, SyncStatus.markRes(99));
    }
}