package com.beachcheck.lab;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Measure committed progress, including records already fetched but awaiting RabbitMQ. */
@Component
@Profile("lab")
class KafkaGroupLag {
  private static final Logger log = LoggerFactory.getLogger(KafkaGroupLag.class);
  private final Admin admin;
  private final Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
  private final Map<TopicPartition, OffsetSpec> earliest = new HashMap<>();
  private volatile Map<TopicPartition, Double> lag = Map.of();

  KafkaGroupLag(KafkaAdmin settings, MeterRegistry registry) {
    var properties = new HashMap<>(settings.getConfigurationProperties());
    properties.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 2500);
    properties.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 3500);
    admin = Admin.create(properties);
    for (int i = 0; i < LabMessaging.PARTITIONS; i++) {
      var partition = new TopicPartition(LabMessaging.TOPIC, i);
      latest.put(partition, OffsetSpec.latest());
      earliest.put(partition, OffsetSpec.earliest());
      Gauge.builder(
              "beach.lab.kafka.group.lag",
              this,
              observer -> observer.lag.getOrDefault(partition, Double.NaN))
          .tag("partition", Integer.toString(i))
          .description("Available records not yet committed by the reservation bridge")
          .register(registry);
    }
  }

  // No network calls on the metrics endpoint. Publish a complete sample or no data.
  @Scheduled(fixedDelay = 5000)
  void refresh() {
    try {
      var group =
          admin.listConsumerGroupOffsets(LabMessaging.GROUP).partitionsToOffsetAndMetadata();
      var starts = admin.listOffsets(earliest).all();
      var ends = admin.listOffsets(latest).all();
      var committed = group.get();
      var first = starts.get();
      var last = ends.get();
      var sample = new HashMap<TopicPartition, Double>();
      for (var partition : latest.keySet()) {
        sample.put(
            partition,
            remaining(
                first.get(partition).offset(),
                last.get(partition).offset(),
                committed.get(partition)));
      }
      lag = Map.copyOf(sample);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      lag = Map.of();
    } catch (ExecutionException | RuntimeException unavailable) {
      lag = Map.of();
      log.debug("Kafka group offsets unavailable", unavailable);
    }
  }

  static double remaining(long start, long end, OffsetAndMetadata committed) {
    long next = committed == null ? start : Math.max(start, committed.offset());
    return Math.max(0, end - next);
  }

  @PreDestroy
  void close() {
    admin.close(Duration.ofSeconds(2));
  }
}
