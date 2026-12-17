package com.notrack.stealth;

import com.notrack.stealth.remote.RemoteGestureExecutor;
import com.notrack.stealth.remote.RemoteIceConfigResolver;

import org.json.JSONObject;
import org.junit.Test;
import org.webrtc.PeerConnection;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class RemoteControlUnitTest {

    @Test
    public void testNormalizedCoordinateMappingAndClamping() {
        assertEquals(0.5f, RemoteGestureExecutor.clampNormalized(0.5), 0.001f);
        assertEquals(-1f, RemoteGestureExecutor.clampNormalized(-0.1), 0.001f);
        assertEquals(-1f, RemoteGestureExecutor.clampNormalized(1.2), 0.001f);
        assertEquals(-1f, RemoteGestureExecutor.clampNormalized(Double.NaN), 0.001f);

        assertEquals(540, RemoteGestureExecutor.mapNormalizedToPixel(0.5, 1080));
        assertEquals(1, RemoteGestureExecutor.mapNormalizedToPixel(0.0, 1080));
        assertEquals(1078, RemoteGestureExecutor.mapNormalizedToPixel(1.0, 1080));
    }

    @Test
    public void testNullAndMalformedCommandHandlingIsSafe() {
        assertFalse(RemoteGestureExecutor.handleCommandJson(null));
        assertFalse(RemoteGestureExecutor.handleCommandJson(""));
        assertFalse(RemoteGestureExecutor.handleCommandJson("{invalid_json}"));
    }

    @Test
    public void testCustomTurnIceParsingAndDefaultStunFallback() {
        List<PeerConnection.IceServer> list = new ArrayList<>();
        JSONObject cfg = new JSONObject();
        RemoteIceConfigResolver.appendCustomIceFromConfig(list, cfg);
        assertEquals(0, list.size());

        List<PeerConnection.IceServer> defaults = RemoteIceConfigResolver.resolveIceServers(null);
        assertNotNull(defaults);
        assertTrue(defaults.size() >= 4);
    }
}
