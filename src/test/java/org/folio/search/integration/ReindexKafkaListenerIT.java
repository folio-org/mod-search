package org.folio.search.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.awaitility.Durations.ONE_HUNDRED_MILLISECONDS;
import static org.awaitility.Durations.ONE_MINUTE;
import static org.folio.search.integration.ReindexKafkaListenerIT.KafkaListenerTestConfiguration;
import static org.folio.search.service.reindex.ReindexConstants.REINDEX_JOB_ID_HEADER;
import static org.folio.spring.integration.XOkapiHeaders.TENANT;
import static org.folio.support.TestConstants.TENANT_ID;
import static org.folio.support.TestConstants.reindexRangeIndexTopic;
import static org.folio.support.TestConstants.reindexRecordsTopic;
import static org.folio.support.utils.JsonTestUtils.asJsonString;
import static org.folio.support.utils.KafkaTestUtils.FOLIO_ENV;
import static org.folio.support.utils.KafkaTestUtils.FOLIO_ENV_VAL;
import static org.folio.support.utils.KafkaTestUtils.sendMessage;
import static org.folio.support.utils.TestUtils.removeEnvProperty;
import static org.folio.support.utils.TestUtils.setEnvProperty;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.folio.search.configuration.kafka.ReindexKafkaConfiguration;
import org.folio.search.integration.message.ReindexKafkaListener;
import org.folio.search.model.event.ReindexFileReadyEvent;
import org.folio.search.model.event.ReindexRangeIndexEvent;
import org.folio.search.model.event.ReindexRecordType;
import org.folio.search.model.event.ReindexRecordsEvent;
import org.folio.search.service.consortium.ConsortiumTenantExecutor;
import org.folio.search.service.reindex.ReindexJobEventFilter;
import org.folio.search.service.reindex.ReindexJobEventFilter.ReindexEventInfo;
import org.folio.search.service.reindex.ReindexOrchestrationService;
import org.folio.spring.DefaultFolioExecutionContext;
import org.folio.spring.FolioExecutionContext;
import org.folio.spring.service.SystemUserScopedExecutionService;
import org.folio.spring.testing.type.IntegrationTest;
import org.folio.spring.tools.kafka.FolioKafkaProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.resilience.annotation.EnableResilientMethods;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@EmbeddedKafka(topics = {
  "reindex-listener-it.test_tenant.inventory.reindex-records",
  "reindex-listener-it.test_tenant.inventory.reindex.file-ready",
  "reindex-listener-it.test_tenant.search.reindex.range-index"
})
@IntegrationTest
@Import(KafkaListenerTestConfiguration.class)
@SpringBootTest(
  classes = {ReindexKafkaListener.class, FolioKafkaProperties.class},
  properties = {FOLIO_ENV, "folio.kafka.retry-interval-ms=100", "spring.kafka.consumer.auto-offset-reset=earliest"},
  webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ReindexKafkaListenerIT {
  private static final String REINDEX_FILE_READY_TOPIC =
    "reindex-listener-it.test_tenant.inventory.reindex.file-ready";

  @MockitoBean
  private ConsortiumTenantExecutor executionService;
  @MockitoBean
  private SystemUserScopedExecutionService systemUserScopedExecutionService;
  @MockitoBean
  private ReindexOrchestrationService reindexService;
  @MockitoBean
  private ReindexJobEventFilter jobEventFilter;

  @Autowired
  @SuppressWarnings("SpringJavaInjectionPointsAutowiringInspection")
  private EmbeddedKafkaBroker embeddedKafka;

  private KafkaProducer<String, String> kafkaProducer;

  @BeforeAll
  static void beforeAll() {
    setEnvProperty(FOLIO_ENV_VAL);
  }

  @AfterAll
  static void afterAll() {
    removeEnvProperty();
  }

  @BeforeEach
  void setUp() {
    lenient().when(systemUserScopedExecutionService.executeSystemUserScoped(eq(TENANT_ID), any()))
      .thenAnswer(invocation -> invocation.<Callable<?>>getArgument(1).call());
    lenient().when(executionService.execute(any()))
      .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(0).get());
    lenient().when(jobEventFilter.shouldProcess(any())).thenReturn(true);

    var configs = KafkaTestUtils.producerProps(embeddedKafka);
    configs.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    kafkaProducer = new KafkaProducer<>(configs);
  }

  @Test
  void handleReindexRangeEvents_positive() {
    var indexEvent = new ReindexRangeIndexEvent();
    indexEvent.setTenant(TENANT_ID);
    indexEvent.setId(UUID.randomUUID());
    sendMessage(indexEvent, reindexRangeIndexTopic(TENANT_ID), kafkaProducer);
    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
  }

  @Test
  void handleReindexRangeEvents_negative_shouldRetryProcessing() {
    var indexEvent = new ReindexRangeIndexEvent();
    indexEvent.setTenant(TENANT_ID);
    indexEvent.setId(UUID.randomUUID());

    when(reindexService.process(indexEvent)).thenThrow(new RuntimeException("Failed to process"));

    sendMessage(indexEvent, reindexRangeIndexTopic(TENANT_ID), kafkaProducer);

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService, times(3)).process(indexEvent));
  }

  @Test
  void handleReindexRecordsEvent_positive() {
    var indexEvent = new ReindexRecordsEvent();
    indexEvent.setTenant(TENANT_ID);
    indexEvent.setRecordType(ReindexRecordType.INSTANCE);
    indexEvent.setRecords(List.of(reindexRecord()));
    var mergeRangeId = UUID.randomUUID().toString();

    sendMessage(mergeRangeId, indexEvent, reindexRecordsTopic(TENANT_ID),
      kafkaProducer);

    indexEvent.setRangeId(mergeRangeId);
    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
  }

  @Test
  void handleReindexFileReadyEvent_positive() {
    var indexEvent = new ReindexFileReadyEvent(
      TENANT_ID, ReindexRecordType.INSTANCE, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
      "s3-bucket", "s3/path/object", "2026-01-01T00:00:00Z");

    sendMessage(UUID.randomUUID().toString(), indexEvent, REINDEX_FILE_READY_TOPIC, kafkaProducer);

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
  }

  @Test
  void handleReindexFileReadyEvent_negative_shouldRetryProcessing() {
    var indexEvent = new ReindexFileReadyEvent(
      TENANT_ID, ReindexRecordType.INSTANCE, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
      "s3-bucket", "s3/path/object", "2026-01-01T00:00:00Z");

    when(reindexService.process(indexEvent)).thenThrow(new RuntimeException("Failed to process"));

    sendMessage(UUID.randomUUID().toString(), indexEvent, REINDEX_FILE_READY_TOPIC, kafkaProducer);

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService, times(3)).process(indexEvent));
  }

  @Test
  void handleReindexRecordsEvent_positive_passesJobIdFromHeaderToFilter() {
    var indexEvent = new ReindexRecordsEvent();
    indexEvent.setTenant(TENANT_ID);
    indexEvent.setRecordType(ReindexRecordType.INSTANCE);
    indexEvent.setRecords(List.of(reindexRecord()));
    var mergeRangeId = UUID.randomUUID().toString();
    var reindexJobId = UUID.randomUUID().toString();

    sendMessageWithJobId(mergeRangeId, indexEvent, reindexRecordsTopic(TENANT_ID), reindexJobId);

    indexEvent.setRangeId(mergeRangeId);
    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
    assertThat(capturedEventInfo(mergeRangeId)).isEqualTo(
      new ReindexEventInfo("reindex-records", TENANT_ID, mergeRangeId, reindexJobId, "header"));
  }

  @Test
  void handleReindexRecordsEvent_negative_skipsEventRejectedByFilter() {
    var indexEvent = new ReindexRecordsEvent();
    indexEvent.setTenant(TENANT_ID);
    indexEvent.setRecordType(ReindexRecordType.INSTANCE);
    indexEvent.setRecords(List.of(reindexRecord()));
    var mergeRangeId = UUID.randomUUID().toString();
    when(jobEventFilter.shouldProcess(any())).thenReturn(false);

    sendMessageWithJobId(mergeRangeId, indexEvent, reindexRecordsTopic(TENANT_ID), UUID.randomUUID().toString());

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      assertThat(capturedEventInfo(mergeRangeId)).isNotNull());
    verify(reindexService, after(500).never()).process(any(ReindexRecordsEvent.class));
  }

  @Test
  void handleReindexFileReadyEvent_positive_fallsBackToTraceIdWithoutHeader() {
    var rangeId = UUID.randomUUID().toString();
    var traceId = UUID.randomUUID().toString();
    var indexEvent = new ReindexFileReadyEvent(TENANT_ID, ReindexRecordType.INSTANCE, rangeId, traceId,
      "s3-bucket", "s3/path/object", "2026-01-01T00:00:00Z");

    sendMessage(rangeId, indexEvent, REINDEX_FILE_READY_TOPIC, kafkaProducer);

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
    assertThat(capturedEventInfo(rangeId)).isEqualTo(
      new ReindexEventInfo("reindex-file-ready", TENANT_ID, rangeId, traceId, "payload.traceId"));
  }

  @Test
  void handleReindexFileReadyEvent_positive_prefersHeaderOverTraceId() {
    var rangeId = UUID.randomUUID().toString();
    var reindexJobId = UUID.randomUUID().toString();
    var indexEvent = new ReindexFileReadyEvent(TENANT_ID, ReindexRecordType.INSTANCE, rangeId,
      UUID.randomUUID().toString(), "s3-bucket", "s3/path/object", "2026-01-01T00:00:00Z");

    sendMessageWithJobId(rangeId, indexEvent, REINDEX_FILE_READY_TOPIC, reindexJobId);

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
    assertThat(capturedEventInfo(rangeId)).isEqualTo(
      new ReindexEventInfo("reindex-file-ready", TENANT_ID, rangeId, reindexJobId, "header"));
  }

  @Test
  void handleReindexRangeEvents_positive_passesJobIdFromPayloadToFilter() {
    var indexEvent = new ReindexRangeIndexEvent();
    indexEvent.setTenant(TENANT_ID);
    indexEvent.setId(UUID.randomUUID());
    indexEvent.setReindexJobId(UUID.randomUUID().toString());

    sendMessage(indexEvent, reindexRangeIndexTopic(TENANT_ID), kafkaProducer);

    await().atMost(ONE_MINUTE).pollInterval(ONE_HUNDRED_MILLISECONDS).untilAsserted(() ->
      verify(reindexService).process(indexEvent));
    assertThat(capturedEventInfo(indexEvent.getId().toString())).isEqualTo(
      new ReindexEventInfo("reindex-range-index", TENANT_ID, indexEvent.getId().toString(),
        indexEvent.getReindexJobId(), "payload.reindexJobId"));
  }

  private ReindexEventInfo capturedEventInfo(String rangeId) {
    var captor = ArgumentCaptor.forClass(ReindexEventInfo.class);
    verify(jobEventFilter, atLeastOnce()).shouldProcess(captor.capture());
    return captor.getAllValues().stream()
      .filter(info -> rangeId.equals(info.rangeId()))
      .findFirst()
      .orElse(null);
  }

  private void sendMessageWithJobId(String key, Object value, String topic, String reindexJobId) {
    var producerRecord = new ProducerRecord<>(topic, key, asJsonString(value));
    producerRecord.headers().add(REINDEX_JOB_ID_HEADER, reindexJobId.getBytes(StandardCharsets.UTF_8));
    kafkaProducer.send(producerRecord);
  }

  private Map<String, Object> reindexRecord() {
    return Map.of("id", UUID.randomUUID().toString());
  }

  @TestConfiguration
  @EnableResilientMethods(proxyTargetClass = true)
  @Import({ReindexKafkaConfiguration.class, KafkaAutoConfiguration.class})
  static class KafkaListenerTestConfiguration {

    @Bean
    public FolioExecutionContext folioExecutionContext() {
      return new DefaultFolioExecutionContext(null, Map.of(TENANT, List.of(TENANT_ID)));
    }
  }
}
