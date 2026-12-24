package com.notrack.stealth;

import org.junit.Test;
import static org.junit.Assert.*;

public class UpdateConfigUnitTest {
    @Test
    public void isolatedUpdateFeedConfigured() {
        assertEquals(
                "https://stealthapp-50da2-default-rtdb.firebaseio.com/app_update_antitheft.json",
                BuildConfig.UPDATE_FEED_URL
        );
        assertEquals("com.notrack.stealth.antitheft", BuildConfig.APPLICATION_ID);
    }
}
