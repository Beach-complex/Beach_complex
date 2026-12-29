package com.beachcheck.lab;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitRetryTemplateCustomizer;
import org.springframework.classify.BinaryExceptionClassifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.retry.policy.SimpleRetryPolicy;

@Configuration(proxyBeanMethods = false)
@Profile("lab")
class ProjectionRetry {
  private final BinaryExceptionClassifier transientFailure =
      BinaryExceptionClassifier.builder()
          .retryOn(DataAccessResourceFailureException.class)
          .retryOn(TransientDataAccessException.class)
          .traversingCauses()
          .build();

  @Bean
  RabbitRetryTemplateCustomizer projectionRetryPolicy(RabbitProperties properties) {
    return (target, template) -> {
      if (target == RabbitRetryTemplateCustomizer.Target.LISTENER) {
        int attempts = properties.getListener().getSimple().getRetry().getMaxAttempts();
        template.setRetryPolicy(new SimpleRetryPolicy(attempts, transientFailure));
      }
    };
  }

  @Bean
  MessageRecoverer projectionRecovery(LabMetrics metrics) {
    return (message, failure) -> {
      // After bounded backoff, keep valid work in RabbitMQ for the duration of a Redis outage.
      if (transientFailure.classify(failure)) {
        metrics.requeued.increment();
        throw new ImmediateRequeueAmqpException("Redis unavailable");
      }
      metrics.rejected.increment();
      throw new AmqpRejectAndDontRequeueException("Projection sent to dead letters");
    };
  }
}
