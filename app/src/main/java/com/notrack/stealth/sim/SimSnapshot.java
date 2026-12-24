package com.notrack.stealth.sim;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable representation of active SIM slots (subscriptionId, slotIndex, carrierName, number, mcc/mnc).
 */
public final class SimSnapshot {

    public static final class SlotInfo {
        public final int slotIndex;
        public final int subscriptionId;
        @NonNull public final String carrierName;
        @NonNull public final String phoneNumber;
        @NonNull public final String mccMnc;

        public SlotInfo(int slotIndex, int subscriptionId, @NonNull String carrierName,
                        @NonNull String phoneNumber, @NonNull String mccMnc) {
            this.slotIndex = slotIndex;
            this.subscriptionId = subscriptionId;
            this.carrierName = carrierName;
            this.phoneNumber = phoneNumber;
            this.mccMnc = mccMnc;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("slot", slotIndex);
            obj.put("sub_id", subscriptionId);
            obj.put("carrier", carrierName);
            obj.put("number", phoneNumber);
            obj.put("mcc_mnc", mccMnc);
            return obj;
        }

        public static SlotInfo fromJson(JSONObject obj) {
            return new SlotInfo(
                    obj.optInt("slot", 0),
                    obj.optInt("sub_id", -1),
                    obj.optString("carrier", ""),
                    obj.optString("number", ""),
                    obj.optString("mcc_mnc", "")
            );
        }

        public boolean matches(@NonNull SlotInfo other) {
            return slotIndex == other.slotIndex
                    && subscriptionId == other.subscriptionId
                    && carrierName.equals(other.carrierName)
                    && mccMnc.equals(other.mccMnc);
        }
    }

    public final int simState;
    @NonNull public final List<SlotInfo> slots;

    public SimSnapshot(int simState, @NonNull List<SlotInfo> slots) {
        this.simState = simState;
        this.slots = slots;
    }

    @NonNull
    public String toJsonString() {
        try {
            JSONObject root = new JSONObject();
            root.put("sim_state", simState);
            JSONArray arr = new JSONArray();
            for (SlotInfo s : slots) {
                arr.put(s.toJson());
            }
            root.put("slots", arr);
            return root.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    @NonNull
    public static SimSnapshot fromJsonString(@NonNull String raw) {
        List<SlotInfo> list = new ArrayList<>();
        int state = 0;
        try {
            JSONObject root = new JSONObject(raw);
            state = root.optInt("sim_state", 0);
            JSONArray arr = root.optJSONArray("slots");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    list.add(SlotInfo.fromJson(arr.getJSONObject(i)));
                }
            }
        } catch (Throwable ignored) {
        }
        return new SimSnapshot(state, list);
    }

    public boolean differsFrom(@NonNull SimSnapshot baseline) {
        if (slots.size() != baseline.slots.size()) {
            return true;
        }
        for (int i = 0; i < slots.size(); i++) {
            if (!slots.get(i).matches(baseline.slots.get(i))) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    public String toReadableSummary() {
        if (slots.isEmpty()) {
            return "No active SIM detected (simState=" + simState + ")";
        }
        StringBuilder sb = new StringBuilder();
        for (SlotInfo s : slots) {
            sb.append("Slot ").append(s.slotIndex + 1)
                    .append(": Carrier=").append(s.carrierName.isEmpty() ? "Unknown" : s.carrierName)
                    .append(", Number=").append(s.phoneNumber.isEmpty() ? "Hidden by carrier" : s.phoneNumber)
                    .append(", SubID=").append(s.subscriptionId)
                    .append(", MCC/MNC=").append(s.mccMnc)
                    .append("\n");
        }
        return sb.toString().trim();
    }
}
