package com.paymesh.ledger.service;

import com.paymesh.ledger.repository.IdempotencyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically prunes expired idempotency_records in bounded batches.
 */
@Component
public class IdempotencyCleanupScheduler {

	private static final Logger log = LoggerFactory.getLogger(IdempotencyCleanupScheduler.class);

	private final IdempotencyRepository idempotencyRepository;
	private final boolean cleanupEnabled;
	private final int batchSize;

	public IdempotencyCleanupScheduler(
			IdempotencyRepository idempotencyRepository,
			@Value("${ledger.idempotency.cleanup-enabled:true}") boolean cleanupEnabled,
			@Value("${ledger.idempotency.cleanup-batch-size:1000}") int batchSize
	) {
		this.idempotencyRepository = idempotencyRepository;
		this.cleanupEnabled = cleanupEnabled;
		this.batchSize = Math.max(1, batchSize);
	}

	@Scheduled(fixedDelayString = "${ledger.idempotency.cleanup-interval-ms:900000}")
	public void purgeExpired() {
		if (!cleanupEnabled) {
			return;
		}
		try {
			int deleted = idempotencyRepository.deleteExpiredBatch(batchSize);
			if (deleted > 0) {
				log.atInfo()
						.setMessage("Purged expired idempotency records")
						.addKeyValue("deletedCount", deleted)
						.log();
			}
		} catch (Exception ex) {
			log.atWarn()
					.setMessage("Failed to purge expired idempotency records")
					.addKeyValue("error", ex.getMessage())
					.log();
		}
	}
}
