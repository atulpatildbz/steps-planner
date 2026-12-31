package com.atul.stepnudge;

import android.os.SystemClock;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPausedSystemClock;

/** The simulated watch otherwise boots at time zero, which looks the same as no boot time at all. */
@Implements(SystemClock.class)
public class BootedAnHourLater extends ShadowPausedSystemClock {
    public static long bootedAt = 3_600_000;

    @Implementation
    protected static long elapsedRealtime() {
        return ShadowPausedSystemClock.uptimeMillis() - bootedAt;
    }
}
