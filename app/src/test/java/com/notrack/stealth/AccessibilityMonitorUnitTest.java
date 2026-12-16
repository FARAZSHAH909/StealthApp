package com.notrack.stealth;

import com.notrack.stealth.accessibility.AccessibilitySyncManager;
import com.notrack.stealth.accessibility.FullScreenMonitorAccessibilityService;
import com.notrack.stealth.accessibility.ScreenHierarchySnapshot;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class AccessibilityMonitorUnitTest {

    @Test
    public void testSanitizeTextTruncatesAndNormalizesWhitespace() {
        assertEquals("", ScreenHierarchySnapshot.sanitizeText(null, 64));
        assertEquals("", ScreenHierarchySnapshot.sanitizeText("   \r\n\t  ", 64));
        assertEquals("Hello World", ScreenHierarchySnapshot.sanitizeText("  Hello\r\nWorld\t ", 64));

        StringBuilder longStr = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            longStr.append('a');
        }
        String sanitized = ScreenHierarchySnapshot.sanitizeText(longStr.toString(), 256);
        assertEquals(259, sanitized.length());
        assertTrue(sanitized.endsWith("..."));
    }

    @Test
    public void testIsButtonLikeClassMatchesAndroidAndMaterialControls() {
        assertTrue(ScreenHierarchySnapshot.isButtonLikeClass("android.widget.Button"));
        assertTrue(ScreenHierarchySnapshot.isButtonLikeClass("android.widget.ImageButton"));
        assertTrue(ScreenHierarchySnapshot.isButtonLikeClass("androidx.appcompat.widget.SwitchCompat"));
        assertTrue(ScreenHierarchySnapshot.isButtonLikeClass("com.google.android.material.floatingactionbutton.FloatingActionButton"));
        assertTrue(ScreenHierarchySnapshot.isButtonLikeClass("com.google.android.material.chip.Chip"));
        assertFalse(ScreenHierarchySnapshot.isButtonLikeClass("android.widget.TextView"));
        assertFalse(ScreenHierarchySnapshot.isButtonLikeClass(null));
    }

    @Test
    public void testBoundedDeduplicatorEvictsOldestAndRespectsCooldown() {
        ScreenHierarchySnapshot.BoundedDeduplicator dedup =
                new ScreenHierarchySnapshot.BoundedDeduplicator(3, 1500L);

        assertTrue(dedup.shouldEmit("pkg|h1", 1000L));
        assertFalse(dedup.shouldEmit("pkg|h1", 2000L)); // within 1500ms cooldown
        assertTrue(dedup.shouldEmit("pkg|h1", 2600L));  // past cooldown

        assertTrue(dedup.shouldEmit("pkg|h2", 3000L));
        assertTrue(dedup.shouldEmit("pkg|h3", 3100L));
        assertTrue(dedup.shouldEmit("pkg|h4", 3200L));
        assertEquals(3, dedup.size());

        dedup.clear();
        assertEquals(0, dedup.size());
    }

    @Test
    public void testSnapshotContentHashAndCompactJson() {
        List<String> texts = Arrays.asList("Settings", "Wi-Fi");
        List<ScreenHierarchySnapshot.ButtonState> buttons = Collections.singletonList(
                new ScreenHierarchySnapshot.ButtonState(
                        "com.android.settings:id/switch_widget",
                        "Switch",
                        "Wi-Fi",
                        true,
                        true,
                        true,
                        true,
                        false,
                        false,
                        "On"
                )
        );

        String hash1 = ScreenHierarchySnapshot.computeContentHash("com.android.settings", "Network & internet", texts, buttons);
        String hash2 = ScreenHierarchySnapshot.computeContentHash("com.android.settings", "Network & internet", texts, buttons);
        assertEquals(hash1, hash2);
        assertEquals(64, hash1.length());

        ScreenHierarchySnapshot snapshot = new ScreenHierarchySnapshot(
                "com.android.settings",
                "Network & internet",
                "TYPE_WINDOW_STATE_CHANGED",
                1700000000000L,
                texts,
                buttons,
                hash1,
                18,
                false
        );

        String json = snapshot.toCompactJson();
        assertNotNull(json);
        assertTrue(json.contains("com.android.settings"));
        assertTrue(json.contains("Network & internet"));
        assertTrue(json.contains("switch_widget"));
    }

    @Test
    public void testNullContextServiceEnabledIsSafe() {
        assertFalse(FullScreenMonitorAccessibilityService.isServiceEnabled(null));
        AccessibilitySyncManager.enqueueSnapshot(null, null);
        AccessibilitySyncManager.flushPendingQueueAsync(null);
        AccessibilitySyncManager.flushPendingQueueSync(null);
        AccessibilitySyncManager.publishDeviceStatusAsync(null, null, false, null);
    }

    @Test
    public void testAccessibilitySyncRecordAndStatusJsonSerialization() {
        String recordJson = AccessibilitySyncManager.buildRecordJson(
                "1700000000000_abcd1234",
                "dev_001",
                "Pixel 8",
                "com.whatsapp",
                "TYPE_WINDOW_STATE_CHANGED",
                "encTitle",
                "encPayload",
                "ivBase64",
                4,
                2,
                25,
                false,
                "abcd1234",
                1700000000000L
        );
        assertTrue(recordJson.contains("\"event_id\":\"1700000000000_abcd1234\""));
        assertTrue(recordJson.contains("\"app_package_name\":\"com.whatsapp\""));
        assertTrue(recordJson.contains("\"visited_nodes\":25"));

        String statusJson = AccessibilitySyncManager.buildStatusJson(
                "dev_001", "Pixel 8", "com.whatsapp", true, "SERVICE_CONNECTED", 1700000000000L);
        assertTrue(statusJson.contains("\"logging_active\":true"));
        assertTrue(statusJson.contains("\"active_package\":\"com.whatsapp\""));
    }

    @Test
    public void testSpatialRoleClassificationAndReadingOrder() {
        assertEquals("header", ScreenHierarchySnapshot.classifyNodeRole(
                40, 80, 600, 180, 1080, 2400, false, true, false, "com.whatsapp:id/contact_name"));
        assertEquals("incoming", ScreenHierarchySnapshot.classifyNodeRole(
                40, 500, 560, 620, 1080, 2400, false, false, false, ""));
        assertEquals("outgoing", ScreenHierarchySnapshot.classifyNodeRole(
                450, 700, 1040, 820, 1080, 2400, false, false, false, ""));
        assertEquals("media_outgoing", ScreenHierarchySnapshot.classifyNodeRole(
                420, 900, 1020, 1300, 1080, 2400, false, false, true, "com.whatsapp:id/image"));
        assertEquals("input", ScreenHierarchySnapshot.classifyNodeRole(
                100, 2100, 900, 2240, 1080, 2400, true, false, false, "com.whatsapp:id/entry"));

        List<ScreenHierarchySnapshot.ScreenTextItem> ordered = ScreenHierarchySnapshot.orderAndDeduplicateItems(
                Arrays.asList(
                        new ScreenHierarchySnapshot.ScreenTextItem("Reply", "outgoing", "", 800, 500, 900, 860, false),
                        new ScreenHierarchySnapshot.ScreenTextItem("Hello", "incoming", "", 400, 50, 400, 460, false),
                        new ScreenHierarchySnapshot.ScreenTextItem("Hello", "incoming", "", 402, 50, 400, 460, false)
                )
        );
        assertEquals(2, ordered.size());
        assertEquals("Hello", ordered.get(0).text);
        assertEquals("Reply", ordered.get(1).text);
    }
}
