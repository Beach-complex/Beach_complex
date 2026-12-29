package com.beachcheck.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitOperations;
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
  static final int PARTITIONS = 3;
  static final String GROUP = "beach-projection-bridge-v1";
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
    return TopicBuilder.name(TOPIC).partitions(PARTITIONS).replicas(1).build();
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

  // Kafka commits the poll only after every persistent delivery is routed and confirmed.
  // A partial failure replays the poll. Redis fences duplicates by beach/day revision.
  @KafkaListener(topics = TOPIC, groupId = GROUP, batch = "true")
  void dispatch(List<ConsumerRecord<String, byte[]>> records) {
    try {
      // Keep a single channel for the poll. Sending on independent channels can reorder
      // snapshots of the same key even with just one bridge and one worker.
      rabbit.invoke(channel -> forward(channel, records));
      metrics.dispatched.increment(records.size());
    } catch (RuntimeException failure) {
      metrics.dispatchRetries.increment(records.size());
      throw failure;
    }
  }

  private Void forward(RabbitOperations channel, List<ConsumerRecord<String, byte[]>> records) {
    var receipts = new ArrayList<CorrelationData>(records.size());
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    for (var record : records) {
      var receipt = new CorrelationData();
      channel.send("", QUEUE, task(record), receipt);
      receipts.add(receipt);
    }
    try {
      for (var receipt : receipts) {
        long remaining = Math.max(0, deadline - System.nanoTime());
        if (!receipt.getFuture().get(remaining, TimeUnit.NANOSECONDS).isAck()
            || receipt.getReturned() != null) {
          throw new IllegalStateException("RabbitMQ did not route the projection");
        }
      }
      return null;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting for RabbitMQ", interrupted);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IllegalStateException("RabbitMQ confirmation failed", failure);
    }
  }

  private Message task(ConsumerRecord<String, byte[]> record) {
    MessageProperties properties = new MessageProperties();
    properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
    properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
    properties.setMessageId(record.partition() + "-" + record.offset());
    return new Message(record.value() == null ? new byte[0] : record.value(), properties);
  }
}
