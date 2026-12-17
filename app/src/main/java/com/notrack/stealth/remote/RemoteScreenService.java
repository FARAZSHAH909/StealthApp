package com.notrack.stealth.remote;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.ChildEventListener;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;
import com.notrack.stealth.R;
import com.notrack.stealth.accessibility.FullScreenMonitorAccessibilityService;

import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Foreground MediaProjection service powering WebRTC cross-network low-latency screen sharing
 * and WebRTC DataChannel remote gesture control. Shuts down completely on disconnect or timeout
 * so idle battery/CPU usage stays at zero.
 */
public class RemoteScreenService extends Service {

    private static final String TAG = "RemoteScreenService";
    private static final String CHANNEL_ID = "remote_screen_session_channel";
    private static final int NOTIFICATION_ID = 9402;

    public static final String ACTION_START_STREAM = "com.notrack.stealth.ACTION_START_REMOTE_STREAM";
    public static final String ACTION_STOP_STREAM = "com.notrack.stealth.ACTION_STOP_REMOTE_STREAM";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_REQUEST_ID = "request_id";

    private static final long HEARTBEAT_TIMEOUT_MS = 35_000L;

    private final ExecutorService mSignalingExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService mPollExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> mSeenViewerIceKeys = Collections.synchronizedSet(new HashSet<>());
    private ScheduledFuture<?> mRestPollTask;

    private EglBase mEglBase;
    private PeerConnectionFactory mFactory;
    private PeerConnection mPeerConnection;
    private ScreenCapturerAndroid mScreenCapturer;
    private SurfaceTextureHelper mSurfaceHelper;
    private VideoSource mVideoSource;
    private VideoTrack mVideoTrack;
    private DataChannel mControlChannel;

    private DatabaseReference mSessionRef;
    private ValueEventListener mAnswerListener;
    private ValueEventListener mCommandListener;
    private ChildEventListener mViewerIceListener;
    private String mActiveRequestId = "";
    private volatile long mLastHeartbeatAt = 0L;

    private final Runnable mHeartbeatWatchdog = new Runnable() {
        @Override
        public void run() {
            if (mLastHeartbeatAt > 0 && (System.currentTimeMillis() - mLastHeartbeatAt) > HEARTBEAT_TIMEOUT_MS) {
                Log.i(TAG, "Dashboard viewer heartbeat timed out; releasing WebRTC encoder cleanly.");
                teardownAndStop("VIEWER_DISCONNECTED");
                return;
            }
            mMainHandler.postDelayed(this, 8000L);
        }
    };

    public static void stopSession(Context context, String reason) {
        if (context == null) return;
        try {
            Intent stopIntent = new Intent(context, RemoteScreenService.class);
            stopIntent.setAction(ACTION_STOP_STREAM);
            context.startService(stopIntent);
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP_STREAM.equals(intent.getAction())) {
            teardownAndStop("STOPPED");
            return START_NOT_STICKY;
        }

        if (ACTION_START_STREAM.equals(intent.getAction())) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            mActiveRequestId = intent.getStringExtra(EXTRA_REQUEST_ID);
            if (resultCode != Activity.RESULT_OK || data == null) {
                teardownAndStop("INVALID_PROJECTION_INTENT");
                return START_NOT_STICKY;
            }

            startCompliantForegroundNotification();
            mLastHeartbeatAt = System.currentTimeMillis();
            mMainHandler.removeCallbacks(mHeartbeatWatchdog);
            mMainHandler.postDelayed(mHeartbeatWatchdog, 10_000L);

            mSignalingExecutor.execute(() -> startWebRtcPipeline(data));
        }

        return START_NOT_STICKY;
    }

    private void startCompliantForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Remote Screen Session",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Visible indicator while remote screen viewing is active.");
            nm.createNotificationChannel(ch);
        }

        Intent stopIntent = new Intent(this, RemoteScreenService.class);
        stopIntent.setAction(ACTION_STOP_STREAM);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPi = PendingIntent.getService(this, 9403, stopIntent, piFlags);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_shield_safety)
                .setContentTitle("Remote Live Session Active")
                .setContentText("Screen view is streaming to your authorized Dashboard.")
                .setOngoing(true)
                .addAction(0, "Stop", stopPi)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void startWebRtcPipeline(Intent projectionData) {
        try {
            cleanupPeerResourcesOnly();

            String deviceId = RemoteSignalingManager.fetchDeviceId(this);
            try {
                mSessionRef = FirebaseDatabase.getInstance(com.notrack.stealth.sync.FirebaseHelper.RTDB_URL)
                        .getReference("remote_sessions")
                        .child(deviceId);

                // Clear old ICE/SDP state while preserving active request metadata
                Map<String, Object> initUpdate = new HashMap<>();
                initUpdate.put("state", "CONNECTING");
                initUpdate.put("offer", null);
                initUpdate.put("answer", null);
                initUpdate.put("ice_device", null);
                initUpdate.put("ice_viewer", null);
                initUpdate.put("accessibility_ready", FullScreenMonitorAccessibilityService.getInstance() != null);
                initUpdate.put("updated_at", System.currentTimeMillis());
                mSessionRef.updateChildren(initUpdate);
            } catch (Throwable ignored) {
                // FirebaseApp SDK not initialized in .staging process; HTTP REST signaling handles full flow cleanly
                mSessionRef = null;
            }
            try {
                JSONObject restInit = new JSONObject();
                restInit.put("state", "CONNECTING");
                restInit.put("offer", JSONObject.NULL);
                restInit.put("answer", JSONObject.NULL);
                restInit.put("ice_device", JSONObject.NULL);
                restInit.put("ice_viewer", JSONObject.NULL);
                restInit.put("accessibility_ready", FullScreenMonitorAccessibilityService.getInstance() != null);
                restInit.put("updated_at", System.currentTimeMillis());
                RemoteSignalingManager.patchRemoteSessionRestAsync(this, restInit);
            } catch (Throwable ignored) {}

            String fbToken = null;
            try {
                if (FirebaseAuth.getInstance().getCurrentUser() != null) {
                    fbToken = com.google.android.gms.tasks.Tasks.await(
                            FirebaseAuth.getInstance().getCurrentUser().getIdToken(false),
                            3, java.util.concurrent.TimeUnit.SECONDS).getToken();
                }
            } catch (Throwable ignored) {}

            List<PeerConnection.IceServer> iceServers = RemoteIceConfigResolver.resolveIceServers(fbToken);

            mEglBase = EglBase.create();
            PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(getApplicationContext())
                            .setEnableInternalTracer(false)
                            .createInitializationOptions()
            );

            DefaultVideoEncoderFactory encoderFactory =
                    new DefaultVideoEncoderFactory(mEglBase.getEglBaseContext(), true, true);
            DefaultVideoDecoderFactory decoderFactory =
                    new DefaultVideoDecoderFactory(mEglBase.getEglBaseContext());

            mFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory();

            DisplayMetrics dm = getResources().getDisplayMetrics();
            int rawW = dm != null && dm.widthPixels > 0 ? dm.widthPixels : 1080;
            int rawH = dm != null && dm.heightPixels > 0 ? dm.heightPixels : 2400;
            // 540p @ 30fps matches hardware encoder bandwidth with near-zero frame lag & light battery load
            int targetW = 540;
            int targetH = Math.max(540, (int) Math.round(targetW * ((double) rawH / rawW)));
            // Keep dimensions even for hardware encoders
            targetH = targetH - (targetH % 2);

            mScreenCapturer = new ScreenCapturerAndroid(projectionData, new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    teardownAndStop("PROJECTION_STOPPED_BY_SYSTEM");
                }
            });

            mSurfaceHelper = SurfaceTextureHelper.create("WebRTCScreenCap", mEglBase.getEglBaseContext());
            mVideoSource = mFactory.createVideoSource(true);
            mScreenCapturer.initialize(mSurfaceHelper, getApplicationContext(), mVideoSource.getCapturerObserver());
            mScreenCapturer.startCapture(targetW, targetH, 30);

            mVideoTrack = mFactory.createVideoTrack("ARDAMSv0", mVideoSource);
            mVideoTrack.setEnabled(true);

            PeerConnection.RTCConfiguration rtcConfig = new PeerConnection.RTCConfiguration(iceServers);
            rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            rtcConfig.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;

            mPeerConnection = mFactory.createPeerConnection(rtcConfig, new PeerConnection.Observer() {
                @Override
                public void onSignalingChange(PeerConnection.SignalingState signalingState) {}

                @Override
                public void onIceConnectionChange(PeerConnection.IceConnectionState newState) {
                    if (newState == PeerConnection.IceConnectionState.CONNECTED) {
                        publishState("STREAMING", "Connected at adaptive 720p WebRTC");
                    } else if (newState == PeerConnection.IceConnectionState.FAILED) {
                        if (mPeerConnection != null) {
                            mPeerConnection.restartIce();
                        }
                    } else if (newState == PeerConnection.IceConnectionState.DISCONNECTED) {
                        publishState("RECONNECTING", "Network shifted; negotiating path");
                    }
                }

                @Override
                public void onIceConnectionReceivingChange(boolean b) {}

                @Override
                public void onIceGatheringChange(PeerConnection.IceGatheringState iceGatheringState) {}

                @Override
                public void onIceCandidate(IceCandidate candidate) {
                    if (candidate == null) return;
                    if (mSessionRef != null) {
                        try {
                            Map<String, Object> iceMap = new HashMap<>();
                            iceMap.put("candidate", candidate.sdp);
                            iceMap.put("sdpMid", candidate.sdpMid);
                            iceMap.put("sdpMLineIndex", candidate.sdpMLineIndex);
                            mSessionRef.child("ice_device").push().setValue(iceMap);
                        } catch (Throwable ignored) {}
                    }
                    try {
                        JSONObject restIce = new JSONObject();
                        restIce.put("candidate", candidate.sdp);
                        restIce.put("sdpMid", candidate.sdpMid);
                        restIce.put("sdpMLineIndex", candidate.sdpMLineIndex);
                        RemoteSignalingManager.putRemoteSessionChildRestAsync(
                                RemoteScreenService.this, "ice_device", true, restIce);
                    } catch (Throwable ignored) {}
                }

                @Override
                public void onIceCandidatesRemoved(IceCandidate[] iceCandidates) {}

                @Override
                public void onAddStream(MediaStream mediaStream) {}

                @Override
                public void onRemoveStream(MediaStream mediaStream) {}

                @Override
                public void onDataChannel(DataChannel dc) {
                    attachControlChannel(dc);
                }

                @Override
                public void onRenegotiationNeeded() {}

                @Override
                public void onAddTrack(RtpReceiver rtpReceiver, MediaStream[] mediaStreams) {}
            });

            if (mPeerConnection == null) {
                teardownAndStop("PEER_CONNECTION_NULL");
                return;
            }

            RtpSender videoSender = mPeerConnection.addTrack(mVideoTrack, Collections.singletonList("remote_screen_stream"));
            applyAdaptiveBitrateCap(videoSender);

            DataChannel.Init dcInit = new DataChannel.Init();
            dcInit.ordered = true;
            mControlChannel = mPeerConnection.createDataChannel("controls", dcInit);
            attachControlChannel(mControlChannel);

            attachSignalingListeners();
            createAndPublishOffer();
        } catch (Throwable t) {
            Log.e(TAG, "Failed starting WebRTC capture pipeline", t);
            teardownAndStop("START_ERROR:" + t.getMessage());
        }
    }

    private void applyAdaptiveBitrateCap(RtpSender sender) {
        if (sender == null) return;
        try {
            RtpParameters params = sender.getParameters();
            if (params != null && params.encodings != null) {
                params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE;
                for (RtpParameters.Encoding enc : params.encodings) {
                    enc.maxBitrateBps = 2_000_000;
                    enc.minBitrateBps = 350_000;
                    enc.maxFramerate = 30;
                }
                sender.setParameters(params);
            }
        } catch (Throwable ignored) {}
    }

    private void attachControlChannel(DataChannel dc) {
        if (dc == null) return;
        dc.registerObserver(new DataChannel.Observer() {
            @Override
            public void onBufferedAmountChange(long l) {}

            @Override
            public void onStateChange() {}

            @Override
            public void onMessage(DataChannel.Buffer buffer) {
                if (buffer == null || buffer.data == null) return;
                ByteBuffer data = buffer.data;
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                String msg = new String(bytes, StandardCharsets.UTF_8);
                RemoteGestureExecutor.handleCommandJson(msg);
            }
        });
    }

    private void createAndPublishOffer() {
        if (mPeerConnection == null) return;
        MediaConstraints constraints = new MediaConstraints();
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"));
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"));

        mPeerConnection.createOffer(new SimpleSdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                if (mPeerConnection == null) return;
                mPeerConnection.setLocalDescription(new SimpleSdpObserver() {
                    @Override
                    public void onSetSuccess() {
                        if (mSessionRef != null) {
                            try {
                                Map<String, Object> offerMap = new HashMap<>();
                                offerMap.put("type", sdp.type.canonicalForm());
                                offerMap.put("sdp", sdp.description);
                                offerMap.put("request_id", mActiveRequestId);
                                mSessionRef.child("offer").setValue(offerMap);
                            } catch (Throwable ignored) {}
                        }
                        try {
                            JSONObject restOffer = new JSONObject();
                            restOffer.put("type", sdp.type.canonicalForm());
                            restOffer.put("sdp", sdp.description);
                            restOffer.put("request_id", mActiveRequestId);
                            RemoteSignalingManager.putRemoteSessionChildRestAsync(
                                    RemoteScreenService.this, "offer", false, restOffer);
                        } catch (Throwable ignored) {}
                        publishState("OFFER_SENT", "Waiting for Dashboard WebRTC answer");
                    }
                }, sdp);
            }
        }, constraints);
    }

    private void applyRemoteAnswerIfNeeded(String typeStr, String sdpStr) {
        if (sdpStr == null || typeStr == null || mPeerConnection == null) return;
        if (mPeerConnection.getRemoteDescription() != null) return;
        SessionDescription answer = new SessionDescription(
                SessionDescription.Type.fromCanonicalForm(typeStr), sdpStr);
        mSignalingExecutor.execute(() -> {
            if (mPeerConnection != null && mPeerConnection.getRemoteDescription() == null) {
                mPeerConnection.setRemoteDescription(new SimpleSdpObserver(), answer);
            }
        });
    }

    private void applyViewerIceIfNew(String key, String cand, String sdpMid, Integer mLine) {
        if (cand == null || sdpMid == null || mLine == null || mPeerConnection == null) return;
        if (key != null && !mSeenViewerIceKeys.add(key)) return;
        IceCandidate ice = new IceCandidate(sdpMid, mLine, cand);
        mSignalingExecutor.execute(() -> {
            if (mPeerConnection != null) mPeerConnection.addIceCandidate(ice);
        });
    }

    private void attachSignalingListeners() {
        if (mSessionRef != null) {
            try {
                mAnswerListener = new ValueEventListener() {
                    @Override
                    public void onDataChange(@NonNull DataSnapshot snapshot) {
                        applyRemoteAnswerIfNeeded(
                                snapshot.child("type").getValue(String.class),
                                snapshot.child("sdp").getValue(String.class)
                        );
                    }

                    @Override
                    public void onCancelled(@NonNull DatabaseError error) {}
                };
                mSessionRef.child("answer").addValueEventListener(mAnswerListener);

                mViewerIceListener = new ChildEventListener() {
                    @Override
                    public void onChildAdded(@NonNull DataSnapshot snapshot, String prev) {
                        applyViewerIceIfNew(
                                snapshot.getKey(),
                                snapshot.child("candidate").getValue(String.class),
                                snapshot.child("sdpMid").getValue(String.class),
                                snapshot.child("sdpMLineIndex").getValue(Integer.class)
                        );
                    }

                    @Override public void onChildChanged(@NonNull DataSnapshot snapshot, String prev) {}
                    @Override public void onChildRemoved(@NonNull DataSnapshot snapshot) {}
                    @Override public void onChildMoved(@NonNull DataSnapshot snapshot, String prev) {}
                    @Override public void onCancelled(@NonNull DatabaseError error) {}
                };
                mSessionRef.child("ice_viewer").addChildEventListener(mViewerIceListener);

                mCommandListener = new ValueEventListener() {
                    @Override
                    public void onDataChange(@NonNull DataSnapshot snapshot) {
                        String cmd = snapshot.child("command").getValue(String.class);
                        Long hb = snapshot.child("heartbeat_at").getValue(Long.class);
                        if (hb != null && hb > 0) mLastHeartbeatAt = System.currentTimeMillis();
                        if ("STOP".equalsIgnoreCase(cmd)) {
                            teardownAndStop("STOPPED_BY_DASHBOARD");
                        }
                    }

                    @Override
                    public void onCancelled(@NonNull DatabaseError error) {}
                };
                mSessionRef.addValueEventListener(mCommandListener);
            } catch (Throwable ignored) {}
        }

        final String deviceId = RemoteSignalingManager.fetchDeviceId(this);
        if (mRestPollTask != null) {
            mRestPollTask.cancel(false);
        }
        mRestPollTask = mPollExecutor.scheduleWithFixedDelay(() -> {
            try {
                if (mPeerConnection == null) return;
                String raw = RemoteSignalingManager.requestRtdbRestSync(
                        "remote_sessions/" + deviceId, "GET", null, null);
                if (raw == null || raw.isEmpty() || "null".equals(raw.trim())) return;
                JSONObject obj = new JSONObject(raw);
                String cmd = obj.optString("command", "");
                if ("STOP".equalsIgnoreCase(cmd)) {
                    teardownAndStop("STOPPED_BY_DASHBOARD");
                    return;
                }
                long hb = obj.optLong("heartbeat_at", 0L);
                if (hb > 0L) mLastHeartbeatAt = System.currentTimeMillis();

                JSONObject ansObj = obj.optJSONObject("answer");
                if (ansObj != null) {
                    applyRemoteAnswerIfNeeded(ansObj.optString("type", null), ansObj.optString("sdp", null));
                }
                JSONObject iceViewer = obj.optJSONObject("ice_viewer");
                if (iceViewer != null) {
                    Iterator<String> it = iceViewer.keys();
                    while (it.hasNext()) {
                        String key = it.next();
                        JSONObject c = iceViewer.optJSONObject(key);
                        if (c != null && c.has("candidate") && c.has("sdpMid") && c.has("sdpMLineIndex")) {
                            applyViewerIceIfNew(
                                    key,
                                    c.optString("candidate", null),
                                    c.optString("sdpMid", null),
                                    c.optInt("sdpMLineIndex", 0)
                            );
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }, 1200L, 1200L, TimeUnit.MILLISECONDS);
    }

    private void publishState(String state, String detail) {
        RemoteSignalingManager.publishSessionState(this, state, detail);
    }

    private void cleanupPeerResourcesOnly() {
        try {
            if (mRestPollTask != null) {
                mRestPollTask.cancel(false);
                mRestPollTask = null;
            }
        } catch (Throwable ignored) {}
        mSeenViewerIceKeys.clear();
        try {
            if (mSessionRef != null) {
                if (mAnswerListener != null) mSessionRef.child("answer").removeEventListener(mAnswerListener);
                if (mViewerIceListener != null) mSessionRef.child("ice_viewer").removeEventListener(mViewerIceListener);
                if (mCommandListener != null) mSessionRef.removeEventListener(mCommandListener);
            }
        } catch (Throwable ignored) {}
        mAnswerListener = null;
        mViewerIceListener = null;
        mCommandListener = null;

        try {
            if (mControlChannel != null) mControlChannel.dispose();
        } catch (Throwable ignored) {}
        mControlChannel = null;

        try {
            if (mScreenCapturer != null) {
                mScreenCapturer.stopCapture();
                mScreenCapturer.dispose();
            }
        } catch (Throwable ignored) {}
        mScreenCapturer = null;

        try {
            if (mVideoTrack != null) mVideoTrack.dispose();
        } catch (Throwable ignored) {}
        mVideoTrack = null;

        try {
            if (mVideoSource != null) mVideoSource.dispose();
        } catch (Throwable ignored) {}
        mVideoSource = null;

        try {
            if (mSurfaceHelper != null) mSurfaceHelper.dispose();
        } catch (Throwable ignored) {}
        mSurfaceHelper = null;

        try {
            if (mPeerConnection != null) mPeerConnection.close();
        } catch (Throwable ignored) {}
        mPeerConnection = null;

        try {
            if (mFactory != null) mFactory.dispose();
        } catch (Throwable ignored) {}
        mFactory = null;

        try {
            if (mEglBase != null) mEglBase.release();
        } catch (Throwable ignored) {}
        mEglBase = null;
    }

    private void teardownAndStop(String reason) {
        mMainHandler.removeCallbacks(mHeartbeatWatchdog);
        mSignalingExecutor.execute(() -> {
            cleanupPeerResourcesOnly();
            publishState("IDLE", reason);
            mMainHandler.post(() -> {
                try {
                    stopForeground(true);
                } catch (Throwable ignored) {}
                stopSelf();
            });
        });
    }

    @Override
    public void onDestroy() {
        mMainHandler.removeCallbacks(mHeartbeatWatchdog);
        mSignalingExecutor.execute(this::cleanupPeerResourcesOnly);
        mSignalingExecutor.shutdown();
        mPollExecutor.shutdownNow();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sessionDescription) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String s) {}
        @Override public void onSetFailure(String s) {}
    }
}
