package com.beachcheck.lab;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.util.List;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
@Profile("lab")
class ReservationProjection {
  // Compare and replace both fields atomically, even with competing workers or redelivery.
  private static final DefaultRedisScript<Long> APPLY =
      new DefaultRedisScript<>(
          """
      local previous = redis.call('HGET', KEYS[1], 'revision')
      if previous and tonumber(previous) >= tonumber(ARGV[1]) then
        return 0
      end
      redis.call('HSET', KEYS[1], 'revision', ARGV[1], 'confirmed', ARGV[2])
      return 1
      """,
          Long.class);

  private final StringRedisTemplate redis;
  private final ObjectReader reader;
  private final LabMetrics metrics;

  ReservationProjection(StringRedisTemplate redis, ObjectMapper mapper, LabMetrics metrics) {
    this.redis = redis;
    ObjectMapper strict = mapper.copy();
    strict
        .coercionConfigFor(LogicalType.Integer)
        .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
    this.reader =
        strict
            .readerFor(ReservationCount.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    this.metrics = metrics;
  }

  @RabbitListener(queues = LabMessaging.QUEUE)
  void project(Message message) {
    ReservationCount snapshot;
    try {
      snapshot = reader.readValue(message.getBody());
    } catch (IOException invalid) {
      throw new AmqpRejectAndDontRequeueException("Invalid reservation snapshot");
    }
    if (snapshot == null) {
      throw new AmqpRejectAndDontRequeueException("Empty reservation snapshot");
    }
    Long applied =
        redis.execute(
            APPLY,
            List.of(snapshot.key()),
            Integer.toString(snapshot.revision()),
            Integer.toString(snapshot.confirmed()));
    if (applied == null) {
      throw new IllegalStateException("Missing Redis projection result");
    }
    (applied == 1 ? metrics.applied : metrics.ignored).increment();
  }
}
