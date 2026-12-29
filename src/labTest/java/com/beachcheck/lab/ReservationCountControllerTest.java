package com.beachcheck.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.beachcheck.lab.ReservationCountController.CountResponse;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

@ExtendWith(MockitoExtension.class)
class ReservationCountControllerTest {
  private final UUID beach = UUID.randomUUID();
  private final LocalDate day = LocalDate.of(2030, 6, 1);
  private final String key = ReservationCount.key(beach, day);
  private final List<String> fields = List.of("revision", "confirmed");
  private final CountResponse authoritative = new CountResponse(beach, day, 3, 1, "POSTGRES");
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final LabMetrics metrics = new LabMetrics(registry);
  private final CircuitBreaker breaker = new RedisResilience().redisReadCircuit(registry);
  @Mock HashOperations<String, String, String> hashes;
  private ReservationCountController api;

  @BeforeEach
  void setup() {
    var jdbc = mock(JdbcTemplate.class);
    var redis = mock(StringRedisTemplate.class);
    when(redis.<String, String>opsForHash()).thenReturn(hashes);
    when(jdbc.query(
            anyString(), ArgumentMatchers.<RowMapper<CountResponse>>any(), eq(day), eq(beach)))
        .thenReturn(List.of(authoritative));
    api = new ReservationCountController(redis, jdbc, metrics, breaker);
  }

  @Test
  void twoFailuresBypassFurtherReadsUntilOneSuccessfulProbe() {
    when(hashes.multiGet(key, fields))
        .thenThrow(new RedisConnectionFailureException("offline"))
        .thenThrow(new RedisConnectionFailureException("offline"))
        .thenReturn(List.of("3", "1"));
    for (int i = 0; i < 5; i++) {
      assertThat(api.count(beach, day)).isEqualTo(authoritative);
    }
    verify(hashes, times(2)).multiGet(key, fields);
    assertThat(metrics.readErrors.count()).isEqualTo(2);
    assertThat(metrics.bypassed.count()).isEqualTo(3);
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    var gauge = registry.get("beach.lab.read.circuit.open").gauge();
    assertThat(gauge.value()).isOne();

    breaker.transitionToHalfOpenState();
    assertThat(api.count(beach, day)).isEqualTo(new CountResponse(beach, day, 3, 1, "REDIS"));
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    assertThat(gauge.value()).isZero();
  }

  @Test
  void missingOrCorruptKeysDoNotBlockReadsOfOtherKeys() {
    when(hashes.multiGet(key, fields))
        .thenReturn(Arrays.asList(null, null))
        .thenReturn(List.of("broken", "1"));
    assertThat(api.count(beach, day)).isEqualTo(authoritative);
    assertThat(api.count(beach, day)).isEqualTo(authoritative);
    assertThat(metrics.bypassed.count()).isZero();
    assertThat(metrics.readErrors.count()).isOne();
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
  }
}
