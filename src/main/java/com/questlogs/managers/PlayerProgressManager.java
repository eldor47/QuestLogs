package com.questlogs.managers;

import com.questlogs.QuestLogsPlugin;
import com.questlogs.models.PlayerQuestProgress;
import com.questlogs.models.Quest;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;

public class PlayerProgressManager {
    
    // Longest time progress may stay unsaved, in seconds
    private static final int MAX_SAVE_INTERVAL = 30;
    
    private final QuestLogsPlugin plugin;
    private final Map<UUID, PlayerQuestProgress> playerProgress;
    private File progressFile;
    
    // Progress changes are only marked here and written in batches (see autoSave).
    // Every snapshot gets a version, so an older one can never overwrite a newer one.
    private final Object saveLock = new Object(); // Guards the progress file and savedVersion
    private volatile boolean dirty;
    private long snapshotVersion; // Main thread only
    private long savedVersion;
    
    public PlayerProgressManager(QuestLogsPlugin plugin) {
        this.plugin = plugin;
        this.playerProgress = new HashMap<>();
        this.progressFile = new File(plugin.getDataFolder(), "progress.yml");
        
        // Write changed progress periodically
        int interval = plugin.getConfig().getInt("auto-save-interval", 300);
        long saveTicks = Math.max(1, Math.min(interval, MAX_SAVE_INTERVAL)) * 20L; // Convert seconds to ticks
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::autoSave, saveTicks, saveTicks);
    }
    
    public void loadProgress() {
        // On a reload, don't lose progress that is not on disk yet
        flushProgress();
        
        if (!progressFile.exists()) {
            return;
        }
        
        FileConfiguration config = YamlConfiguration.loadConfiguration(progressFile);
        playerProgress.clear();
        
        if (config.contains("players")) {
            for (String uuidString : config.getConfigurationSection("players").getKeys(false)) {
                UUID playerId = UUID.fromString(uuidString);
                String path = "players." + uuidString;
                
                PlayerQuestProgress progress = new PlayerQuestProgress(playerId);
                Map<String, Integer> questProgress = new HashMap<>();
                
                if (config.contains(path + ".quests")) {
                    for (String questId : config.getConfigurationSection(path + ".quests").getKeys(false)) {
                        int value = config.getInt(path + ".quests." + questId);
                        questProgress.put(questId, value);
                    }
                }
                
                progress.setQuestProgress(questProgress);
                
                // Load block-specific progress for mining quests
                Map<String, Map<String, Integer>> blockProgress = new HashMap<>();
                if (config.contains(path + ".blockProgress")) {
                    for (String questId : config.getConfigurationSection(path + ".blockProgress").getKeys(false)) {
                        Map<String, Integer> blocks = new HashMap<>();
                        String blockPath = path + ".blockProgress." + questId;
                        
                        if (config.contains(blockPath)) {
                            for (String blockType : config.getConfigurationSection(blockPath).getKeys(false)) {
                                int count = config.getInt(blockPath + "." + blockType);
                                blocks.put(blockType, count);
                            }
                        }
                        
                        blockProgress.put(questId, blocks);
                    }
                }
                progress.setBlockProgress(blockProgress);
                
                // Load mob kill progress
                Map<String, Map<String, Integer>> mobProgress = new HashMap<>();
                if (config.contains(path + ".mobProgress")) {
                    for (String questId : config.getConfigurationSection(path + ".mobProgress").getKeys(false)) {
                        Map<String, Integer> mobs = new HashMap<>();
                        String mobPath = path + ".mobProgress." + questId;
                        
                        if (config.contains(mobPath)) {
                            for (String mobType : config.getConfigurationSection(mobPath).getKeys(false)) {
                                int count = config.getInt(mobPath + "." + mobType);
                                mobs.put(mobType, count);
                            }
                        }
                        
                        mobProgress.put(questId, mobs);
                    }
                }
                progress.setMobProgress(mobProgress);
                
                playerProgress.put(playerId, progress);
            }
        }
    }
    
    /**
     * Write all progress to disk now, on the calling (main) thread
     */
    public void saveProgress() {
        dirty = false;
        writeProgress(playerProgress, ++snapshotVersion);
    }
    
    /**
     * Write progress to disk now, but only if something is not saved yet.
     * Called before rewards are paid, so a crash can't make a player complete the quest again.
     */
    public void flushProgress() {
        synchronized (saveLock) {
            if (!dirty && savedVersion == snapshotVersion) {
                return;
            }
        }
        saveProgress();
    }
    
    /**
     * Write changed progress without holding up the main thread: only the copy is made here
     */
    private void autoSave() {
        if (!dirty) {
            return;
        }
        dirty = false;
        
        Map<UUID, PlayerQuestProgress> snapshot = new HashMap<>();
        for (Map.Entry<UUID, PlayerQuestProgress> entry : playerProgress.entrySet()) {
            snapshot.put(entry.getKey(), entry.getValue().copy());
        }
        long version = ++snapshotVersion;
        
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> writeProgress(snapshot, version));
    }
    
    private void writeProgress(Map<UUID, PlayerQuestProgress> progressByPlayer, long version) {
        synchronized (saveLock) {
            if (version <= savedVersion) {
                return; // Newer progress is already on disk
            }
            
            try {
                writeAtomically(toYaml(progressByPlayer));
                savedVersion = version;
            } catch (IOException e) {
                dirty = true; // Try again with the next auto-save
                plugin.getLogger().severe("Could not save progress file!");
                e.printStackTrace();
            }
        }
    }
    
    /**
     * Replace the progress file in one step, so a crash never leaves a half-written file
     */
    private void writeAtomically(String yaml) throws IOException {
        Path target = progressFile.toPath();
        Path temp = target.resolveSibling(progressFile.getName() + ".tmp");
        Files.createDirectories(target.getParent());
        
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer content = ByteBuffer.wrap(yaml.getBytes(StandardCharsets.UTF_8));
            while (content.hasRemaining()) {
                channel.write(content);
            }
            channel.force(true);
        }
        
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
    
    private String toYaml(Map<UUID, PlayerQuestProgress> progressByPlayer) {
        YamlConfiguration config = new YamlConfiguration();
        
        for (Map.Entry<UUID, PlayerQuestProgress> entry : progressByPlayer.entrySet()) {
            String uuidString = entry.getKey().toString();
            PlayerQuestProgress progress = entry.getValue();
            
            for (Map.Entry<String, Integer> questEntry : progress.getQuestProgress().entrySet()) {
                config.set("players." + uuidString + ".quests." + questEntry.getKey(), questEntry.getValue());
            }
            
            // Save block-specific progress for mining quests
            for (Map.Entry<String, Map<String, Integer>> questBlockEntry : progress.getBlockProgress().entrySet()) {
                String questId = questBlockEntry.getKey();
                for (Map.Entry<String, Integer> blockEntry : questBlockEntry.getValue().entrySet()) {
                    String blockType = blockEntry.getKey();
                    int count = blockEntry.getValue();
                    config.set("players." + uuidString + ".blockProgress." + questId + "." + blockType, count);
                }
            }
            
            // Save mob-specific progress for kill quests
            for (Map.Entry<String, Map<String, Integer>> questMobEntry : progress.getMobProgress().entrySet()) {
                String questId = questMobEntry.getKey();
                for (Map.Entry<String, Integer> mobEntry : questMobEntry.getValue().entrySet()) {
                    String mobType = mobEntry.getKey();
                    int count = mobEntry.getValue();
                    config.set("players." + uuidString + ".mobProgress." + questId + "." + mobType, count);
                }
            }
        }
        
        return config.saveToString();
    }
    
    public PlayerQuestProgress getPlayerProgress(UUID playerId) {
        return playerProgress.computeIfAbsent(playerId, PlayerQuestProgress::new);
    }
    
    public void setPlayerProgress(UUID playerId, String questId, int amount) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        progress.setProgress(questId, amount);
        dirty = true;
    }
    
    public void addPlayerProgress(UUID playerId, String questId, int amount) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        progress.addProgress(questId, amount);
        dirty = true;
    }
    
    public int getPlayerProgress(UUID playerId, String questId) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        return progress.getProgress(questId);
    }
    
    // Block-specific progress methods for mining quests
    public void addBlockProgress(UUID playerId, String questId, String blockType, int amount) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        progress.addBlockProgress(questId, blockType, amount);
        dirty = true;
    }
    
    public void setBlockProgress(UUID playerId, String questId, String blockType, int amount) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        progress.setBlockProgress(questId, blockType, amount);
        dirty = true;
    }
    
    public int getBlockProgress(UUID playerId, String questId, String blockType) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        return progress.getBlockProgress(questId, blockType);
    }
    
    public Map<String, Integer> getQuestBlockProgress(UUID playerId, String questId) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        return progress.getQuestBlockProgress(questId);
    }
    
    // Mob-specific progress methods for kill quests
    public void addMobProgress(UUID playerId, String questId, String mobType, int amount) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        progress.addMobProgress(questId, mobType, amount);
        dirty = true;
    }
    
    public void setMobProgress(UUID playerId, String questId, String mobType, int amount) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        progress.setMobProgress(questId, mobType, amount);
        dirty = true;
    }
    
    public int getMobProgress(UUID playerId, String questId, String mobType) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        return progress.getMobProgress(questId, mobType);
    }
    
    public Map<String, Integer> getQuestMobProgress(UUID playerId, String questId) {
        PlayerQuestProgress progress = getPlayerProgress(playerId);
        return progress.getQuestMobProgress(questId);
    }
    
    /**
     * Check if a quest is complete for a player
     * @param playerId Player's UUID
     * @param questId Quest ID to check
     * @return true if quest is complete, false otherwise
     */
    public boolean isQuestComplete(UUID playerId, String questId) {
        Quest quest = plugin.getQuestManager().getQuest(questId);
        if (quest == null) {
            return false;
        }
        
        // Check based on quest type
        if ((quest.getType() == com.questlogs.models.QuestType.MINE_BLOCKS || 
             quest.getType() == com.questlogs.models.QuestType.BREAK_BLOCKS ||
             quest.getType() == com.questlogs.models.QuestType.PLACE_BLOCKS ||
             quest.getType() == com.questlogs.models.QuestType.CRAFT_ITEMS) && quest.hasBlockTargets()) {
            // Block-based quest (mining, breaking, placing, crafting) - check all targets
            for (Map.Entry<String, Integer> entry : quest.getBlockTargets().entrySet()) {
                String blockType = entry.getKey();
                int required = entry.getValue();
                int current = getBlockProgress(playerId, questId, blockType);
                
                if (current < required) {
                    return false;
                }
            }
            return true;
        } else if (quest.getType() == com.questlogs.models.QuestType.KILL_MOBS && quest.hasMobTargets()) {
            // Mob kill quest - check all mob targets
            for (Map.Entry<String, Integer> entry : quest.getMobTargets().entrySet()) {
                String mobType = entry.getKey();
                int required = entry.getValue();
                int current = getMobProgress(playerId, questId, mobType);
                
                if (current < required) {
                    return false;
                }
            }
            return true;
        } else {
            // Regular quest (exploration, etc.) - check target amount
            int progress = getPlayerProgress(playerId, questId);
            return progress >= quest.getTargetAmount();
        }
    }
}




