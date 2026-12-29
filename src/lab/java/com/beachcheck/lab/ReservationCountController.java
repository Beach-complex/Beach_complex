package com.beachcheck.lab;

import com.beachcheck.global.exception.ApiException;
import com.beachcheck.global.exception.ErrorCode;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("lab")
class ReservationCountController {
  private final StringRedisTemplate redis;
  private final JdbcTemplate jdbc;
  private final LabMetrics metrics;
  private final CircuitBreaker redisReadCircuit;

  ReservationCountController(
      StringRedisTemplate redis,
      JdbcTemplate jdbc,
      LabMetrics metrics,
      CircuitBreaker redisReadCircuit) {
    this.redis = redis;
    this.jdbc = jdbc;
    this.metrics = metrics;
    this.redisReadCircuit = redisReadCircuit;
  }

  @GetMapping("/api/beaches/{beachId}/reservation-count")
  CountResponse count(
      @PathVariable UUID beachId,
      @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
    try {
      List<String> fields =
          redisReadCircuit.executeSupplier(
              () ->
                  redis
                      .<String, String>opsForHash()
                      .multiGet(
                          ReservationCount.key(beachId, date), List.of("revision", "confirmed")));
      if (fields.get(0) != null && fields.get(1) != null) {
        CountResponse result =
            new CountResponse(
                beachId,
                date,
                Integer.parseInt(fields.get(0)),
                Integer.parseInt(fields.get(1)),
                "REDIS");
        metrics.redisReads.increment();
        return result;
      }
    } catch (CallNotPermittedException open) {
      metrics.bypassed.increment();
    } catch (DataAccessException | NumberFormatException error) {
      metrics.readErrors.increment();
    }

    metrics.postgresReads.increment();
    return jdbc
        .query(
            """
        SELECT coalesce(c.revision, 0), coalesce(c.confirmed, 0)
        FROM beaches b
        LEFT JOIN lab.daily_counts c ON c.beach_id = b.id AND c.visit_date = ?
        WHERE b.id = ?
        """,
            (row, index) ->
                new CountResponse(beachId, date, row.getInt(1), row.getInt(2), "POSTGRES"),
            date,
            beachId)
        .stream()
        .findFirst()
        .orElseThrow(() -> new ApiException(ErrorCode.BEACH_NOT_FOUND));
  }

  record CountResponse(
      UUID beachId, LocalDate visitDate, int revision, int confirmed, String source) {}
}
