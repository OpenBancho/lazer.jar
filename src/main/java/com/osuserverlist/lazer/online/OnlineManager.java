package com.osuserverlist.lazer.online;

import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.database.DatabaseManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class OnlineManager {
    private static final Logger logger = LoggerFactory.getLogger(OnlineManager.class);
    private static final String LAZER_ACTIVITIES = "bjar:activity:lazer";
    private static final String BANCHO_ACTIVITIES = "bjar:activity:bancho";
    private final TokenStore tokenStore;
    private final DatabaseManager databaseManager;
    private final ConcurrentHashMap<Integer, Long> localLazerUsers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Long> lastDbActivityUpdate = new ConcurrentHashMap<>();

    public OnlineManager(TokenStore tokenStore, DatabaseManager databaseManager) {
        this.tokenStore = tokenStore;
        this.databaseManager = databaseManager;
    }

    public void markUserActive(int userId) {
        if (userId <= 0) return;
        long now = System.currentTimeMillis();
        localLazerUsers.put(userId, now);

        // Update database latest_activity at most once per 60 seconds
        if (lastDbActivityUpdate.size() > 2000) {
            long staleCutoff = now - 300_000;
            lastDbActivityUpdate.entrySet().removeIf(e -> e.getValue() < staleCutoff);
        }
        Long lastDb = lastDbActivityUpdate.get(userId);
        if (lastDb == null || now - lastDb > 60_000) {
            lastDbActivityUpdate.put(userId, now);
            if (databaseManager != null) {
                databaseManager.users().updateUserLatestActivity(userId);
            }
        }

        JedisPool pool = tokenStore.getJedisPool();
        if (pool != null) {
            try (Jedis jedis = pool.getResource()) {
                jedis.zadd("bjar:online:lazer", (double) now, String.valueOf(userId));
            } catch (Exception e) {
                logger.debug("Failed to record active user in Redis: {}", e.getMessage());
            }
        }
    }

    /** The account's last lazer connection closed: drop it right away so stable can take the account. */
    public void markUserOffline(int userId) {
        if (userId <= 0) return;
        localLazerUsers.remove(userId);

        JedisPool pool = tokenStore.getJedisPool();
        if (pool != null) {
            try (Jedis jedis = pool.getResource()) {
                jedis.zrem("bjar:online:lazer", String.valueOf(userId));
                jedis.hdel(LAZER_ACTIVITIES, String.valueOf(userId));
            } catch (Exception e) {
                logger.debug("Failed to clear active user in Redis: {}", e.getMessage());
            }
        }
    }

    /** For bancho.jar, which shows it in the player list of the stable client. */
    public void shareActivity(int userId, SharedActivity activity) {
        JedisPool pool = tokenStore.getJedisPool();
        if (pool == null || userId <= 0) return;
        try (Jedis jedis = pool.getResource()) {
            jedis.hset(LAZER_ACTIVITIES, String.valueOf(userId), activity.toJson());
        } catch (Exception e) {
            logger.debug("Failed to share the activity of user {}: {}", userId, e.getMessage());
        }
    }

    /** Nobody is connected right after a start. */
    public void forgetActivities() {
        JedisPool pool = tokenStore.getJedisPool();
        if (pool == null) return;
        try (Jedis jedis = pool.getResource()) {
            jedis.del(LAZER_ACTIVITIES);
        } catch (Exception e) {
            logger.debug("Failed to clear the activities: {}", e.getMessage());
        }
    }

    /** What the players of the stable client are doing. */
    public Map<Integer, SharedActivity> getStableActivities() {
        Map<Integer, SharedActivity> activities = new HashMap<>();
        JedisPool pool = tokenStore.getJedisPool();
        if (pool == null) return activities;
        try (Jedis jedis = pool.getResource()) {
            jedis.hgetAll(BANCHO_ACTIVITIES).forEach((id, json) -> {
                if (id.matches("[0-9]{1,9}")) activities.put(Integer.parseInt(id), SharedActivity.parse(json));
            });
        } catch (Exception e) {
            logger.debug("Failed to read the activities of stable: {}", e.getMessage());
        }
        return activities;
    }

    public Set<Integer> getCombinedOnlineUserIds() {
        long now = System.currentTimeMillis();
        long cutoff = now - 120_000; // 2 minutes window

        // Clean local map
        localLazerUsers.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        Set<Integer> onlineIds = new HashSet<>(localLazerUsers.keySet());

        JedisPool pool = tokenStore.getJedisPool();
        if (pool != null) {
            try (Jedis jedis = pool.getResource()) {
                // Clean up stale lazer users in Redis
                jedis.zremrangeByScore("bjar:online:lazer", 0, cutoff);
                List<String> lazerList = jedis.zrangeByScore("bjar:online:lazer", cutoff, Double.MAX_VALUE);
                if (lazerList != null) {
                    for (String s : lazerList) {
                        try {
                            onlineIds.add(Integer.parseInt(s));
                        } catch (NumberFormatException ignored) {}
                    }
                }

                // Bancho.jar online players set
                Set<String> banchoSet = jedis.smembers("bjar:online:bancho");
                if (banchoSet != null) {
                    for (String s : banchoSet) {
                        try {
                            onlineIds.add(Integer.parseInt(s));
                        } catch (NumberFormatException ignored) {}
                    }
                }
            } catch (Exception e) {
                logger.debug("Failed to fetch online users from Redis: {}", e.getMessage());
            }
        }
        return onlineIds;
    }

    public boolean isUserOnline(int userId) {
        if (userId <= 0) return false;
        long now = System.currentTimeMillis();
        long cutoff = now - 120_000;
        Long local = localLazerUsers.get(userId);
        if (local != null && local >= cutoff) return true;

        JedisPool pool = tokenStore.getJedisPool();
        if (pool != null) {
            try (Jedis jedis = pool.getResource()) {
                Double score = jedis.zscore("bjar:online:lazer", String.valueOf(userId));
                if (score != null && score >= cutoff) return true;
                return jedis.sismember("bjar:online:bancho", String.valueOf(userId));
            } catch (Exception e) {
                logger.debug("Failed to check online status for user {} in Redis: {}", userId, e.getMessage());
            }
        }
        return false;
    }

    /** Players of this server alone. */
    public long getLazerCount() {
        long cutoff = System.currentTimeMillis() - 120_000;
        return localLazerUsers.values().stream().filter(seen -> seen >= cutoff).count();
    }

    public int getCombinedOnlineCount() {
        return getCombinedOnlineUserIds().size();
    }
}
