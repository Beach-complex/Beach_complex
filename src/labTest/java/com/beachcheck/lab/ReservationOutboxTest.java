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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.kafka.support.SendResult;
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
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private LabMetrics metrics;
  private ReservationOutbox relay;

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
    metrics = new LabMetrics(registry);
    relay =
        new ReservationOutbox(
            jdbc, kafka, new ObjectMapper().findAndRegisterModules(), metrics, registry);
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
  void oldestAgeIncludesLeasedRowsAndReturnsZeroWhenEmpty() {
    var age = registry.get("beach.lab.outbox.oldest").gauge();
    assertThat(age.value()).isZero();
    book(0);
    jdbc.update(
        "UPDATE lab.pending_counts SET queued_at=now()-interval '1 minute', "
            + "available_at=now()+interval '10 seconds'");
    assertThat(age.value()).isGreaterThanOrEqualTo(60);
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

  @Test
  void partialBatchRemovesOnlyConfirmedRevisionsEvenWhenReceiptsFinishOutOfOrder() {
    book(1);
    book(2);
    book(3);
    var first = new CompletableFuture<SendResult<String, byte[]>>();
    when(kafka.send(anyString(), anyString(), any(byte[].class)))
        .thenReturn(first)
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("not acknowledged")))
        .thenAnswer(
            invocation -> {
              first.complete(null);
              return CompletableFuture.completedFuture(null);
            });
    relay.publishDue();
    assertThat(jdbc.queryForList("SELECT revision FROM lab.pending_counts", Integer.class))
        .containsExactly(2);
    assertThat(metrics.published.count()).isEqualTo(2);
    assertThat(metrics.publishRetries.count()).isOne();
  }

  @Test
  void synchronousFailureLeavesBothFailedAndUnsentRowsForAnotherLease() {
    book(1);
    book(2);
    book(3);
    when(kafka.send(anyString(), anyString(), any(byte[].class)))
        .thenReturn(CompletableFuture.completedFuture(null))
        .thenThrow(new IllegalStateException("metadata timeout"));
    relay.publishDue();
    verify(kafka, times(2)).send(anyString(), anyString(), any(byte[].class));
    assertThat(jdbc.queryForList("SELECT revision FROM lab.pending_counts", Integer.class))
        .containsExactlyInAnyOrder(2, 3);
    assertThat(metrics.published.count()).isOne();
    assertThat(metrics.publishRetries.count()).isEqualTo(2);
  }

  @Test
  void competingRelaysSkipLeasedRowsWithoutHoldingLocksForBrokerConfirms() throws Exception {
    jdbc.update(
        """
        INSERT INTO reservations (user_id, beach_id, reserved_at, status)
        SELECT (SELECT id FROM users LIMIT 1), ?, timestamptz '2030-06-01 15:00:00+00'
             + n * interval '1 second', 'CONFIRMED' FROM generate_series(1, ?) n
        """,
        beach,
        ReservationOutbox.BATCH_SIZE + 1);
    var first = new CompletableFuture<SendResult<String, byte[]>>();
    var submitted = new CountDownLatch(ReservationOutbox.BATCH_SIZE);
    when(kafka.send(anyString(), anyString(), any(byte[].class)))
        .thenAnswer(
            invocation -> {
              submitted.countDown();
              return first;
            })
        .thenAnswer(
            invocation -> {
              submitted.countDown();
              return CompletableFuture.completedFuture(null);
            });
    try (var executor = Executors.newSingleThreadExecutor()) {
      var publishing = executor.submit(relay::publishDue);
      try {
        assertThat(submitted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(jdbc.queryForList("SELECT revision FROM lab.pending_counts FOR UPDATE NOWAIT"))
            .hasSize(ReservationOutbox.BATCH_SIZE + 1);
        relay.publishDue();
        assertThat(pending()).isEqualTo(ReservationOutbox.BATCH_SIZE);
      } finally {
        first.complete(null);
      }
      publishing.get(5, TimeUnit.SECONDS);
    }
    assertThat(pending()).isZero();
    verify(kafka, times(ReservationOutbox.BATCH_SIZE + 1))
        .send(anyString(), anyString(), any(byte[].class));
  }
}
