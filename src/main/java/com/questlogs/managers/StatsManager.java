package com.questlogs.managers;

import com.questlogs.QuestLogsPlugin;
import com.questlogs.database.DatabaseManager;
import com.questlogs.models.PlayerStats;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Manages player statistics using SQLite database for better performance
 */
public class StatsManager {
    
    private final QuestLogsPlugin plugin;
    private final Logger logger;
    private final DatabaseManager database;
    
    // Cache of player stats (playerId -> PlayerStats)
    private final Map<UUID, PlayerStats> playerStats;
    
    // Copies waiting to be written (playerId -> newest copy). A copy is taken out and
    // written under saveLock, so an older one can never overwrite a newer one.
    private final Map<UUID, PlayerStats> pendingSaves;
    private final Object saveLock = new Object();
    
    public StatsManager(QuestLogsPlugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.database = new DatabaseManager(plugin);
        this.playerStats = new HashMap<>();
        this.pendingSaves = new ConcurrentHashMap<>();
        
        loadStats();
        
        // Auto-save stats periodically
        int saveInterval = plugin.getConfig().getInt("auto-save-interval", 300) * 20; // Convert seconds to ticks
        plugin.getServer().getScheduler().runTaskTimer(plugin, 
            this::autoSave, saveInterval, saveInterval);
    }
    
    /**
     * Get or create player stats (loads from database if not in cache)
     */
    public PlayerStats getPlayerStats(UUID playerId) {
        return playerStats.computeIfAbsent(playerId, id -> database.loadPlayerStats(id));
    }
    
    /**
     * Get all player stats
     */
    public Collection<PlayerStats> getAllStats() {
        return new ArrayList<>(playerStats.values());
    }
    
    /**
     * Load stats from SQLite database
     */
    public void loadStats() {
        playerStats.clear();
        
        // Load all player IDs from database
        Set<UUID> allPlayerIds = database.getAllPlayerIds();
        
        logger.info("Found " + allPlayerIds.size() + " players in database");
        
        // Note: We don't load all stats into memory immediately
        // Stats are loaded on-demand when getPlayerStats() is called
        // This is much more memory-efficient for large servers
    }
    
    /**
     * Save all changed stats to SQLite database now, on the calling (main) thread
     */
    public void saveStats() {
        copyChangedStats();
        writePendingSaves();
    }
    
    /**
     * Save all changed stats without holding up the main thread: only the copies are made here
     */
    private void autoSave() {
        copyChangedStats();
        if (!pendingSaves.isEmpty()) {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, this::writePendingSaves);
        }
    }
    
    private void copyChangedStats() {
        for (PlayerStats stats : playerStats.values()) {
            if (stats.isChanged()) {
                pendingSaves.put(stats.getPlayerId(), stats.copyForSaving());
            }
        }
    }
    
    private void writePendingSaves() {
        int savedCount = 0;
        
        for (UUID playerId : new ArrayList<>(pendingSaves.keySet())) {
            if (writePendingSave(playerId)) {
                savedCount++;
            }
        }
        
        if (savedCount > 0) {
            logger.info("Saved stats for " + savedCount + " players to database");
        }
    }
    
    private boolean writePendingSave(UUID playerId) {
        synchronized (saveLock) {
            PlayerStats stats = pendingSaves.remove(playerId);
            if (stats == null) {
                return false; // Already written by another save
            }
            if (!database.savePlayerStats(stats)) {
                pendingSaves.putIfAbsent(playerId, stats); // Try again with the next auto-save
                return false;
            }
            return true;
        }
    }
    
    /**
     * Save stats for a specific player only, without holding up the main thread
     * This is more efficient than saveStats() when only one player's data changed
     */
    public void savePlayerStats(UUID playerId) {
        PlayerStats stats = playerStats.get(playerId);
        if (stats != null) {
            pendingSaves.put(playerId, stats.copyForSaving());
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                if (writePendingSave(playerId)) {
                    logger.info("Saved stats for player " + playerId + " to database");
                }
            });
        } else {
            logger.warning("Could not save stats for player " + playerId + " - not found in cache");
        }
    }
    
    /**
     * Clear stats for a specific player
     */
    public void clearPlayerStats(UUID playerId) {
        // Save new empty stats to clear database
        playerStats.put(playerId, new PlayerStats(playerId));
        savePlayerStats(playerId);
    }
    
    /**
     * Clear all stats
     */
    public void clearAllStats() {
        playerStats.clear();
        logger.warning("clearAllStats() called - this only clears cache. Database remains intact.");
        // To truly clear all stats, would need to execute DELETE FROM all tables
    }
    
    /**
     * Close database connection (called on plugin disable)
     */
    public void close() {
        saveStats(); // Save any pending changes
        database.close();
    }
    
    /**
     * Get database manager for advanced operations
     */
    public DatabaseManager getDatabase() {
        return database;
    }
}

