package com.beachcheck.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.RedisConnectionFailureException;

class LabMessagingTest {
  private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
  private final LabMetrics metrics = new LabMetrics(new SimpleMeterRegistry());
  private final LabMessaging bridge = new LabMessaging(rabbit, metrics);
  private final ConsumerRecord<String, byte[]> record =
      new ConsumerRecord<>(
          LabMessaging.TOPIC, 2, 4, "bucket", "{}".getBytes(StandardCharsets.UTF_8));

  private void configureReceipt(boolean ack, boolean returned) {
    doAnswer(
            invocation -> {
              Message task = invocation.getArgument(2);
              CorrelationData receipt = invocation.getArgument(3);
              assertThat(task.getMessageProperties().getDeliveryMode())
                  .isEqualTo(MessageDeliveryMode.PERSISTENT);
              assertThat(task.getMessageProperties().getMessageId()).isEqualTo("2-4");
              assertThat(task.getBody()).isEqualTo(record.value());
              if (returned) {
                receipt.setReturned(
                    new ReturnedMessage(task, 312, "NO_ROUTE", "", LabMessaging.QUEUE));
              }
              receipt.getFuture().complete(new CorrelationData.Confirm(ack, null));
              return null;
            })
        .when(rabbit)
        .send(eq(""), eq(LabMessaging.QUEUE), any(Message.class), any(CorrelationData.class));
  }

  @Test
  void acceptsRoutedConfirmedMessages() throws Exception {
    configureReceipt(true, false);
    bridge.dispatch(record);
    assertThat(metrics.dispatched.count()).isOne();
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,true"})
  void nackOrUnroutableAckDoesNotCompleteKafkaRecord(boolean ack, boolean returned) {
    configureReceipt(ack, returned);
    assertThatThrownBy(() -> bridge.dispatch(record)).isInstanceOf(IllegalStateException.class);
    assertThat(metrics.dispatchRetries.count()).isOne();
    assertThat(metrics.dispatched.count()).isZero();
  }

  @Test
  void onlyTransientFailuresRequeueAfterBackoff() {
    var recoverer = new ProjectionRetry().projectionRecovery(metrics);
    var task = new Message(record.value());
    var unavailable = new RuntimeException(new RedisConnectionFailureException("offline"));
    assertThatThrownBy(() -> recoverer.recover(task, unavailable))
        .isInstanceOf(ImmediateRequeueAmqpException.class);
    assertThatThrownBy(() -> recoverer.recover(task, new IllegalArgumentException("bad event")))
        .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    assertThat(metrics.requeued.count()).isOne();
    assertThat(metrics.rejected.count()).isOne();
  }
}
