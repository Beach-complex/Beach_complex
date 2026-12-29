package com.beachcheck.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@ExtendWith(MockitoExtension.class)
class ReservationOutboxTest {
  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(
              DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres"))
          .withDatabaseName("beach_lab");

  private static JdbcTemplate jdbc;
  private static UUID beach;
  @Mock KafkaTemplate<String, byte[]> kafka;

  @BeforeAll
  static void migrate() {
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration", "classpath:db/lab")
        .baselineOnMigrate(true)
        .load()
        .migrate();
    jdbc = new JdbcTemplate(dataSource);
    beach = jdbc.queryForObject("SELECT id FROM beaches WHERE code='HAEUNDAE'", UUID.class);
  }

  @BeforeEach
  void clear() {
    jdbc.execute("TRUNCATE reservations, lab.daily_counts, lab.pending_counts");
  }

  private void book(int seconds) {
    jdbc.update(
        """
        INSERT INTO reservations (user_id, beach_id, reserved_at, status)
        SELECT id, ?, timestamp with time zone '2030-06-01 15:00:00+00'
             + ? * interval '1 second', 'CONFIRMED' FROM users LIMIT 1
        """,
        beach,
        seconds);
  }

  private int pending() {
    return jdbc.queryForObject("SELECT count(*) FROM lab.pending_counts", Integer.class);
  }

  @Test
  void rollbackLeavesNeitherCountNorEvent() {
    var transaction =
        new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    transaction.executeWithoutResult(
        status -> {
          book(0);
          assertThat(pending()).isOne();
          status.setRollbackOnly();
        });
    assertThat(pending()).isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM lab.daily_counts", Integer.class))
        .isZero();
  }

  @Test
  void koreanMidnightSeparatesBucketsAndCancellationKeepsRevision() {
    book(-1);
    book(0);
    jdbc.update("DELETE FROM reservations WHERE reserved_at >= '2030-06-01 15:00:00+00'");
    book(1);
    assertThat(
            jdbc.query(
                "SELECT * FROM lab.pending_counts ORDER BY visit_date, revision",
                (row, n) ->
                    new ReservationCount(
                        row.getObject("beach_id", UUID.class),
                            row.getObject("visit_date", LocalDate.class),
                        row.getInt("revision"), row.getInt("confirmed"))))
        .containsExactly(
            new ReservationCount(beach, LocalDate.of(2030, 6, 1), 1, 1),
            new ReservationCount(beach, LocalDate.of(2030, 6, 2), 1, 1),
            new ReservationCount(beach, LocalDate.of(2030, 6, 2), 2, 0),
            new ReservationCount(beach, LocalDate.of(2030, 6, 2), 3, 1));
  }

  @Test
  void updatesOnlyPublishWhenTheConfirmedBucketChanges() {
    book(0);
    jdbc.update("UPDATE reservations SET reserved_at = reserved_at + interval '1 minute'");
    assertThat(pending()).isOne();
    jdbc.update("UPDATE reservations SET reserved_at = reserved_at + interval '1 day'");
    assertThat(pending()).isEqualTo(3);
    jdbc.update("UPDATE reservations SET status = 'REJECTED'");
    jdbc.update("DELETE FROM reservations");
    assertThat(pending()).isEqualTo(4);
    assertThat(jdbc.queryForObject("SELECT sum(confirmed) FROM lab.daily_counts", Long.class))
        .isZero();
  }

  @Test
  void concurrentWritesProduceOneIncreasingSequencePerBucket() throws Exception {
    try (var executor = Executors.newFixedThreadPool(6)) {
      var futures = new ArrayList<Future<?>>();
      for (int i = 0; i < 24; i++) {
        int seconds = i;
        futures.add(executor.submit(() -> book(seconds)));
      }
      for (var future : futures) {
        future.get();
      }
    }
    assertThat(pending()).isEqualTo(24);
    assertThat(jdbc.queryForObject("SELECT confirmed FROM lab.daily_counts", Integer.class))
        .isEqualTo(24);
    assertThat(
            jdbc.queryForObject(
                "SELECT bool_and(confirmed = revision) FROM lab.pending_counts", Boolean.class))
        .isTrue();
  }

  @Test
  void aFailedPublishRetainsTheLeaseAndAConfirmedRetryRemovesTheRow() {
    book(0);
    var registry = new SimpleMeterRegistry();
    var metrics = new LabMetrics(registry);
    var relay =
        new ReservationOutbox(
            jdbc, kafka, new ObjectMapper().findAndRegisterModules(), metrics, registry);
    when(kafka.send(eq(LabMessaging.TOPIC), anyString(), any(byte[].class)))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker offline")))
        .thenReturn(CompletableFuture.completedFuture(null));
    relay.publishDue();
    relay.publishDue();
    assertThat(pending()).isOne();
    verify(kafka).send(anyString(), anyString(), any(byte[].class));
    jdbc.update("UPDATE lab.pending_counts SET available_at = now()");
    relay.publishDue();
    verify(kafka, times(2))
        .send(
            eq(LabMessaging.TOPIC),
            eq(ReservationCount.key(beach, LocalDate.of(2030, 6, 2))),
            any(byte[].class));
    assertThat(pending()).isZero();
    assertThat(metrics.publishRetries.count()).isOne();
    assertThat(metrics.published.count()).isOne();
  }
}
