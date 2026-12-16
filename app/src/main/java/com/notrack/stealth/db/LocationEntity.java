package com.notrack.stealth.db;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/**
 * OFFLINE LOCATION STORE-AND-FORWARD ENTITY (Plaintext GPS Coordinates)
 *
 * Persists captured locations in local Room/SQLite when offline and flushes
 * them chronologically to Firebase RTDB once network connectivity returns.
 */
@Entity(
    tableName = "location_history",
    indices = {
        @Index(value = {"sync_status", "timestamp"})
    }
)
public class LocationEntity {

    @PrimaryKey(autoGenerate = true)
    public long id;

    @ColumnInfo(name = "device_id")
    public String deviceId;

    @ColumnInfo(name = "latitude")
    public double latitude;

    @ColumnInfo(name = "longitude")
    public double longitude;

    @ColumnInfo(name = "accuracy")
    public float accuracy;

    @ColumnInfo(name = "altitude")
    public double altitude;

    @ColumnInfo(name = "speed")
    public float speed;

    @ColumnInfo(name = "bearing")
    public float bearing;

    @ColumnInfo(name = "provider")
    public String provider;

    @ColumnInfo(name = "device_model")
    public String deviceModel;

    @ColumnInfo(name = "timestamp")
    public long timestamp;

    @ColumnInfo(name = "fix_time")
    public long fixTime;

    @ColumnInfo(name = "sync_status")
    public boolean syncStatus;

    public LocationEntity(String deviceId, double latitude, double longitude, float accuracy,
                          double altitude, float speed, float bearing, String provider,
                          String deviceModel, long timestamp, long fixTime, boolean syncStatus) {
        this.deviceId = deviceId;
        this.latitude = latitude;
        this.longitude = longitude;
        this.accuracy = accuracy;
        this.altitude = altitude;
        this.speed = speed;
        this.bearing = bearing;
        this.provider = provider;
        this.deviceModel = deviceModel;
        this.timestamp = timestamp;
        this.fixTime = fixTime;
        this.syncStatus = syncStatus;
    }
}
