package com.notrack.stealth.accessibility;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Production-ready Android AccessibilityService for Full Screen UI Monitoring.
 *
 * Capabilities:
 * - Captures active app UI hierarchy changes, text content, button states, and window titles.
 * - Memory-safe iterative traversal with bounded depth/node limits, strict node recycling,
 *   LRU deduplication, bounded worker queue, and trim/low-memory cleanup.
 * - Stops logging immediately when the monitored app goes to background or is killed,
 *   when the screen turns off, or when the service/host app is stopped, unbound, or destroyed.
 */
public class FullScreenMonitorAccessibilityService extends AccessibilityService {

    private static final String TAG = "FullScreenMonitorA11y";

    private static final int MAX_TREE_DEPTH = 40;
    private static final int MAX_NODES_PER_SCAN = 450;
    private static final int MAX_TEXT_ENTRIES = 250;
    private static final int MAX_BUTTON_ENTRIES = 100;
    private static final int MAX_DEDUP_CACHE_SIZE = 128;
    private static final long DEDUP_COOLDOWN_MS = 2500L;
    private static final long CONTENT_DEBOUNCE_MS = 900L;
    private static final int MAX_RECENT_SNAPSHOTS = 30;
    private static final int WORKER_QUEUE_CAPACITY = 4;

    private static volatile FullScreenMonitorAccessibilityService sInstance;

    private final AtomicBoolean mLoggingActive = new AtomicBoolean(false);
    private final AtomicBoolean mStopWhenHostBackgrounded = new AtomicBoolean(false);
    private final AtomicBoolean mReceiversRegistered = new AtomicBoolean(false);
    private final AtomicBoolean mLifecycleRegistered = new AtomicBoolean(false);

    private final ScreenHierarchySnapshot.BoundedDeduplicator mDeduplicator =
            new ScreenHierarchySnapshot.BoundedDeduplicator(MAX_DEDUP_CACHE_SIZE, DEDUP_COOLDOWN_MS);
    private final Deque<ScreenHierarchySnapshot> mRecentSnapshots = new ArrayDeque<>(MAX_RECENT_SNAPSHOTS);

    private final Object mDebounceLock = new Object();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private volatile ThreadPoolExecutor mWorkerExecutor;

    private volatile String mActivePackageName = "";
    private volatile String mLastKnownWindowTitle = "";
    private volatile int mStartedActivitiesCount = 0;
    private Runnable mPendingDebouncedScan;

    private static final class NodeDepth {
        final AccessibilityNodeInfo node;
        final int depth;
        final boolean recycleOnFinish;

        NodeDepth(AccessibilityNodeInfo node, int depth, boolean recycleOnFinish) {
            this.node = node;
            this.depth = depth;
            this.recycleOnFinish = recycleOnFinish;
        }
    }

    private final BroadcastReceiver mSystemLifecycleReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            switch (action) {
                case Intent.ACTION_SCREEN_OFF:
                    stopActiveAppSession(mActivePackageName, "SCREEN_OFF");
                    pauseLogging("SCREEN_OFF");
                    break;
                case Intent.ACTION_SCREEN_ON:
                    if (!mStopWhenHostBackgrounded.get() || mStartedActivitiesCount > 0) {
                        resumeLogging("SCREEN_ON");
                    }
                    break;
                case Intent.ACTION_PACKAGE_RESTARTED:
                case Intent.ACTION_PACKAGE_REMOVED:
                    String targetPkg = intent.getData() != null
                            ? intent.getData().getSchemeSpecificPart()
                            : null;
                    if (targetPkg != null && targetPkg.equals(mActivePackageName)) {
                        stopActiveAppSession(targetPkg, "APP_KILLED_OR_REMOVED:" + action);
                    }
                    break;
                default:
                    break;
            }
        }
    };

    private final Application.ActivityLifecycleCallbacks mHostLifecycleCallbacks =
            new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {}

                @Override
                public void onActivityStarted(@NonNull Activity activity) {
                    mStartedActivitiesCount++;
                    if (mStopWhenHostBackgrounded.get()) {
                        resumeLogging("HOST_APP_FOREGROUND");
                    }
                }

                @Override
                public void onActivityResumed(@NonNull Activity activity) {}

                @Override
                public void onActivityPaused(@NonNull Activity activity) {}

                @Override
                public void onActivityStopped(@NonNull Activity activity) {
                    mStartedActivitiesCount = Math.max(0, mStartedActivitiesCount - 1);
                    if (mStopWhenHostBackgrounded.get()
                            && mStartedActivitiesCount == 0
                            && !activity.isChangingConfigurations()) {
                        pauseLogging("HOST_APP_BACKGROUNDED");
                    }
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {}

                @Override
                public void onActivityDestroyed(@NonNull Activity activity) {}
            };

    @Nullable
    public static FullScreenMonitorAccessibilityService getInstance() {
        return sInstance;
    }

    public static boolean isServiceEnabled(@Nullable Context context) {
        if (context == null) return false;
        try {
            int enabled = Settings.Secure.getInt(
                    context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0);
            if (enabled != 1) return false;

            String enabledServices = Settings.Secure.getString(
                    context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabledServices)) return false;

            ComponentName expected = new ComponentName(context, FullScreenMonitorAccessibilityService.class);
            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(enabledServices);
            while (splitter.hasNext()) {
                ComponentName candidate = ComponentName.unflattenFromString(splitter.next());
                if (expected.equals(candidate)) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed checking accessibility service state", e);
        }
        return false;
    }

    public void setStopWhenHostBackgrounded(boolean enabled) {
        mStopWhenHostBackgrounded.set(enabled);
        if (enabled && mStartedActivitiesCount == 0) {
            pauseLogging("HOST_APP_BACKGROUNDED");
        }
    }

    public boolean isLoggingActive() {
        return mLoggingActive.get();
    }

    /**
     * Executes an authorized remote tap using normalized coordinates [0.0..1.0].
     */
    public boolean dispatchNormalizedGesture(float x1Norm, float y1Norm, float x2Norm, float y2Norm, long durationMs) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return false;
        }
        try {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int width = dm != null && dm.widthPixels > 0 ? dm.widthPixels : 1080;
            int height = dm != null && dm.heightPixels > 0 ? dm.heightPixels : 2400;

            float clampedX1 = Math.max(1f, Math.min(width - 2f, x1Norm * width));
            float clampedY1 = Math.max(1f, Math.min(height - 2f, y1Norm * height));
            float clampedX2 = Math.max(1f, Math.min(width - 2f, x2Norm * width));
            float clampedY2 = Math.max(1f, Math.min(height - 2f, y2Norm * height));
            long safeDuration = Math.max(40L, Math.min(1500L, durationMs));

            Path path = new Path();
            path.moveTo(clampedX1, clampedY1);
            if (Math.abs(clampedX2 - clampedX1) > 2f || Math.abs(clampedY2 - clampedY1) > 2f) {
                path.lineTo(clampedX2, clampedY2);
            }

            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0L, safeDuration);
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(stroke)
                    .build();
            return dispatchGesture(gesture, null, mMainHandler);
        } catch (Throwable t) {
            Log.w(TAG, "Remote gesture dispatch error: " + t.getMessage());
            return false;
        }
    }

    /**
     * Executes authorized system navigation shortcuts (Back, Home, Recents, Notifications).
     */
    public boolean performRemoteGlobalAction(@Nullable String action) {
        if (action == null) return false;
        switch (action.trim().toLowerCase(Locale.US)) {
            case "back":
                return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home":
                return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents":
                return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
                return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            default:
                return false;
        }
    }

    public String getActivePackageName() {
        return mActivePackageName;
    }

    public List<ScreenHierarchySnapshot> getRecentSnapshots() {
        synchronized (mRecentSnapshots) {
            return Collections.unmodifiableList(new ArrayList<>(mRecentSnapshots));
        }
    }

    public void resumeLogging(@NonNull String reason) {
        ensureWorkerExecutor();
        if (mLoggingActive.compareAndSet(false, true)) {
            Log.i(TAG, "Screen hierarchy logging RESUMED (" + reason + ")");
            AccessibilitySyncManager.publishDeviceStatusAsync(this, mActivePackageName, true, reason);
        }
    }

    public void pauseLogging(@NonNull String reason) {
        if (mLoggingActive.compareAndSet(true, false)) {
            Log.i(TAG, "Screen hierarchy logging STOPPED (" + reason + ")");
            AccessibilitySyncManager.publishDeviceStatusAsync(this, mActivePackageName, false, reason);
        }
        cancelPendingDebouncedScan();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        configureServiceInfo();
        ensureWorkerExecutor();
        registerSystemReceivers();
        registerHostLifecycleCallbacks();
        mLoggingActive.set(true);
        AccessibilitySyncManager.publishDeviceStatusAsync(this, mActivePackageName, true, "SERVICE_CONNECTED");
        AccessibilitySyncManager.flushPendingQueueAsync(this);
        Log.i(TAG, "FullScreenMonitorAccessibilityService connected and monitoring active UI.");
    }

    private void configureServiceInfo() {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) {
            info = new AccessibilityServiceInfo();
        }
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                | AccessibilityEvent.TYPE_VIEW_CLICKED
                | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                | AccessibilityEvent.TYPE_VIEW_SCROLLED
                | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.notificationTimeout = 150;
        info.flags = AccessibilityServiceInfo.DEFAULT
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        setServiceInfo(info);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !mLoggingActive.get()) {
            return;
        }

        final int eventType = event.getEventType();
        final CharSequence pkgSeq = event.getPackageName();
        final String eventPackage = pkgSeq != null ? pkgSeq.toString() : "";

        // Detect active app transition / backgrounding / termination
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            handleWindowStateTransition(eventPackage, event);
        } else if (!eventPackage.isEmpty()
                && !mActivePackageName.isEmpty()
                && !eventPackage.equals(mActivePackageName)
                && !isSystemUiPackage(eventPackage)) {
            stopActiveAppSession(mActivePackageName, "APP_MOVED_TO_BACKGROUND");
            mActivePackageName = eventPackage;
        }

        if (eventPackage.isEmpty() || isIgnoredTransientPackage(eventPackage)) {
            return;
        }

        final String eventTypeName = AccessibilityEvent.eventTypeToString(eventType);
        final String eventHintTitle = (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                ? extractEventWindowTitle(event)
                : "";
        if (!eventHintTitle.isEmpty() && !isGenericAppTitle(eventPackage, eventHintTitle)) {
            mLastKnownWindowTitle = eventHintTitle;
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            scheduleDebouncedCapture(eventPackage, eventTypeName, eventHintTitle);
        } else {
            cancelPendingDebouncedScan();
            enqueueCaptureTask(eventPackage, eventTypeName, eventHintTitle);
        }
    }

    private void handleWindowStateTransition(@NonNull String newPackage, @NonNull AccessibilityEvent event) {
        if (newPackage.isEmpty()) {
            AccessibilityNodeInfo root = safeGetRootInActiveWindow();
            if (root == null) {
                stopActiveAppSession(mActivePackageName, "NO_ACTIVE_WINDOW");
            } else {
                safeRecycle(root);
            }
            return;
        }

        if (!mActivePackageName.isEmpty() && !mActivePackageName.equals(newPackage)) {
            stopActiveAppSession(mActivePackageName, "SWITCHED_TO:" + newPackage);
        }

        if (!isIgnoredTransientPackage(newPackage)) {
            mActivePackageName = newPackage;
            String title = extractEventWindowTitle(event);
            if (!title.isEmpty()) {
                mLastKnownWindowTitle = title;
            }
        }
    }

    private void stopActiveAppSession(@Nullable String previousPackage, @NonNull String reason) {
        cancelPendingDebouncedScan();
        if (previousPackage != null && !previousPackage.isEmpty()) {
            Log.i(TAG, "Stopped logging UI hierarchy for app=" + previousPackage + " reason=" + reason);
            AccessibilitySyncManager.publishDeviceStatusAsync(
                    this, "", mLoggingActive.get(), "STOPPED:" + previousPackage + ":" + reason);
        }
        mActivePackageName = "";
        mLastKnownWindowTitle = "";
    }

    private void scheduleDebouncedCapture(@NonNull String targetPackage,
                                          @NonNull String eventTypeName,
                                          @NonNull String eventHintTitle) {
        synchronized (mDebounceLock) {
            if (mPendingDebouncedScan != null) {
                mMainHandler.removeCallbacks(mPendingDebouncedScan);
            }
            mPendingDebouncedScan = () -> enqueueCaptureTask(targetPackage, eventTypeName, eventHintTitle);
            mMainHandler.postDelayed(mPendingDebouncedScan, CONTENT_DEBOUNCE_MS);
        }
    }

    private void cancelPendingDebouncedScan() {
        synchronized (mDebounceLock) {
            if (mPendingDebouncedScan != null) {
                mMainHandler.removeCallbacks(mPendingDebouncedScan);
                mPendingDebouncedScan = null;
            }
        }
    }

    private void enqueueCaptureTask(@NonNull String targetPackage,
                                    @NonNull String eventTypeName,
                                    @NonNull String eventHintTitle) {
        ThreadPoolExecutor executor = mWorkerExecutor;
        if (executor == null || executor.isShutdown() || !mLoggingActive.get()) {
            return;
        }
        try {
            executor.execute(() -> captureActiveWindowSnapshot(targetPackage, eventTypeName, eventHintTitle));
        } catch (Exception e) {
            Log.w(TAG, "Capture task dropped: " + e.getMessage());
        }
    }

    private void captureActiveWindowSnapshot(@NonNull String expectedPackage,
                                             @NonNull String eventTypeName,
                                             @NonNull String eventHintTitle) {
        if (!mLoggingActive.get()) return;

        AccessibilityNodeInfo root = null;
        try {
            root = resolveActiveWindowRoot(expectedPackage);
            if (root == null) {
                stopActiveAppSession(expectedPackage, "ROOT_WINDOW_GONE_OR_KILLED");
                return;
            }

            CharSequence rootPkgSeq = root.getPackageName();
            String rootPkg = rootPkgSeq != null ? rootPkgSeq.toString() : "";
            if (!rootPkg.isEmpty() && !rootPkg.equals(expectedPackage)) {
                stopActiveAppSession(expectedPackage, "FOREGROUND_CHANGED_TO:" + rootPkg);
                return;
            }

            String activePkg = !rootPkg.isEmpty() ? rootPkg : expectedPackage;
            String windowTitle = resolveActiveWindowTitle(activePkg, eventHintTitle);

            DisplayMetrics dm = getResources().getDisplayMetrics();
            int screenWidth = dm != null ? dm.widthPixels : 1080;
            int screenHeight = dm != null ? dm.heightPixels : 2400;

            List<ScreenHierarchySnapshot.ScreenTextItem> rawTextItems = new ArrayList<>();
            List<ScreenHierarchySnapshot.ButtonState> buttonStates = new ArrayList<>();
            boolean[] truncatedFlag = new boolean[]{false};
            String[] discoveredTitle = new String[]{""};
            int visitedCount = traverseHierarchyIterative(
                    root, rawTextItems, buttonStates, discoveredTitle, truncatedFlag, screenWidth, screenHeight);

            List<ScreenHierarchySnapshot.ScreenTextItem> orderedItems =
                    ScreenHierarchySnapshot.orderAndDeduplicateItems(rawTextItems);
            Set<String> textEntries = new LinkedHashSet<>();
            for (ScreenHierarchySnapshot.ScreenTextItem item : orderedItems) {
                textEntries.add(item.text);
            }

            if (windowTitle.isEmpty() || isGenericAppTitle(activePkg, windowTitle)) {
                if (!discoveredTitle[0].isEmpty() && !isGenericAppTitle(activePkg, discoveredTitle[0])) {
                    windowTitle = discoveredTitle[0];
                } else {
                    String fallbackHeading = pickBestHeadingCandidate(activePkg, orderedItems);
                    if (!fallbackHeading.isEmpty()) {
                        windowTitle = fallbackHeading;
                    }
                }
            }

            List<String> orderedTexts = new ArrayList<>(textEntries);
            String hash = ScreenHierarchySnapshot.computeContentHash(
                    activePkg, windowTitle, orderedTexts, buttonStates);

            long now = System.currentTimeMillis();
            if (!mDeduplicator.shouldEmit(activePkg + "|" + hash, now)) {
                return;
            }

            ScreenHierarchySnapshot snapshot = new ScreenHierarchySnapshot(
                    activePkg,
                    windowTitle,
                    eventTypeName,
                    now,
                    orderedTexts,
                    orderedItems,
                    buttonStates,
                    hash,
                    visitedCount,
                    truncatedFlag[0]
            );

            appendRecentSnapshot(snapshot);
            AccessibilitySyncManager.enqueueSnapshot(this, snapshot);
            Log.i(TAG, snapshot.toCompactJson());
        } catch (Throwable t) {
            Log.e(TAG, "Error capturing UI hierarchy snapshot", t);
        } finally {
            safeRecycle(root);
        }
    }

    /**
     * Iterative BFS traversal avoids stack overflow on deep layouts and recycles every child node.
     */
    private int traverseHierarchyIterative(@NonNull AccessibilityNodeInfo root,
                                         @NonNull List<ScreenHierarchySnapshot.ScreenTextItem> outItems,
                                         @NonNull List<ScreenHierarchySnapshot.ButtonState> outButtons,
                                         @NonNull String[] outDiscoveredTitle,
                                         @NonNull boolean[] outTruncated,
                                         int screenWidth,
                                         int screenHeight) {
        Deque<NodeDepth> queue = new ArrayDeque<>(64);
        queue.add(new NodeDepth(root, 0, false));
        int visited = 0;

        try {
            while (!queue.isEmpty()) {
                if (!mLoggingActive.get()) {
                    outTruncated[0] = true;
                    break;
                }

                NodeDepth current = queue.poll();
                if (current == null || current.node == null) continue;

                AccessibilityNodeInfo node = current.node;
                try {
                    visited++;
                    if (visited > MAX_NODES_PER_SCAN) {
                        outTruncated[0] = true;
                        break;
                    }

                    extractNodeData(node, outItems, outButtons, outDiscoveredTitle, screenWidth, screenHeight);

                    if (current.depth < MAX_TREE_DEPTH) {
                        int childCount = node.getChildCount();
                        for (int i = 0; i < childCount; i++) {
                            if (visited + queue.size() >= MAX_NODES_PER_SCAN) {
                                outTruncated[0] = true;
                                break;
                            }
                            AccessibilityNodeInfo child = node.getChild(i);
                            if (child != null) {
                                queue.add(new NodeDepth(child, current.depth + 1, true));
                            }
                        }
                    } else if (node.getChildCount() > 0) {
                        outTruncated[0] = true;
                    }
                } finally {
                    if (current.recycleOnFinish) {
                        safeRecycle(node);
                    }
                }
            }
        } finally {
            while (!queue.isEmpty()) {
                NodeDepth leftover = queue.poll();
                if (leftover != null && leftover.recycleOnFinish) {
                    safeRecycle(leftover.node);
                }
            }
        }

        return visited;
    }

    private void extractNodeData(@NonNull AccessibilityNodeInfo node,
                                 @NonNull List<ScreenHierarchySnapshot.ScreenTextItem> outItems,
                                 @NonNull List<ScreenHierarchySnapshot.ButtonState> outButtons,
                                 @NonNull String[] outDiscoveredTitle,
                                 int screenWidth,
                                 int screenHeight) {
        if (!node.isVisibleToUser()) {
            return;
        }

        String viewId = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        CharSequence className = node.getClassName();

        String idLower = viewId.toLowerCase(Locale.US);
        boolean isHeading = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading();
        boolean isExcludedTitleId = idLower.contains("search")
                || idLower.contains("clock")
                || idLower.contains("battery")
                || idLower.contains("status_bar")
                || idLower.contains("time")
                || idLower.contains("date");
        boolean isToolbarTitle = !isExcludedTitleId && (idLower.contains("toolbar")
                || idLower.contains("action_bar")
                || idLower.contains("contact_name")
                || idLower.contains("conversation_contact_name")
                || idLower.contains("conversation_title")
                || idLower.contains("thread_title")
                || idLower.contains("chat_title")
                || idLower.contains("header_title")
                || idLower.contains("recipient")
                || idLower.contains("sender")
                || idLower.contains("channel_name")
                || idLower.contains("collapsing_toolbar")
                || idLower.endsWith(":id/title"));
        boolean isMediaNode = ScreenHierarchySnapshot.isMediaClassOrId(className, viewId);
        int boxWidth = bounds.width();
        int boxHeight = bounds.height();
        boolean isLargeMedia = isMediaNode && boxWidth >= 120 && boxHeight >= 120;

        String primaryLabel = "";
        if (outItems.size() < MAX_TEXT_ENTRIES) {
            if (node.isPassword()) {
                primaryLabel = "[REDACTED_PASSWORD]";
                outItems.add(new ScreenHierarchySnapshot.ScreenTextItem(
                        primaryLabel, "input", viewId, bounds.top, bounds.left, bounds.right, bounds.bottom, true));
            } else {
                String text = ScreenHierarchySnapshot.sanitizeText(
                        node.getText(), ScreenHierarchySnapshot.MAX_TEXT_LENGTH);
                String contentDesc = ScreenHierarchySnapshot.sanitizeText(
                        node.getContentDescription(), ScreenHierarchySnapshot.MAX_TEXT_LENGTH);
                String hint = "";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    hint = ScreenHierarchySnapshot.sanitizeText(
                            node.getHintText(), ScreenHierarchySnapshot.MAX_TEXT_LENGTH);
                }

                String chosenText = "";
                if (!text.isEmpty()) {
                    chosenText = text;
                } else if (isMediaNode && !contentDesc.isEmpty()) {
                    chosenText = "[Media] " + contentDesc;
                } else if (isLargeMedia) {
                    chosenText = "[Photo/Media " + boxWidth + "x" + boxHeight + "]";
                } else if (!contentDesc.isEmpty() && (node.getChildCount() <= 3 || !node.isClickable())) {
                    chosenText = contentDesc;
                } else if (!hint.isEmpty() && node.isEditable()) {
                    chosenText = "hint:" + hint;
                }

                if (!chosenText.isEmpty()) {
                    primaryLabel = chosenText;
                    String role = ScreenHierarchySnapshot.classifyNodeRole(
                            bounds.left,
                            bounds.top,
                            bounds.right,
                            bounds.bottom,
                            screenWidth,
                            screenHeight,
                            node.isEditable(),
                            isHeading || isToolbarTitle,
                            isMediaNode,
                            viewId
                    );
                    outItems.add(new ScreenHierarchySnapshot.ScreenTextItem(
                            chosenText,
                            role,
                            viewId,
                            bounds.top,
                            bounds.left,
                            bounds.right,
                            bounds.bottom,
                            node.isEditable()
                    ));
                } else if (!contentDesc.isEmpty()) {
                    primaryLabel = contentDesc;
                }
            }
        }

        if (!primaryLabel.isEmpty() && !node.isPassword() && !isMediaNode && !node.isEditable()) {
            if (isToolbarTitle || (isHeading && outDiscoveredTitle[0].isEmpty())) {
                if (!isExcludedTitleId && primaryLabel.length() <= 90) {
                    if (isToolbarTitle || outDiscoveredTitle[0].isEmpty()) {
                        outDiscoveredTitle[0] = primaryLabel;
                    }
                }
            }
        }

        boolean isButtonControl = ScreenHierarchySnapshot.isButtonLikeClass(className)
                || node.isClickable()
                || node.isCheckable();

        if (isButtonControl && outButtons.size() < MAX_BUTTON_ENTRIES) {
            String stateDesc = "";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                stateDesc = ScreenHierarchySnapshot.sanitizeText(
                        node.getStateDescription(), 64);
            }
            String simpleClass = className != null ? className.toString() : "";
            int lastDot = simpleClass.lastIndexOf('.');
            if (lastDot >= 0 && lastDot < simpleClass.length() - 1) {
                simpleClass = simpleClass.substring(lastDot + 1);
            }

            outButtons.add(new ScreenHierarchySnapshot.ButtonState(
                    viewId,
                    simpleClass,
                    primaryLabel,
                    node.isEnabled(),
                    node.isClickable(),
                    node.isCheckable(),
                    node.isChecked(),
                    node.isSelected(),
                    node.isFocused(),
                    stateDesc
            ));
        }
    }

    @NonNull
    private String resolveActiveWindowTitle(@NonNull String activePackage, @NonNull String eventHintTitle) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            List<AccessibilityWindowInfo> windows = null;
            try {
                windows = getWindows();
                if (windows != null) {
                    for (AccessibilityWindowInfo window : windows) {
                        if (window == null) continue;
                        if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        CharSequence titleSeq = window.getTitle();
                        String title = ScreenHierarchySnapshot.sanitizeText(titleSeq, 128);
                        if (!title.isEmpty()) {
                            AccessibilityNodeInfo winRoot = window.getRoot();
                            try {
                                String winPkg = winRoot != null && winRoot.getPackageName() != null
                                        ? winRoot.getPackageName().toString()
                                        : "";
                                if (winPkg.isEmpty() || winPkg.equals(activePackage)) {
                                    return title;
                                }
                            } finally {
                                safeRecycle(winRoot);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (windows != null) {
                    for (AccessibilityWindowInfo window : windows) {
                        safeRecycleWindow(window);
                    }
                }
            }
        }
        if (!eventHintTitle.isEmpty()) return eventHintTitle;
        return mLastKnownWindowTitle != null ? mLastKnownWindowTitle : "";
    }

    @NonNull
    private String extractEventWindowTitle(@NonNull AccessibilityEvent event) {
        List<CharSequence> textList = event.getText();
        if (textList != null && !textList.isEmpty()) {
            for (CharSequence seq : textList) {
                String sanitized = ScreenHierarchySnapshot.sanitizeText(seq, 128);
                if (!sanitized.isEmpty()) {
                    return sanitized;
                }
            }
        }
        return "";
    }

    @Nullable
    private AccessibilityNodeInfo resolveActiveWindowRoot(@NonNull String expectedPackage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            List<AccessibilityWindowInfo> windows = null;
            AccessibilityNodeInfo matchedRoot = null;
            try {
                windows = getWindows();
                if (windows != null) {
                    for (AccessibilityWindowInfo win : windows) {
                        if (win == null || win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        if (!win.isFocused() && !win.isActive()) continue;
                        AccessibilityNodeInfo root = win.getRoot();
                        if (root != null) {
                            CharSequence pkg = root.getPackageName();
                            if (pkg != null && expectedPackage.equals(pkg.toString())) {
                                matchedRoot = root;
                                break;
                            }
                            safeRecycle(root);
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (windows != null) {
                    for (AccessibilityWindowInfo win : windows) {
                        safeRecycleWindow(win);
                    }
                }
            }
            if (matchedRoot != null) {
                return matchedRoot;
            }
        }
        return safeGetRootInActiveWindow();
    }

    @Nullable
    private AccessibilityNodeInfo safeGetRootInActiveWindow() {
        try {
            return getRootInActiveWindow();
        } catch (Exception e) {
            return null;
        }
    }

    private void appendRecentSnapshot(@NonNull ScreenHierarchySnapshot snapshot) {
        synchronized (mRecentSnapshots) {
            while (mRecentSnapshots.size() >= MAX_RECENT_SNAPSHOTS) {
                mRecentSnapshots.pollFirst();
            }
            mRecentSnapshots.addLast(snapshot);
        }
    }

    private String pickBestHeadingCandidate(@NonNull String pkg,
                                            @NonNull List<ScreenHierarchySnapshot.ScreenTextItem> orderedItems) {
        String headerCandidate = "";
        for (ScreenHierarchySnapshot.ScreenTextItem item : orderedItems) {
            if (item == null || item.editable) continue;
            String txt = item.text != null ? item.text.trim() : "";
            if (txt.isEmpty() || txt.length() > 80) continue;
            if (isGenericAppTitle(pkg, txt)) continue;
            if ("header".equals(item.role)) {
                return txt;
            }
            if (headerCandidate.isEmpty() && "content".equals(item.role) && txt.length() >= 2 && txt.length() <= 48) {
                headerCandidate = txt;
            }
        }
        return headerCandidate;
    }

    private boolean isGenericAppTitle(@NonNull String pkg, @NonNull String title) {
        String t = title.trim().toLowerCase(Locale.US);
        if (t.isEmpty() || t.equals(pkg.toLowerCase(Locale.US))) return true;
        if (t.matches("^\\d{1,2}:\\d{2}(\\s?(am|pm))?$") || t.matches("^\\d{1,3}%$")) return true;
        return t.equals("whatsapp")
                || t.equals("whatsapp business")
                || t.equals("messages")
                || t.equals("messaging")
                || t.equals("sms")
                || t.equals("samsung messages")
                || t.equals("instagram")
                || t.equals("telegram")
                || t.equals("youtube")
                || t.equals("facebook")
                || t.equals("messenger")
                || t.equals("chrome")
                || t.equals("gmail")
                || t.equals("google")
                || t.equals("tiktok")
                || t.equals("snapchat")
                || t.equals("settings")
                || t.equals("active screen")
                || t.equals("home")
                || t.equals("chats")
                || t.equals("updates")
                || t.equals("calls")
                || t.equals("search")
                || t.equals("explore")
                || t.equals("shorts")
                || t.equals("reels")
                || t.equals("you")
                || t.equals("unread")
                || t.equals("navigate up")
                || t.equals("back");
    }

    private boolean isSystemUiPackage(@NonNull String pkg) {
        return "com.android.systemui".equals(pkg);
    }

    private boolean isIgnoredTransientPackage(@NonNull String pkg) {
        return "com.android.systemui".equals(pkg)
                || pkg.contains("inputmethod");
    }

    private synchronized void ensureWorkerExecutor() {
        if (mWorkerExecutor == null || mWorkerExecutor.isShutdown() || mWorkerExecutor.isTerminated()) {
            mWorkerExecutor = new ThreadPoolExecutor(
                    1,
                    1,
                    30L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(WORKER_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "a11y-screen-monitor");
                        t.setDaemon(true);
                        t.setPriority(Thread.NORM_PRIORITY - 1);
                        return t;
                    },
                    new ThreadPoolExecutor.DiscardOldestPolicy()
            );
            mWorkerExecutor.allowCoreThreadTimeOut(true);
        }
    }

    private void registerSystemReceivers() {
        if (!mReceiversRegistered.compareAndSet(false, true)) return;
        try {
            IntentFilter screenFilter = new IntentFilter();
            screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
            screenFilter.addAction(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(mSystemLifecycleReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mSystemLifecycleReceiver, screenFilter);
            }

            IntentFilter pkgFilter = new IntentFilter();
            pkgFilter.addAction(Intent.ACTION_PACKAGE_RESTARTED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            pkgFilter.addDataScheme("package");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(mSystemLifecycleReceiver, pkgFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mSystemLifecycleReceiver, pkgFilter);
            }
        } catch (Exception e) {
            mReceiversRegistered.set(false);
            Log.w(TAG, "Failed registering lifecycle receivers", e);
        }
    }

    private void unregisterSystemReceivers() {
        if (mReceiversRegistered.compareAndSet(true, false)) {
            try {
                unregisterReceiver(mSystemLifecycleReceiver);
            } catch (Exception ignored) {}
        }
    }

    private void registerHostLifecycleCallbacks() {
        if (!mLifecycleRegistered.compareAndSet(false, true)) return;
        Context appCtx = getApplicationContext();
        if (appCtx instanceof Application) {
            ((Application) appCtx).registerActivityLifecycleCallbacks(mHostLifecycleCallbacks);
        } else {
            mLifecycleRegistered.set(false);
        }
    }

    private void unregisterHostLifecycleCallbacks() {
        if (mLifecycleRegistered.compareAndSet(true, false)) {
            Context appCtx = getApplicationContext();
            if (appCtx instanceof Application) {
                ((Application) appCtx).unregisterActivityLifecycleCallbacks(mHostLifecycleCallbacks);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void safeRecycle(@Nullable AccessibilityNodeInfo node) {
        if (node == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                node.recycle();
            } catch (IllegalStateException ignored) {
                // Node already recycled
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void safeRecycleWindow(@Nullable AccessibilityWindowInfo window) {
        if (window == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                window.recycle();
            } catch (IllegalStateException ignored) {}
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_MODERATE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            mDeduplicator.clear();
            synchronized (mRecentSnapshots) {
                mRecentSnapshots.clear();
            }
            Log.w(TAG, "Cleared accessibility caches due to memory pressure level=" + level);
        }
        if (level >= TRIM_MEMORY_COMPLETE) {
            pauseLogging("TRIM_MEMORY_COMPLETE");
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        mDeduplicator.clear();
        synchronized (mRecentSnapshots) {
            mRecentSnapshots.clear();
        }
        cancelPendingDebouncedScan();
        Log.w(TAG, "onLowMemory: cleared accessibility caches and pending scans.");
    }

    @Override
    public void onInterrupt() {
        pauseLogging("SERVICE_INTERRUPTED");
        stopActiveAppSession(mActivePackageName, "SERVICE_INTERRUPTED");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        shutdownAndRelease("SERVICE_UNBOUND");
        return super.onUnbind(intent);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        stopActiveAppSession(mActivePackageName, "TASK_REMOVED");
        if (mStopWhenHostBackgrounded.get()) {
            pauseLogging("HOST_TASK_REMOVED");
        }
    }

    @Override
    public void onDestroy() {
        shutdownAndRelease("SERVICE_DESTROYED");
        super.onDestroy();
    }

    private void shutdownAndRelease(@NonNull String reason) {
        pauseLogging(reason);
        stopActiveAppSession(mActivePackageName, reason);
        unregisterSystemReceivers();
        unregisterHostLifecycleCallbacks();
        mDeduplicator.clear();
        synchronized (mRecentSnapshots) {
            mRecentSnapshots.clear();
        }
        ThreadPoolExecutor executor = mWorkerExecutor;
        mWorkerExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
        if (sInstance == this) {
            sInstance = null;
        }
    }
}
