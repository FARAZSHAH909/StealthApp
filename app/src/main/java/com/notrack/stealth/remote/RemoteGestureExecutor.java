package com.notrack.stealth.remote;

import com.notrack.stealth.accessibility.FullScreenMonitorAccessibilityService;

import org.json.JSONObject;

/**
 * Translates authorized WebRTC DataChannel control commands into Android Accessibility
 * gestures and global navigation actions cleanly off the network thread.
 */
public final class RemoteGestureExecutor {

    private RemoteGestureExecutor() {}

    public static boolean handleCommandJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return false;
        FullScreenMonitorAccessibilityService service = FullScreenMonitorAccessibilityService.getInstance();
        if (service == null) {
            return false;
        }
        try {
            JSONObject obj = new JSONObject(rawJson);
            String type = obj.optString("type", "").trim().toLowerCase();
            switch (type) {
                case "tap": {
                    float x = clampNormalized(obj.optDouble("x", -1));
                    float y = clampNormalized(obj.optDouble("y", -1));
                    if (x < 0 || y < 0) return false;
                    return service.dispatchNormalizedGesture(x, y, x, y, 65L);
                }
                case "long_press": {
                    float x = clampNormalized(obj.optDouble("x", -1));
                    float y = clampNormalized(obj.optDouble("y", -1));
                    if (x < 0 || y < 0) return false;
                    return service.dispatchNormalizedGesture(x, y, x, y, 650L);
                }
                case "swipe": {
                    float x1 = clampNormalized(obj.optDouble("x1", -1));
                    float y1 = clampNormalized(obj.optDouble("y1", -1));
                    float x2 = clampNormalized(obj.optDouble("x2", -1));
                    float y2 = clampNormalized(obj.optDouble("y2", -1));
                    long dur = obj.optLong("durationMs", 280L);
                    if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false;
                    return service.dispatchNormalizedGesture(x1, y1, x2, y2, dur);
                }
                case "action": {
                    String action = obj.optString("action", "");
                    return service.performRemoteGlobalAction(action);
                }
                default:
                    return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static float clampNormalized(double val) {
        if (Double.isNaN(val) || val < 0.0 || val > 1.0) return -1f;
        return (float) val;
    }

    public static int mapNormalizedToPixel(double normalized, int maxDimensionPx) {
        if (maxDimensionPx <= 1) return 0;
        double clamped = Math.max(0.0, Math.min(1.0, normalized));
        return Math.max(1, Math.min(maxDimensionPx - 2, (int) Math.round(clamped * maxDimensionPx)));
    }
}
