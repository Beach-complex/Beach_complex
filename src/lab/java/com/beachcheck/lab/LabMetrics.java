package com.beachcheck.lab;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Register zeroes at startup so the dashboard distinguishes idle stages from missing data. */
@Component
@Profile("lab")
class LabMetrics {
  final Counter published;
  final Counter publishRetries;
  final Counter dispatched;
  final Counter dispatchRetries;
  final Counter applied;
  final Counter ignored;
  final Counter requeued;
  final Counter rejected;
  final Counter redisReads;
  final Counter postgresReads;
  final Counter readErrors;
  final Counter bypassed;

  LabMetrics(MeterRegistry registry) {
    published = registry.counter("beach.lab.publish", "result", "confirmed");
    publishRetries = registry.counter("beach.lab.publish", "result", "retry");
    dispatched = registry.counter("beach.lab.bridge", "result", "confirmed");
    dispatchRetries = registry.counter("beach.lab.bridge", "result", "retry");
    applied = registry.counter("beach.lab.projection", "result", "applied");
    ignored = registry.counter("beach.lab.projection", "result", "ignored");
    requeued = registry.counter("beach.lab.projection", "result", "requeued");
    rejected = registry.counter("beach.lab.projection", "result", "rejected");
    redisReads = registry.counter("beach.lab.read", "source", "redis");
    postgresReads = registry.counter("beach.lab.read", "source", "postgres");
    readErrors = registry.counter("beach.lab.read.errors");
    bypassed = registry.counter("beach.lab.read.bypassed");
  }
}
