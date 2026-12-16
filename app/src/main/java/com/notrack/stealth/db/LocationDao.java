package com.notrack.stealth.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface LocationDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    long insert(LocationEntity entity);

    @Query("SELECT * FROM location_history WHERE sync_status = 0 ORDER BY timestamp ASC LIMIT :limit")
    List<LocationEntity> getUnsyncedLocations(int limit);

    @Query("UPDATE location_history SET sync_status = 1 WHERE id IN (:ids)")
    void markAsSynced(List<Long> ids);

    @Query("SELECT COUNT(*) FROM location_history WHERE sync_status = 0")
    int getPendingCount();

    @Query("DELETE FROM location_history WHERE sync_status = 1 AND timestamp < :olderThanMs")
    void pruneOldSynced(long olderThanMs);
}
