package com.beachcheck.lab;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.junit.jupiter.api.Test;

class KafkaGroupLagTest {
  @Test
  void measuresCommittedPositionAndBoundsItByRetainedOffsets() {
    assertThat(KafkaGroupLag.remaining(10, 40, new OffsetAndMetadata(15))).isEqualTo(25);
    assertThat(KafkaGroupLag.remaining(10, 40, null)).isEqualTo(30);
    assertThat(KafkaGroupLag.remaining(10, 40, new OffsetAndMetadata(4))).isEqualTo(30);
    assertThat(KafkaGroupLag.remaining(10, 40, new OffsetAndMetadata(41))).isZero();
  }
}
