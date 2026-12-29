package com.beachcheck.lab;

import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@Profile("lab")
class LabMessaging {
  static final String TOPIC = "beach.reservations.daily.v1";
  static final String QUEUE = "beach.reservations.project.v1";
  static final String DEAD_LETTER_QUEUE = QUEUE + ".dlq";

  private final RabbitTemplate rabbit;
  private final LabMetrics metrics;

  LabMessaging(RabbitTemplate rabbit, LabMetrics metrics) {
    this.rabbit = rabbit;
    this.metrics = metrics;
  }

  @Bean
  NewTopic reservationTopic() {
    return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
  }

  @Bean
  Queue projectionDeadLetters() {
    return QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
  }

  @Bean
  Queue projectionQueue() {
    return QueueBuilder.durable(QUEUE)
        .deadLetterExchange("")
        .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
        .build();
  }

  @Bean
  CommonErrorHandler bridgeErrorHandler() {
    // Broker failures must never advance the Kafka offset. Payload validation happens in the
    // worker.
    return new DefaultErrorHandler(new FixedBackOff(2000, FixedBackOff.UNLIMITED_ATTEMPTS));
  }

  @KafkaListener(topics = TOPIC, groupId = "beach-projection-bridge-v1")
  void dispatch(ConsumerRecord<String, byte[]> record) throws Exception {
    MessageProperties properties = new MessageProperties();
    properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
    properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
    properties.setMessageId(record.partition() + "-" + record.offset());
    Message task = new Message(record.value() == null ? new byte[0] : record.value(), properties);
    CorrelationData receipt = new CorrelationData();
    try {
      rabbit.send("", QUEUE, task, receipt);
      if (!receipt.getFuture().get(5, TimeUnit.SECONDS).isAck() || receipt.getReturned() != null) {
        throw new IllegalStateException("RabbitMQ did not route the projection");
      }
      metrics.dispatched.increment();
    } catch (Exception failure) {
      metrics.dispatchRetries.increment();
      if (failure instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw failure;
    }
  }
}
