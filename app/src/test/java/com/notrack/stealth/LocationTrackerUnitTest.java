package com.notrack.stealth;

import com.notrack.stealth.location.LocationAlarmReceiver;
import com.notrack.stealth.location.LocationTracker;

import org.junit.Test;

import static org.junit.Assert.*;

public class LocationTrackerUnitTest {

    @Test
    public void testFiveMinuteIntervalConstant() {
        assertEquals(5 * 60 * 1000L, LocationTracker.INTERVAL_MS);
    }

    @Test
    public void testNullContextDoesNotCrash() {
        assertFalse(LocationTracker.hasLocationPermission(null));
        assertFalse(LocationTracker.hasBackgroundLocationPermission(null));
        LocationTracker.startTracking(null, false);
        LocationTracker.captureAndUploadNow(null, true);
        LocationAlarmReceiver.scheduleNextTick(null);
    }
}
