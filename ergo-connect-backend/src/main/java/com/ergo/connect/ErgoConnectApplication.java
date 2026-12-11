package com.ergo.connect;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** {@code @EnableScheduling}: Phase 5c's deviation-expiry daily job (quality.domain.DeviationService) - the first
 * scheduled task in this codebase. */
@SpringBootApplication
@EnableScheduling
public class ErgoConnectApplication {

	/**
	 * The business runs on Indian days: every "today", the year in a number and every cron time use this zone, whatever
	 * the machine says. A container is UTC, where the date is still the previous day until 05:30 IST (deep test DT-010).
	 */
	public static final java.time.ZoneId BUSINESS_ZONE = java.time.ZoneId.of("Asia/Kolkata");

	static {
		java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(BUSINESS_ZONE));
	}

	public static void main(String[] args) {
		SpringApplication.run(ErgoConnectApplication.class, args);
	}

}
