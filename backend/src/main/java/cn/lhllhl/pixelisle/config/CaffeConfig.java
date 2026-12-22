package cn.lhllhl.pixelisle.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Configuration
public class CaffeConfig {

    @Bean("LOCAL_CACHE")
    Cache<String, String> getCache() {
        return Caffeine.newBuilder()
                .initialCapacity(1024)
                .maximumSize(10000L)
                .expireAfter(new Expiry<String, String>() {
                    @Override
                    public long expireAfterCreate(String key, String value, long currentTime) {
                        return randomTtlNanos();
                    }

                    @Override
                    public long expireAfterUpdate(String key, String value, long currentTime, long currentDuration) {
                        return randomTtlNanos();
                    }

                    @Override
                    public long expireAfterRead(String key, String value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    // 每次写入独立设置 3 分钟加 0～59 秒的有效期，避免大量缓存同时过期。
    private static long randomTtlNanos() {
        long jitterSeconds = ThreadLocalRandom.current().nextLong(60);
        return TimeUnit.MINUTES.toNanos(3) + TimeUnit.SECONDS.toNanos(jitterSeconds);
    }
}
