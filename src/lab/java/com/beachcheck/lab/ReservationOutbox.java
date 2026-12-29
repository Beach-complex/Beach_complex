package com.beachcheck.lab;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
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

  // One committed statement claims a row. No DB connection is held while waiting for Kafka.
  private static final String CLAIM =
      """
      WITH candidate AS (
          SELECT beach_id, visit_date, revision
          FROM lab.pending_counts
          WHERE available_at <= now()
          ORDER BY available_at
          LIMIT 1 FOR UPDATE SKIP LOCKED
      )
      UPDATE lab.pending_counts AS pending
      SET available_at = now() + interval '20 seconds'
      FROM candidate
      WHERE (pending.beach_id, pending.visit_date, pending.revision) =
            (candidate.beach_id, candidate.visit_date, candidate.revision)
      RETURNING pending.beach_id, pending.visit_date, pending.revision, pending.confirmed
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
  }

  @Scheduled(fixedDelay = 250)
  void publishDue() {
    for (int i = 0; i < 25; i++) {
      Optional<ReservationCount> next =
          jdbc.query(CLAIM, ReservationOutbox::map).stream().findFirst();
      if (next.isEmpty()) {
        return;
      }
      ReservationCount snapshot = next.get();
      try {
        kafka
            .send(LabMessaging.TOPIC, snapshot.key(), mapper.writeValueAsBytes(snapshot))
            .get(12, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException
          | TimeoutException
          | JsonProcessingException
          | RuntimeException error) {
        metrics.publishRetries.increment();
        log.warn(
            "Kafka publish deferred until lease expires ({})", error.getClass().getSimpleName());
        return;
      }
      jdbc.update(
          "DELETE FROM lab.pending_counts WHERE beach_id = ? AND visit_date = ? AND revision = ?",
          snapshot.beachId(),
          snapshot.visitDate(),
          snapshot.revision());
      metrics.published.increment();
    }
  }

  private static ReservationCount map(ResultSet row, int rowNumber) throws SQLException {
    return new ReservationCount(
        row.getObject("beach_id", UUID.class),
        row.getObject("visit_date", LocalDate.class),
        row.getInt("revision"),
        row.getInt("confirmed"));
  }
}
