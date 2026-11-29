package com.paymesh.ledger.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Configures short Lettuce timeouts/fail-fast disconnect behavior and scheduled expired-key cleanup.
 */
@Configuration
@EnableScheduling
public class RedisIdempotencyConfig {

	@Bean
	LettuceClientOptionsBuilderCustomizer lettuceFastFailCustomizer(
			@Value("${spring.data.redis.connect-timeout:100ms}") Duration connectTimeout,
			@Value("${spring.data.redis.timeout:150ms}") Duration commandTimeout
	) {
		return builder -> builder
				.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
				.socketOptions(SocketOptions.builder()
						.connectTimeout(connectTimeout)
						.build())
				.timeoutOptions(TimeoutOptions.enabled(commandTimeout));
	}
}
