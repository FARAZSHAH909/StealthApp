package com.notrack.stealth.accessibility;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable, memory-bounded snapshot of a captured screen UI hierarchy.
 * Captures readable text items with spatial screen coordinates (top/left/right/bottom)
 * and semantic roles (header, incoming, outgoing, input, content) so chat and feed apps
 * render cleanly on the dashboard.
 */
public final class ScreenHierarchySnapshot {

    public static final int MAX_TEXT_LENGTH = 512;
    public static final int MAX_LOG_JSON_CHARS = 24576;

    public static final class ScreenTextItem {
        public final String text;
        public final String role; // "header" | "incoming" | "outgoing" | "input" | "content"
        public final String viewId;
        public final int top;
        public final int left;
        public final int right;
        public final int bottom;
        public final boolean editable;

        public ScreenTextItem(String text,
                              String role,
                              String viewId,
                              int top,
                              int left,
                              int right,
                              int bottom,
                              boolean editable) {
            this.text = text != null ? text : "";
            this.role = role != null ? role : "content";
            this.viewId = viewId != null ? viewId : "";
            this.top = top;
            this.left = left;
            this.right = right;
            this.bottom = bottom;
            this.editable = editable;
        }

        public void appendJson(StringBuilder sb) {
            sb.append('{');
            appendJsonField(sb, "t", text, true);
            appendJsonField(sb, "role", role, false);
            if (editable) appendJsonBoolField(sb, "edit", true, false);
            if (!viewId.isEmpty()) appendJsonField(sb, "id", viewId, false);
            sb.append(",\"y\":").append(top);
            sb.append(",\"x\":").append(left);
            sb.append('}');
        }
    }

    public static final class ButtonState {
        public final String viewId;
        public final String className;
        public final String label;
        public final boolean enabled;
        public final boolean clickable;
        public final boolean checkable;
        public final boolean checked;
        public final boolean selected;
        public final boolean focused;
        public final String stateDescription;

        public ButtonState(String viewId, String className, String label,
                           boolean enabled, boolean clickable, boolean checkable,
                           boolean checked, boolean selected, boolean focused,
                           String stateDescription) {
            this.viewId = viewId != null ? viewId : "";
            this.className = className != null ? className : "";
            this.label = label != null ? label : "";
            this.enabled = enabled;
            this.clickable = clickable;
            this.checkable = checkable;
            this.checked = checked;
            this.selected = selected;
            this.focused = focused;
            this.stateDescription = stateDescription != null ? stateDescription : "";
        }

        public void appendJson(StringBuilder sb) {
            sb.append('{');
            boolean first = true;
            if (!viewId.isEmpty()) {
                appendJsonField(sb, "id", viewId, first);
                first = false;
            }
            if (!className.isEmpty()) {
                appendJsonField(sb, "class", className, first);
                first = false;
            }
            if (!label.isEmpty()) {
                appendJsonField(sb, "label", label, first);
                first = false;
            }
            appendJsonBoolField(sb, "enabled", enabled, first);
            appendJsonBoolField(sb, "clickable", clickable, false);
            if (checkable) {
                appendJsonBoolField(sb, "checkable", true, false);
                appendJsonBoolField(sb, "checked", checked, false);
            }
            if (selected) appendJsonBoolField(sb, "selected", true, false);
            if (focused) appendJsonBoolField(sb, "focused", true, false);
            if (!stateDescription.isEmpty()) appendJsonField(sb, "state", stateDescription, false);
            sb.append('}');
        }

        public String toFingerprint() {
            return viewId + "|" + className + "|" + label + "|"
                    + (enabled ? '1' : '0')
                    + (clickable ? '1' : '0')
                    + (checkable ? '1' : '0')
                    + (checked ? '1' : '0')
                    + (selected ? '1' : '0')
                    + (focused ? '1' : '0')
                    + "|" + stateDescription;
        }
    }

    public final String packageName;
    public final String windowTitle;
    public final String eventTypeName;
    public final long timestampMs;
    public final List<String> textEntries;
    public final List<ScreenTextItem> textItems;
    public final List<ButtonState> buttonStates;
    public final String contentHash;
    public final int visitedNodes;
    public final boolean truncated;

    public ScreenHierarchySnapshot(String packageName,
                                   String windowTitle,
                                   String eventTypeName,
                                   long timestampMs,
                                   List<String> textEntries,
                                   List<ButtonState> buttonStates,
                                   String contentHash,
                                   int visitedNodes,
                                   boolean truncated) {
        this(packageName, windowTitle, eventTypeName, timestampMs,
                textEntries, Collections.emptyList(), buttonStates, contentHash, visitedNodes, truncated);
    }

    public ScreenHierarchySnapshot(String packageName,
                                   String windowTitle,
                                   String eventTypeName,
                                   long timestampMs,
                                   List<String> textEntries,
                                   List<ScreenTextItem> textItems,
                                   List<ButtonState> buttonStates,
                                   String contentHash,
                                   int visitedNodes,
                                   boolean truncated) {
        this.packageName = packageName != null ? packageName : "";
        this.windowTitle = windowTitle != null ? windowTitle : "";
        this.eventTypeName = eventTypeName != null ? eventTypeName : "";
        this.timestampMs = timestampMs;
        this.textEntries = textEntries != null
                ? Collections.unmodifiableList(new ArrayList<>(textEntries))
                : Collections.emptyList();
        this.textItems = textItems != null
                ? Collections.unmodifiableList(new ArrayList<>(textItems))
                : Collections.emptyList();
        this.buttonStates = buttonStates != null
                ? Collections.unmodifiableList(new ArrayList<>(buttonStates))
                : Collections.emptyList();
        this.contentHash = contentHash != null ? contentHash : "";
        this.visitedNodes = visitedNodes;
        this.truncated = truncated;
    }

    public String toCompactJson() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append('{');
        appendJsonField(sb, "pkg", packageName, true);
        appendJsonField(sb, "title", windowTitle, false);
        appendJsonField(sb, "event", eventTypeName, false);
        sb.append(",\"ts\":").append(timestampMs);
        sb.append(",\"nodes\":").append(visitedNodes);
        if (truncated) sb.append(",\"truncated\":true");
        appendJsonField(sb, "hash", contentHash, false);

        sb.append(",\"texts\":[");
        for (int i = 0; i < textEntries.size(); i++) {
            if (i > 0) sb.append(',');
            appendJsonString(sb, textEntries.get(i));
        }
        sb.append(']');

        if (!textItems.isEmpty()) {
            sb.append(",\"items\":[");
            for (int i = 0; i < textItems.size(); i++) {
                if (i > 0) sb.append(',');
                textItems.get(i).appendJson(sb);
            }
            sb.append(']');
        }

        sb.append(",\"buttons\":[");
        for (int i = 0; i < buttonStates.size(); i++) {
            if (i > 0) sb.append(',');
            buttonStates.get(i).appendJson(sb);
        }
        sb.append("]}");

        if (sb.length() > MAX_LOG_JSON_CHARS) {
            return sb.substring(0, MAX_LOG_JSON_CHARS) + "...(truncated)";
        }
        return sb.toString();
    }

    /**
     * Classifies spatial alignment of a visible text node into semantic screen role.
     */
    public static String classifyNodeRole(int left,
                                          int top,
                                          int right,
                                          int bottom,
                                          int screenWidth,
                                          int screenHeight,
                                          boolean editable,
                                          boolean isHeadingOrToolbar,
                                          boolean isMediaNode,
                                          String viewId) {
        if (editable) {
            return "input";
        }
        String idLower = viewId != null ? viewId.toLowerCase(Locale.US) : "";
        boolean isExcludedTopId = idLower.contains("clock")
                || idLower.contains("battery")
                || idLower.contains("status_bar");
        if (!isExcludedTopId && (isHeadingOrToolbar
                || idLower.contains("toolbar")
                || idLower.contains("contact_name")
                || idLower.contains("conversation_contact_name")
                || idLower.contains("conversation_title")
                || idLower.contains("thread_title")
                || idLower.contains("chat_title")
                || idLower.contains("header_title")
                || idLower.contains("recipient")
                || idLower.contains("sender")
                || idLower.contains("channel_name")
                || idLower.contains("action_bar_title")
                || idLower.contains("url_bar")
                || (screenHeight > 0 && top >= 0 && bottom <= (int) (screenHeight * 0.16)))) {
            return "header";
        }

        String sidePrefix = "";
        if (screenWidth > 0 && right > left) {
            int centerX = (left + right) / 2;
            int width = right - left;
            boolean isNarrowOrBubble = width < (int) (screenWidth * 0.86);
            if (isNarrowOrBubble) {
                if (left > (int) (screenWidth * 0.22) && centerX >= (int) (screenWidth * 0.56)) {
                    sidePrefix = "outgoing";
                } else if (left <= (int) (screenWidth * 0.18) && centerX <= (int) (screenWidth * 0.48)) {
                    sidePrefix = "incoming";
                }
            }
        }

        if (isMediaNode) {
            if ("outgoing".equals(sidePrefix)) return "media_outgoing";
            if ("incoming".equals(sidePrefix)) return "media_incoming";
            return "media";
        }

        return sidePrefix.isEmpty() ? "content" : sidePrefix;
    }

    public static boolean isMediaClassOrId(CharSequence className, String viewId) {
        String cls = className != null ? className.toString().toLowerCase(Locale.US) : "";
        String id = viewId != null ? viewId.toLowerCase(Locale.US) : "";
        if (cls.endsWith("imageview") || cls.endsWith("videoview") || cls.endsWith("surfaceview")) {
            return !id.contains("icon") && !id.contains("avatar") && !id.contains("emoji")
                    && !id.contains("back") && !id.contains("send") && !id.contains("status");
        }
        return id.contains("photo") || id.contains("image_view") || id.contains("media")
                || id.contains("video") || id.contains("thumbnail") || id.contains("sticker")
                || id.contains("attachment") || id.contains("voice_note");
    }

    /**
     * Sorts captured text items in natural top-to-bottom, left-to-right reading order
     * and removes immediate duplicate lines while preserving spatial metadata.
     */
    public static List<ScreenTextItem> orderAndDeduplicateItems(List<ScreenTextItem> rawItems) {
        if (rawItems == null || rawItems.isEmpty()) {
            return Collections.emptyList();
        }
        List<ScreenTextItem> sorted = new ArrayList<>(rawItems);
        Collections.sort(sorted, new Comparator<ScreenTextItem>() {
            @Override
            public int compare(ScreenTextItem a, ScreenTextItem b) {
                int yBucketA = a.top / 16;
                int yBucketB = b.top / 16;
                if (yBucketA != yBucketB) {
                    return Integer.compare(yBucketA, yBucketB);
                }
                return Integer.compare(a.left, b.left);
            }
        });

        List<ScreenTextItem> deduped = new ArrayList<>(sorted.size());
        Set<String> seenTextRole = new LinkedHashSet<>();
        for (ScreenTextItem item : sorted) {
            if (item == null || item.text.isEmpty()) continue;
            String key = item.text + "|" + item.role;
            if (seenTextRole.add(key)) {
                deduped.add(item);
            }
        }
        return deduped;
    }

    private static void appendJsonField(StringBuilder sb, String key, String value, boolean first) {
        if (!first) sb.append(',');
        appendJsonString(sb, key);
        sb.append(':');
        appendJsonString(sb, value);
    }

    private static void appendJsonBoolField(StringBuilder sb, String key, boolean value, boolean first) {
        if (!first) sb.append(',');
        appendJsonString(sb, key);
        sb.append(':').append(value);
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
        }
        sb.append('"');
    }

    public static String sanitizeText(CharSequence raw, int maxLen) {
        if (raw == null) return "";
        String cleaned = raw.toString().replaceAll("[\\r\\n\\t]+", " ").trim();
        if (cleaned.isEmpty()) return "";
        if (maxLen > 0 && cleaned.length() > maxLen) {
            return cleaned.substring(0, maxLen) + "...";
        }
        return cleaned;
    }

    public static boolean isButtonLikeClass(CharSequence className) {
        if (className == null) return false;
        String cls = className.toString();
        return cls.endsWith("Button")
                || cls.endsWith("ImageButton")
                || cls.endsWith("CheckBox")
                || cls.endsWith("RadioButton")
                || cls.endsWith("Switch")
                || cls.endsWith("SwitchCompat")
                || cls.endsWith("SwitchMaterial")
                || cls.endsWith("ToggleButton")
                || cls.endsWith("CompoundButton")
                || cls.endsWith("FloatingActionButton")
                || cls.endsWith("Chip");
    }

    public static String computeContentHash(String packageName,
                                            String windowTitle,
                                            List<String> textEntries,
                                            List<ButtonState> buttonStates) {
        StringBuilder sb = new StringBuilder(512);
        sb.append(packageName != null ? packageName : "").append('|');
        sb.append(windowTitle != null ? windowTitle : "").append('|');
        if (textEntries != null) {
            for (String text : textEntries) {
                sb.append(text).append('\u001F');
            }
        }
        sb.append('|');
        if (buttonStates != null) {
            for (ButtonState btn : buttonStates) {
                sb.append(btn.toFingerprint()).append('\u001E');
            }
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format(Locale.US, "%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /**
     * Thread-safe bounded LRU cache that prevents duplicate UI snapshots from flooding logs.
     */
    public static final class BoundedDeduplicator {
        private final int maxEntries;
        private final long cooldownMs;
        private final Map<String, Long> cache;

        public BoundedDeduplicator(int maxEntries, long cooldownMs) {
            this.maxEntries = Math.max(1, maxEntries);
            this.cooldownMs = Math.max(0L, cooldownMs);
            this.cache = Collections.synchronizedMap(
                    new LinkedHashMap<String, Long>(this.maxEntries, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                            return size() > BoundedDeduplicator.this.maxEntries;
                        }
                    }
            );
        }

        public boolean shouldEmit(String key, long nowMs) {
            if (key == null || key.isEmpty()) return false;
            synchronized (cache) {
                Long lastSeen = cache.get(key);
                if (lastSeen != null && (nowMs - lastSeen) < cooldownMs) {
                    return false;
                }
                cache.put(key, nowMs);
                return true;
            }
        }

        public void clear() {
            synchronized (cache) {
                cache.clear();
            }
        }

        public int size() {
            synchronized (cache) {
                return cache.size();
            }
        }
    }
}
