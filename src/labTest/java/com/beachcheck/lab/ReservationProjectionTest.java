package com.beachcheck.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class ReservationProjectionTest {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.11-alpine").withExposedPorts(6379);

  private static LettuceConnectionFactory connection;
  private static StringRedisTemplate redis;
  private final ObjectMapper mapper =
      new ObjectMapper()
          .findAndRegisterModules()
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final LabMetrics metrics = new LabMetrics(registry);

  @BeforeAll
  static void connect() {
    connection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
    connection.afterPropertiesSet();
    redis = new StringRedisTemplate(connection);
  }

  @AfterAll
  static void disconnect() {
    connection.destroy();
  }

  @Test
  void cancellationWinsEvenWhenCreationIsLateOrReplayed() throws Exception {
    UUID beach = UUID.randomUUID();
    LocalDate day = LocalDate.of(2030, 6, 1);
    var projection = new ReservationProjection(redis, mapper, metrics);
    var created = new Message(mapper.writeValueAsBytes(new ReservationCount(beach, day, 1, 1)));
    var cancelled = new Message(mapper.writeValueAsBytes(new ReservationCount(beach, day, 2, 0)));
    projection.project(cancelled);
    projection.project(created);
    projection.project(cancelled);

    var jdbc = mock(JdbcTemplate.class);
    var api =
        new ReservationCountController(
            redis, jdbc, metrics, new RedisResilience().redisReadCircuit(registry));
    assertThat(api.count(beach, day))
        .isEqualTo(new ReservationCountController.CountResponse(beach, day, 2, 0, "REDIS"));
    verifyNoInteractions(jdbc);
    assertThat(metrics.applied.count()).isOne();
    assertThat(metrics.ignored.count()).isEqualTo(2);
    assertThat(metrics.redisReads.count()).isOne();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "null", "{}", "not-json", "{\"confirmed\":null}"})
  void malformedMessagesAreRejected(String body) {
    var projection = new ReservationProjection(redis, mapper, metrics);
    assertThatThrownBy(() -> projection.project(new Message(body.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    assertThat(metrics.applied.count()).isZero();
  }

  @Test
  void invalidCountsAndVersionsCannotOverwriteRedis() {
    UUID beach = UUID.randomUUID();
    LocalDate day = LocalDate.of(2030, 6, 1);
    var projection = new ReservationProjection(redis, mapper, metrics);
    for (String fields :
        new String[] {
          "\"confirmed\":-1,\"revision\":1",
          "\"confirmed\":2,\"revision\":0",
          "\"confirmed\":1,\"revision\":\"2\"",
          "\"confirmed\":1,\"revision\":2,\"revision\":3",
          "\"confirmed\":1.5,\"revision\":2",
          "\"confirmed\":1",
          "\"revision\":1"
        }) {
      String body = "{\"beachId\":\"" + beach + "\",\"visitDate\":\"" + day + "\"," + fields + "}";
      assertThatThrownBy(
              () -> projection.project(new Message(body.getBytes(StandardCharsets.UTF_8))))
          .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }
    assertThat(redis.hasKey(ReservationCount.key(beach, day))).isFalse();
  }
}
