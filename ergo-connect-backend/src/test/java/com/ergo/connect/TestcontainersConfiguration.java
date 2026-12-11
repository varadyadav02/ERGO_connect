package com.ergo.connect;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	public PostgreSQLContainer postgresContainer() {
		return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
	}

	@Bean
	@ServiceConnection(name = "redis")
	public GenericContainer<?> redisContainer() {
		return new GenericContainer<>(DockerImageName.parse("redis:8-alpine")).withExposedPorts(6379);
	}

	/** Records which endpoints the tests reach (deep test plan T0); writes target/endpoint-coverage.csv at exit. */
	@Bean
	public EndpointCoverageRecorder endpointCoverageRecorder() {
		return new EndpointCoverageRecorder();
	}


	/** Fails any test whose write answered 2xx without leaving an audit row (deep test plan T7). */
	@Bean
	public UnauditedWriteGuard unauditedWriteGuard(org.springframework.jdbc.core.JdbcTemplate jdbc) {
		return new UnauditedWriteGuard(jdbc);
	}

}
