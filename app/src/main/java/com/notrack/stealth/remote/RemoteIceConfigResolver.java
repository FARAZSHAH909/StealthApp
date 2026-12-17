package com.notrack.stealth.remote;

import com.notrack.stealth.sync.FirebaseHelper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.PeerConnection;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Resolves free Google STUN servers plus optional free/custom TURN relay servers configured
 * by the administrator in Firebase RTDB (`admin_config/webrtc_ice`) for cross-network WebRTC.
 */
public final class RemoteIceConfigResolver {

    private RemoteIceConfigResolver() {}

    public static List<PeerConnection.IceServer> resolveIceServers(String firebaseAuthToken) {
        List<PeerConnection.IceServer> servers = new ArrayList<>();

        // Free enterprise public Google STUN pool
        servers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        servers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        servers.add(PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer());
        servers.add(PeerConnection.IceServer.builder("stun:stun3.l.google.com:19302").createIceServer());

        HttpURLConnection conn = null;
        try {
            String authParam = firebaseAuthToken != null && !firebaseAuthToken.isEmpty()
                    ? "?auth=" + URLEncoder.encode(firebaseAuthToken, "UTF-8")
                    : "";
            URL url = new URL(FirebaseHelper.RTDB_URL + "admin_config/webrtc_ice.json" + authParam);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);

            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                String raw = sb.toString().trim();
                if (!raw.isEmpty() && !"null".equals(raw)) {
                    JSONObject obj = new JSONObject(raw);
                    appendCustomIceFromConfig(servers, obj);

                    // Optional Metered / OpenRelay dynamic API URL returning ICE JSON array
                    String meteredUrl = safeOptString(obj, "metered_api_url");
                    if (meteredUrl.startsWith("https://")) {
                        fetchDynamicIceArray(servers, meteredUrl);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall back cleanly to free Google STUN servers
        } finally {
            if (conn != null) conn.disconnect();
        }

        return servers;
    }

    private static String safeOptString(JSONObject obj, String key) {
        if (obj == null || key == null) return "";
        String val = obj.optString(key, "");
        return val != null ? val.trim() : "";
    }

    public static void appendCustomIceFromConfig(List<PeerConnection.IceServer> out, JSONObject obj) {
        if (out == null || obj == null) return;
        String turnUrlsRaw = safeOptString(obj, "turn_urls");
        String turnUser = safeOptString(obj, "turn_username");
        String turnCred = safeOptString(obj, "turn_credential");
        if (turnUrlsRaw.isEmpty()) return;

        String[] parts = turnUrlsRaw.split("[,\\n]+");
        for (String u : parts) {
            String clean = u.trim();
            if (!clean.isEmpty()) {
                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(Collections.singletonList(clean));
                if (!turnUser.isEmpty()) b.setUsername(turnUser);
                if (!turnCred.isEmpty()) b.setPassword(turnCred);
                out.add(b.createIceServer());
            }
        }
    }

    private static void fetchDynamicIceArray(List<PeerConnection.IceServer> out, String apiUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(apiUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            if (conn.getResponseCode() != 200) return;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONArray arr = new JSONArray(sb.toString().trim());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                List<String> urls = new ArrayList<>();
                JSONArray urlArr = item.optJSONArray("urls");
                if (urlArr != null) {
                    for (int j = 0; j < urlArr.length(); j++) {
                        String u = urlArr.optString(j, "");
                        if (u != null && !u.trim().isEmpty()) urls.add(u.trim());
                    }
                } else {
                    String single = safeOptString(item, "urls");
                    if (!single.isEmpty()) urls.add(single);
                }
                if (urls.isEmpty()) continue;

                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(urls);
                String username = safeOptString(item, "username");
                String cred = safeOptString(item, "credential");
                if (!username.isEmpty()) b.setUsername(username);
                if (!cred.isEmpty()) b.setPassword(cred);
                out.add(b.createIceServer());
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
