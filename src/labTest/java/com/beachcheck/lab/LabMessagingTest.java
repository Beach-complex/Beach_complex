package com.beachcheck.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;

class LabMessagingTest {
  private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
  private final LabMetrics metrics = new LabMetrics(new SimpleMeterRegistry());
  private final LabMessaging bridge = new LabMessaging(rabbit, metrics);
  private final ConsumerRecord<String, byte[]> record =
      new ConsumerRecord<>(
          LabMessaging.TOPIC, 2, 4, "bucket", "{}".getBytes(StandardCharsets.UTF_8));

  @BeforeEach
  void scopedChannel() {
    doAnswer(
            invocation -> {
              RabbitOperations.OperationsCallback<Void> operation = invocation.getArgument(0);
              return operation.doInRabbit(rabbit);
            })
        .when(rabbit)
        .invoke(any());
  }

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
    bridge.dispatch(List.of(record));
    assertThat(metrics.dispatched.count()).isOne();
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,true"})
  void nackOrUnroutableAckDoesNotCompleteKafkaRecord(boolean ack, boolean returned) {
    configureReceipt(ack, returned);
    assertThatThrownBy(() -> bridge.dispatch(List.of(record)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(metrics.dispatchRetries.count()).isOne();
    assertThat(metrics.dispatched.count()).isZero();
  }

  @Test
  void oneUnroutedDeliveryRequiresReplayingTheEntirePoll() {
    var receipts = new ArrayList<CorrelationData>();
    var second = new ConsumerRecord<>(LabMessaging.TOPIC, 2, 5, "bucket", record.value());
    doAnswer(
            invocation -> {
              Message task = invocation.getArgument(2);
              CorrelationData receipt = invocation.getArgument(3);
              receipts.add(receipt);
              if (receipts.size() == 2) {
                assertThat(task.getMessageProperties().getMessageId()).isEqualTo("2-5");
                receipt.setReturned(
                    new ReturnedMessage(task, 312, "NO_ROUTE", "", LabMessaging.QUEUE));
                receipt.getFuture().complete(new CorrelationData.Confirm(true, null));
                receipts.get(0).getFuture().complete(new CorrelationData.Confirm(true, null));
              }
              return null;
            })
        .when(rabbit)
        .send(eq(""), eq(LabMessaging.QUEUE), any(Message.class), any(CorrelationData.class));

    assertThatThrownBy(() -> bridge.dispatch(List.of(record, second)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(metrics.dispatchRetries.count()).isEqualTo(2);
    assertThat(metrics.dispatched.count()).isZero();
  }

  @Test
  void onlyExplicitlyInvalidPayloadsAreDeadLettered() {
    var recoverer = new RedisResilience().projectionRecovery(metrics);
    var task = new Message(record.value());
    var unavailable = new RuntimeException(new RedisConnectionFailureException("offline"));
    assertThatThrownBy(() -> recoverer.recover(task, unavailable))
        .isInstanceOf(ImmediateRequeueAmqpException.class);
    var loading =
        new RuntimeException(new RedisSystemException("LOADING", new IllegalStateException()));
    assertThatThrownBy(() -> recoverer.recover(task, loading))
        .isInstanceOf(ImmediateRequeueAmqpException.class);
    var invalid = new RuntimeException(new AmqpRejectAndDontRequeueException("bad event"));
    assertThatThrownBy(() -> recoverer.recover(task, invalid))
        .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    assertThat(metrics.requeued.count()).isEqualTo(2);
    assertThat(metrics.rejected.count()).isOne();
  }
}
