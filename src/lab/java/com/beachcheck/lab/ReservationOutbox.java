package com.beachcheck.lab;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("lab")
class ReservationOutbox {
  private static final Logger log = LoggerFactory.getLogger(ReservationOutbox.class);
  static final int BATCH_SIZE = 64;
  private static final int MAX_BATCHES = 8;

  // One committed statement claims a bounded batch. No DB connection waits for Kafka.
  // UPDATE RETURNING has no ordering guarantee, so sort the snapshots within each key.
  private static final String CLAIM =
      """
      WITH candidate AS (
          SELECT beach_id, visit_date, revision
          FROM lab.pending_counts
          WHERE available_at <= now()
          ORDER BY available_at
          LIMIT ? FOR UPDATE SKIP LOCKED
      ), claimed AS (
          UPDATE lab.pending_counts AS pending
          SET available_at = now() + interval '20 seconds'
          FROM candidate
          WHERE (pending.beach_id, pending.visit_date, pending.revision) =
                (candidate.beach_id, candidate.visit_date, candidate.revision)
          RETURNING pending.beach_id, pending.visit_date, pending.revision, pending.confirmed
      )
      SELECT * FROM claimed ORDER BY beach_id, visit_date, revision
      """;

  private final JdbcTemplate jdbc;
  private final KafkaTemplate<String, byte[]> kafka;
  private final ObjectMapper mapper;
  private final LabMetrics metrics;

  ReservationOutbox(
      JdbcTemplate jdbc,
      KafkaTemplate<String, byte[]> kafka,
      ObjectMapper mapper,
      LabMetrics metrics,
      MeterRegistry registry) {
    this.jdbc = jdbc;
    this.kafka = kafka;
    this.mapper = mapper;
    this.metrics = metrics;
    Gauge.builder(
            "beach.lab.outbox.pending",
            jdbc,
            db -> db.queryForObject("SELECT count(*) FROM lab.pending_counts", Long.class))
        .description("Reservation snapshots awaiting Kafka acknowledgement")
        .register(registry);
    Gauge.builder(
            "beach.lab.outbox.oldest",
            jdbc,
            db ->
                db.queryForObject(
                    "SELECT greatest(0, extract(epoch FROM now() - min(queued_at))) FROM lab.pending_counts",
                    Double.class))
        .baseUnit("seconds")
        .description("Age of the oldest pending snapshot, including active leases")
        .register(registry);
  }

  @Scheduled(fixedDelay = 100)
  void publishDue() {
    for (int i = 0; i < MAX_BATCHES; i++) {
      var snapshots = jdbc.query(CLAIM, ReservationOutbox::map, BATCH_SIZE);
      if (snapshots.isEmpty() || !publish(snapshots) || snapshots.size() < BATCH_SIZE) {
        return;
      }
    }
  }

  private boolean publish(List<ReservationCount> snapshots) {
    // One deadline for the entire batch, shorter than its lease. Stop submitting on a
    // synchronous broker failure: send() itself can block while obtaining metadata.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
    var receipts = new ArrayList<CompletableFuture<?>>();
    try {
      for (var snapshot : snapshots) {
        if (System.nanoTime() >= deadline) {
          break;
        }
        receipts.add(
            kafka.send(LabMessaging.TOPIC, snapshot.key(), mapper.writeValueAsBytes(snapshot)));
      }
      CompletableFuture.allOf(receipts.toArray(CompletableFuture[]::new))
          .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (ExecutionException
        | TimeoutException
        | JsonProcessingException
        | RuntimeException error) {
      log.warn("Incomplete Kafka publish ({})", error.getClass().getSimpleName());
    }

    // A timeout or an exceptional future must never discard an unacknowledged snapshot.
    var confirmed = new ArrayList<ReservationCount>();
    for (int i = 0; i < receipts.size(); i++) {
      var receipt = receipts.get(i);
      if (receipt.isDone() && !receipt.isCompletedExceptionally()) {
        confirmed.add(snapshots.get(i));
      }
    }
    if (!confirmed.isEmpty()) {
      jdbc.batchUpdate(
          "DELETE FROM lab.pending_counts WHERE beach_id = ? AND visit_date = ? AND revision = ?",
          confirmed,
          confirmed.size(),
          (statement, snapshot) -> {
            statement.setObject(1, snapshot.beachId());
            statement.setObject(2, snapshot.visitDate());
            statement.setInt(3, snapshot.revision());
          });
      metrics.published.increment(confirmed.size());
    }
    int deferred = snapshots.size() - confirmed.size();
    metrics.publishRetries.increment(deferred);
    return deferred == 0;
  }

  private static ReservationCount map(ResultSet row, int rowNumber) throws SQLException {
    return new ReservationCount(
        row.getObject("beach_id", UUID.class),
        row.getObject("visit_date", LocalDate.class),
        row.getInt("revision"),
        row.getInt("confirmed"));
  }
}
