package com.beachcheck.lab;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitRetryTemplateCustomizer;
import org.springframework.classify.BinaryExceptionClassifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.retry.policy.SimpleRetryPolicy;

@Configuration(proxyBeanMethods = false)
@Profile("lab")
class RedisResilience {
  // Only the strict decoder knows that a message is invalid. Redis can also be reachable
  // but still loading its AOF, which does not always map to a connection exception.
  private final BinaryExceptionClassifier retryable =
      BinaryExceptionClassifier.builder()
          .notRetryOn(AmqpRejectAndDontRequeueException.class)
          .traversingCauses()
          .build();

  // Protect interactive reads without suppressing worker retries that repair the cache.
  @Bean
  CircuitBreaker redisReadCircuit(MeterRegistry registry) {
    var circuit =
        CircuitBreaker.of(
            "lab-redis-reads",
            CircuitBreakerConfig.custom()
                .slidingWindowSize(4)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(2))
                .permittedNumberOfCallsInHalfOpenState(1)
                .recordExceptions(DataAccessException.class)
                .build());
    Gauge.builder(
            "beach.lab.read.circuit.open",
            circuit,
            breaker -> breaker.getState() == CircuitBreaker.State.CLOSED ? 0 : 1)
        .description("Redis read circuit open or awaiting a successful probe")
        .register(registry);
    return circuit;
  }

  @Bean
  RabbitRetryTemplateCustomizer projectionRetryPolicy(RabbitProperties properties) {
    return (target, template) -> {
      if (target == RabbitRetryTemplateCustomizer.Target.LISTENER) {
        int attempts = properties.getListener().getSimple().getRetry().getMaxAttempts();
        template.setRetryPolicy(new SimpleRetryPolicy(attempts, retryable));
      }
    };
  }

  @Bean
  MessageRecoverer projectionRecovery(LabMetrics metrics) {
    return (message, failure) -> {
      // After bounded backoff, keep valid work in RabbitMQ for the duration of a Redis outage.
      if (retryable.classify(failure)) {
        metrics.requeued.increment();
        String reason =
            NestedExceptionUtils.getMostSpecificCause(failure).getClass().getSimpleName();
        throw new ImmediateRequeueAmqpException("Projection deferred (" + reason + ")");
      }
      metrics.rejected.increment();
      throw new AmqpRejectAndDontRequeueException("Projection sent to dead letters");
    };
  }
}
