package com.ergo.connect.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.ergo.connect.IntegrationTest;

/**
 * Deep test plan T9, against the real Redis of the test containers: a rate-limit window is fixed (hits inside it do not
 * stretch it), always has an expiry, and when it ends the count starts again from one.
 */
@IntegrationTest
class RedisWindowExpiryTest {

	@Autowired
	RedisFixedWindowLimiter limiter;

	@Autowired
	StringRedisTemplate redis;

	@Test
	void aWindowEndsAtItsSecondAndTheCountStartsAgain() throws Exception {
		String key = "t9:window:" + System.nanoTime();
		assertThat(limiter.increment(key, 3)).isEqualTo(1);
		Long ttl = redis.getExpire(key);
		assertThat(ttl).as("a counter is never left without an expiry").isBetween(1L, 3L);

		Thread.sleep(1200);
		assertThat(limiter.increment(key, 3)).isEqualTo(2);
		assertThat(redis.getExpire(key)).as("a hit inside the window does not stretch it").isLessThanOrEqualTo(2L);
		limiter.release(key);
		assertThat(limiter.increment(key, 3)).as("a released slot is given back").isEqualTo(2);

		Thread.sleep(2000); // 3.2 s after the first hit: the window is over
		assertThat(redis.hasKey(key)).as("the counter is gone").isFalse();
		assertThat(limiter.increment(key, 3)).as("a new window starts at one").isEqualTo(1);
		redis.delete(key);
	}

}
