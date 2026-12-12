package com.meshpay.fraud;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
@RequiredArgsConstructor
public class RedisVelocityCounter {

    private static final DefaultRedisScript<Long> RECORD_SETTLEMENT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local cutoff = tonumber(ARGV[2])
            local eventId = ARGV[3]
            local ttlSeconds = tonumber(ARGV[4])
            redis.call('ZREMRANGEBYSCORE', key, '-inf', cutoff)
            redis.call('ZADD', key, now, eventId)
            redis.call('EXPIRE', key, ttlSeconds)
            return redis.call('ZCARD', key)
            """, Long.class);

    private final StringRedisTemplate redisTemplate;

    public long recordSettlement(String senderId, String eventId, long nowMillis, long windowMillis) {
        Long count = redisTemplate.execute(RECORD_SETTLEMENT,
                List.of("meshpay:velocity:" + senderId),
                Long.toString(nowMillis),
                Long.toString(nowMillis - windowMillis),
                eventId,
                Long.toString(Duration.ofMillis(windowMillis).toSeconds() + 1));
        return count == null ? 0 : count;
    }
}
