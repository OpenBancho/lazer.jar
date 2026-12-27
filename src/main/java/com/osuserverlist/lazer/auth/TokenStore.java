package com.osuserverlist.lazer.auth;

import com.osuserverlist.lazer.config.ServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class TokenStore {
    private static final Logger logger = LoggerFactory.getLogger(TokenStore.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private JedisPool jedisPool;
    private final Map<String, TokenData> memoryAccessTokens = new ConcurrentHashMap<>();
    private final Map<String, TokenData> memoryRefreshTokens = new ConcurrentHashMap<>();
    private final Map<Integer, Set<String>> memoryUserAccessTokens = new ConcurrentHashMap<>();
    private final Map<Integer, Set<String>> memoryUserRefreshTokens = new ConcurrentHashMap<>();

    public static class TokenData {
        public final int userId;
        public final String username;
        public final int privileges;
        public final String scope;
        public final long expiresAt;
        public String associatedRefreshToken;

        public TokenData(int userId, String username, int privileges, String scope, long expiresAt) {
            this.userId = userId;
            this.username = username;
            this.privileges = privileges;
            this.scope = scope;
            this.expiresAt = expiresAt;
        }
    }

    public static class TokenPair {
        public final String accessToken;
        public final String refreshToken;
        public final long expiresIn;

        public TokenPair(String accessToken, String refreshToken, long expiresIn) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.expiresIn = expiresIn;
        }
    }

    public void init(ServerConfig config) {
        try {
            JedisPoolConfig poolConfig = new JedisPoolConfig();
            poolConfig.setMaxTotal(16);
            if (config.redisPass != null && !config.redisPass.isBlank()) {
                this.jedisPool = new JedisPool(poolConfig, config.redisHost, config.redisPort, 2000, config.redisPass, config.redisDb);
            } else {
                this.jedisPool = new JedisPool(poolConfig, config.redisHost, config.redisPort, 2000, null, config.redisDb);
            }
            try (Jedis jedis = jedisPool.getResource()) {
                jedis.ping();
                logger.info("Connected to Redis at {}:{}", config.redisHost, config.redisPort);
            }
        } catch (Exception e) {
            logger.warn("Could not connect to Redis ({}), using in-memory token store", e.getMessage());
            this.jedisPool = null;
        }
    }

    public JedisPool getJedisPool() {
        return jedisPool;
    }

    public void close() {
        if (jedisPool != null) {
            try {
                jedisPool.close();
            } catch (Exception e) {
                logger.warn("Failed to close Redis pool cleanly: {}", e.getMessage());
            }
            jedisPool = null;
        }
    }

    /** Whether bancho.jar currently has a game-client session for this account. Redis being down counts as no. */
    public boolean isBanchoOnline(int userId) {
        if (jedisPool == null) return false;

        try (Jedis jedis = jedisPool.getResource()) {
            return jedis.sismember("bjar:online:bancho", String.valueOf(userId));
        } catch (Exception e) {
            logger.debug("Could not check bancho presence of {}: {}", userId, e.getMessage());
            return false;
        }
    }

    /** The account a refresh token belongs to, without consuming it; -1 when unknown. */
    public int peekRefreshUserId(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) return -1;

        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String id = jedis.hget("bjar:oauth:refresh:" + refreshToken, "userId");
                if (id != null) return Integer.parseInt(id);
            } catch (Exception e) {
                logger.debug("Redis refresh peek failed: {}", e.getMessage());
            }
        }

        TokenData data = memoryRefreshTokens.get(refreshToken);
        return data != null ? data.userId : -1;
    }

    public TokenPair issue(int userId, String username, int privileges, String scope) {
        String accessToken = generateRandomString(32);
        String refreshToken = generateRandomString(32);
        long expiresIn = 86400; // 24 hours
        long expiresAt = System.currentTimeMillis() + (expiresIn * 1000);

        TokenData data = new TokenData(userId, username, privileges, scope != null ? scope : "*", expiresAt);
        data.associatedRefreshToken = refreshToken;

        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String accessKey = "bjar:oauth:access:" + accessToken;
                String refreshKey = "bjar:oauth:refresh:" + refreshToken;
                jedis.hset(accessKey, Map.of(
                        "userId", String.valueOf(userId),
                        "username", username,
                        "privileges", String.valueOf(privileges),
                        "scope", data.scope
                ));
                jedis.expire(accessKey, expiresIn);

                jedis.hset(refreshKey, Map.of(
                        "userId", String.valueOf(userId),
                        "username", username,
                        "privileges", String.valueOf(privileges),
                        "scope", data.scope
                ));
                jedis.expire(refreshKey, expiresIn * 30);

                String userAccessKey = "bjar:oauth:user:" + userId + ":access";
                String userRefreshKey = "bjar:oauth:user:" + userId + ":refresh";
                jedis.sadd(userAccessKey, accessToken);
                jedis.expire(userAccessKey, expiresIn);
                jedis.sadd(userRefreshKey, refreshToken);
                jedis.expire(userRefreshKey, expiresIn * 30);
            } catch (Exception e) {
                logger.warn("Failed to write token to Redis, falling back to memory: {}", e.getMessage());
                putMemoryToken(userId, accessToken, refreshToken, data);
            }
        } else {
            putMemoryToken(userId, accessToken, refreshToken, data);
        }

        return new TokenPair(accessToken, refreshToken, expiresIn);
    }

    private void putMemoryToken(int userId, String accessToken, String refreshToken, TokenData data) {
        memoryAccessTokens.put(accessToken, data);
        memoryRefreshTokens.put(refreshToken, data);
        memoryUserAccessTokens.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(accessToken);
        memoryUserRefreshTokens.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(refreshToken);
    }

    public boolean revokeAccessToken(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) return false;
        String token = accessToken.trim();
        boolean removed = false;
        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String key = "bjar:oauth:access:" + token;
                String userIdStr = jedis.hget(key, "userId");
                if (jedis.del(key) > 0) {
                    removed = true;
                    if (userIdStr != null) {
                        jedis.srem("bjar:oauth:user:" + userIdStr + ":access", token);
                    }
                }
            } catch (Exception e) {
                logger.debug("Redis revokeAccessToken failed: {}", e.getMessage());
            }
        }
        TokenData data = memoryAccessTokens.remove(token);
        if (data != null) {
            removed = true;
            Set<String> set = memoryUserAccessTokens.get(data.userId);
            if (set != null) set.remove(token);
        }
        return removed;
    }

    public boolean revokeRefreshToken(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) return false;
        String token = refreshToken.trim();
        boolean removed = false;
        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String key = "bjar:oauth:refresh:" + token;
                String userIdStr = jedis.hget(key, "userId");
                if (jedis.del(key) > 0) {
                    removed = true;
                    if (userIdStr != null) {
                        jedis.srem("bjar:oauth:user:" + userIdStr + ":refresh", token);
                    }
                }
            } catch (Exception e) {
                logger.debug("Redis revokeRefreshToken failed: {}", e.getMessage());
            }
        }
        TokenData data = memoryRefreshTokens.remove(token);
        if (data != null) {
            removed = true;
            Set<String> set = memoryUserRefreshTokens.get(data.userId);
            if (set != null) set.remove(token);
        }
        return removed;
    }

    public void revokeUser(int userId) {
        if (userId <= 0) return;
        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String userAccessKey = "bjar:oauth:user:" + userId + ":access";
                String userRefreshKey = "bjar:oauth:user:" + userId + ":refresh";
                Set<String> accessTokens = jedis.smembers(userAccessKey);
                if (accessTokens != null) {
                    for (String t : accessTokens) jedis.del("bjar:oauth:access:" + t);
                }
                Set<String> refreshTokens = jedis.smembers(userRefreshKey);
                if (refreshTokens != null) {
                    for (String t : refreshTokens) jedis.del("bjar:oauth:refresh:" + t);
                }
                jedis.del(userAccessKey, userRefreshKey);
            } catch (Exception e) {
                logger.debug("Redis revokeUser failed for {}: {}", userId, e.getMessage());
            }
        }
        Set<String> memAccess = memoryUserAccessTokens.remove(userId);
        if (memAccess != null) {
            for (String t : memAccess) memoryAccessTokens.remove(t);
        }
        Set<String> memRefresh = memoryUserRefreshTokens.remove(userId);
        if (memRefresh != null) {
            for (String t : memRefresh) memoryRefreshTokens.remove(t);
        }
    }

    public TokenData resolve(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) return null;

        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String accessKey = "bjar:oauth:access:" + accessToken;
                Map<String, String> map = jedis.hgetAll(accessKey);
                if (map != null && !map.isEmpty()) {
                    int userId = Integer.parseInt(map.getOrDefault("userId", "0"));
                    String username = map.getOrDefault("username", "");
                    int priv = Integer.parseInt(map.getOrDefault("privileges", "1"));
                    String scope = map.getOrDefault("scope", "*");
                    return new TokenData(userId, username, priv, scope, System.currentTimeMillis() + 3600000);
                }
            } catch (Exception e) {
                logger.debug("Redis resolve failed: {}", e.getMessage());
            }
        }

        TokenData data = memoryAccessTokens.get(accessToken);
        if (data != null) {
            if (System.currentTimeMillis() > data.expiresAt) {
                memoryAccessTokens.remove(accessToken);
                return null;
            }
            return data;
        }

        return null;
    }

    public TokenPair refresh(String refreshToken) {
        return refresh(refreshToken, null, null);
    }

    /** Consumes the refresh token and issues a new pair, using fresh username/privileges when provided. */
    public TokenPair refresh(String refreshToken, String freshUsername, Integer freshPrivileges) {
        if (refreshToken == null || refreshToken.isBlank()) return null;

        TokenData data = null;
        if (jedisPool != null) {
            try (Jedis jedis = jedisPool.getResource()) {
                String refreshKey = "bjar:oauth:refresh:" + refreshToken;
                Map<String, String> map = jedis.hgetAll(refreshKey);
                if (map != null && !map.isEmpty()) {
                    int userId = Integer.parseInt(map.getOrDefault("userId", "0"));
                    String username = map.getOrDefault("username", "");
                    int priv = Integer.parseInt(map.getOrDefault("privileges", "1"));
                    String scope = map.getOrDefault("scope", "*");
                    data = new TokenData(userId, username, priv, scope, 0);
                    jedis.del(refreshKey);
                    jedis.srem("bjar:oauth:user:" + userId + ":refresh", refreshToken);
                }
            } catch (Exception e) {
                logger.debug("Redis refresh failed: {}", e.getMessage());
            }
        }

        if (data == null) {
            data = memoryRefreshTokens.remove(refreshToken);
            if (data != null) {
                Set<String> set = memoryUserRefreshTokens.get(data.userId);
                if (set != null) set.remove(refreshToken);
            }
        }

        if (data != null) {
            String username = freshUsername != null ? freshUsername : data.username;
            int privileges = freshPrivileges != null ? freshPrivileges : data.privileges;
            return issue(data.userId, username, privileges, data.scope);
        }

        return null;
    }

    private String generateRandomString(int bytesCount) {
        byte[] bytes = new byte[bytesCount];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
