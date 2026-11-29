package com.paymesh.ledger;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
@ActiveProfiles("test")
abstract class AbstractLedgerIntegrationTest {

	static final String MIGRATOR_USER = "ledger_migrator";
	static final String MIGRATOR_PASSWORD = "test_ledger_migrator";
	static final String APP_USER = "ledger_app";
	static final String APP_PASSWORD = "test_ledger_app";

	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("postgres:17.12-alpine3.24")
	)
			.withDatabaseName("ledger_db")
			.withInitScript("db/test-init-roles.sql");

	@SuppressWarnings("resource")
	static final GenericContainer<?> REDIS = new GenericContainer<>(
			DockerImageName.parse("redis:7.4.2-alpine3.21")
	)
			.withExposedPorts(6379);

	static {
		POSTGRES.start();
		REDIS.start();
	}

	@DynamicPropertySource
	static void configureProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", () -> APP_USER);
		registry.add("spring.datasource.password", () -> APP_PASSWORD);
		registry.add("spring.flyway.user", () -> MIGRATOR_USER);
		registry.add("spring.flyway.password", () -> MIGRATOR_PASSWORD);
		registry.add("spring.data.redis.host", REDIS::getHost);
		registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
	}

	protected static Connection openAppConnection() throws SQLException {
		return DriverManager.getConnection(POSTGRES.getJdbcUrl(), APP_USER, APP_PASSWORD);
	}

	protected static Connection openMigratorConnection() throws SQLException {
		return DriverManager.getConnection(POSTGRES.getJdbcUrl(), MIGRATOR_USER, MIGRATOR_PASSWORD);
	}
}
