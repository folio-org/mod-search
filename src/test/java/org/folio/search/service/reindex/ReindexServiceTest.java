package org.folio.search.service.reindex;

import static java.util.Collections.emptyList;
import static org.folio.search.exception.RequestValidationException.REQUEST_NOT_ALLOWED_FOR_CONSORTIUM_MEMBER_MSG;
import static org.folio.search.exception.RequestValidationException.REQUEST_NOT_ALLOWED_WITH_TARGET_TENANT_MSG;
import static org.folio.search.model.types.ReindexEntityType.HOLDINGS;
import static org.folio.search.model.types.ReindexEntityType.INSTANCE;
import static org.folio.search.model.types.ReindexEntityType.ITEM;
import static org.folio.support.TestConstants.TENANT_ID;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import lombok.SneakyThrows;
import org.apache.commons.lang3.ThreadUtils;
import org.folio.search.converter.ReindexEntityTypeMapper;
import org.folio.search.domain.dto.IndexSettings;
import org.folio.search.domain.dto.ReindexUploadDto;
import org.folio.search.exception.FolioIntegrationException;
import org.folio.search.exception.ReindexException;
import org.folio.search.exception.RequestValidationException;
import org.folio.search.integration.folio.InventoryService;
import org.folio.search.model.reindex.MergeRangeEntity;
import org.folio.search.model.types.ReindexEntityType;
import org.folio.search.model.types.ReindexStatus;
import org.folio.search.service.consortium.ConsortiumTenantService;
import org.folio.spring.service.SystemUserScopedExecutionService;
import org.folio.spring.testing.type.UnitTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;

@UnitTest
@ExtendWith(MockitoExtension.class)
class ReindexServiceTest {

  private static final UUID REINDEX_JOB_ID = UUID.randomUUID();

  @Mock
  private ConsortiumTenantService consortiumService;
  @Mock
  private SystemUserScopedExecutionService executionService;
  @Mock
  private ReindexMergeRangeIndexService mergeRangeService;
  @Mock
  private ReindexUploadRangeIndexService uploadRangeService;
  @Mock
  private ReindexStatusService statusService;
  @Mock
  private InventoryService inventoryService;
  @Mock
  private ExecutorService reindexExecutor;
  @Mock
  private ReindexEntityTypeMapper entityTypeMapper;
  @Mock
  private ReindexCommonService reindexCommonService;
  @Mock
  private ReindexJobService reindexJobService;
  @InjectMocks
  private ReindexService reindexService;

  @BeforeEach
  void setUpReindexJob() {
    lenient().when(reindexJobService.startNewJob()).thenReturn(REINDEX_JOB_ID);
    lenient().when(reindexJobService.getOrStartJob()).thenReturn(REINDEX_JOB_ID);
  }

  @Test
  void submitFullReindex_negative_shouldFailForEcsMemberTenant() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of("central"));

    assertThrows(RequestValidationException.class, () -> reindexService.submitFullReindex(TENANT_ID, null),
      REQUEST_NOT_ALLOWED_FOR_CONSORTIUM_MEMBER_MSG);
  }

  @Test
  void submitFullReindex_positive() throws InterruptedException {
    var tenant = "central";
    var member = "member";
    var rangeEntity = buildMergeRangeEntity(UUID.randomUUID(), tenant);

    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.of(tenant));
    when(mergeRangeService.createMergeRanges(tenant, REINDEX_JOB_ID)).thenReturn(List.of(rangeEntity));
    when(executionService.executeSystemUserScoped(anyString(), any())).thenReturn(List.of());
    when(consortiumService.getConsortiumTenants(tenant)).thenReturn(List.of(member));
    when(mergeRangeService.fetchMergeRanges(any(ReindexEntityType.class))).thenReturn(List.of(rangeEntity));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());
    final var expectedCallsCount = ReindexEntityType.supportMergeTypes().size();
    final var indexSettings = new IndexSettings().refreshInterval(1).numberOfShards(2).numberOfReplicas(3);

    reindexService.submitFullReindex(tenant, indexSettings);
    ThreadUtils.sleep(Duration.ofSeconds(1));

    verify(reindexCommonService).deleteAllRecords(null);
    verify(statusService).recreateMergeStatusRecords(null);
    verify(reindexCommonService, times(ReindexEntityType.supportUploadTypes().size()))
      .recreateIndex(any(), eq(tenant), eq(indexSettings));
    verify(mergeRangeService).saveMergeRanges(anyList());
    verify(statusService, times(expectedCallsCount))
      .updateReindexMergeStarted(any(ReindexEntityType.class), eq(1));
    verify(mergeRangeService, times(expectedCallsCount)).fetchMergeRanges(any(ReindexEntityType.class));
    verify(mergeRangeService).truncateMergeRanges();
    verifyNoMoreInteractions(mergeRangeService);
  }

  @Test
  void submitFullReindex_negative_abortMergeAndSetFailedStatusWhenPublishingRangesFailed() throws InterruptedException {
    var tenant = "central";
    var member = "member";
    var rangeEntity = buildMergeRangeEntity(UUID.randomUUID(), tenant);
    final int entityTypeCount = ReindexEntityType.supportMergeTypes().size();

    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.of(tenant));
    when(consortiumService.getConsortiumTenants(tenant)).thenReturn(List.of(member));
    when(mergeRangeService.createMergeRanges(eq(tenant), any())).thenReturn(List.of(rangeEntity));
    when(executionService.executeSystemUserScoped(anyString(), any()))
      .thenReturn(List.of())                       // createMergeRanges for member tenant
      .thenThrow(FolioIntegrationException.class); // publishing phase — all entity types fail
    when(mergeRangeService.fetchMergeRanges(any(ReindexEntityType.class))).thenReturn(List.of(rangeEntity));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitFullReindex(tenant, null);
    ThreadUtils.sleep(Duration.ofSeconds(1));

    verify(mergeRangeService).saveMergeRanges(anyList());
    verify(mergeRangeService, times(entityTypeCount)).fetchMergeRanges(any(ReindexEntityType.class));
    verify(statusService, times(entityTypeCount)).updateReindexMergeStarted(any(ReindexEntityType.class), eq(1));
    verify(statusService).updateReindexMergeFailed();
  }

  @Test
  void submitUploadReindex_negative_notAllowedToRunUploadForEcsMemberTenant() {
    // given
    var member = "member";
    var central = "central";
    when(consortiumService.getCentralTenant(member)).thenReturn(Optional.of(central));
    List<ReindexEntityType> entityTypes = List.of();

    // act & assert
    assertThrows(RequestValidationException.class,
      () -> reindexService.submitUploadReindex(member, entityTypes), REQUEST_NOT_ALLOWED_FOR_CONSORTIUM_MEMBER_MSG);
  }

  @Test
  void submitUploadReindex_negative_notAllowedToRunUploadWhenMergeNotComplete() {
    // given
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(statusService.getStatusesByType())
      .thenReturn(Map.of(HOLDINGS, ReindexStatus.MERGE_IN_PROGRESS));
    var entityTypes = List.of(ReindexEntityType.INSTANCE);

    // act & assert
    assertThrows(RequestValidationException.class,
      () -> reindexService.submitUploadReindex(TENANT_ID, entityTypes),
      "Full Reindex Merge is either in progress or failed " + HOLDINGS.getType());
  }

  @Test
  void submitUploadReindex_negative_notAllowedToRunUploadWhenUploadInProgress() {
    // given
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(statusService.getStatusesByType())
      .thenReturn(Map.of(
        INSTANCE, ReindexStatus.MERGE_COMPLETED,
        ITEM, ReindexStatus.MERGE_IN_PROGRESS,
        HOLDINGS, ReindexStatus.MERGE_FAILED));
    var entityTypes = List.of(ReindexEntityType.INSTANCE);

    // act & assert
    assertThrows(RequestValidationException.class,
      () -> reindexService.submitUploadReindex(TENANT_ID, entityTypes),
      "Reindex Merge is not complete for entity " + HOLDINGS.getType());
  }

  @Test
  void submitUploadReindex_positive() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitUploadReindex(TENANT_ID, List.of(ReindexEntityType.INSTANCE));

    verify(statusService).getTargetTenantId();
    verify(statusService).upsertUploadStatusRecord(eq(INSTANCE), any());
    verify(reindexCommonService).enableAutoVacuumEntityTables();
    verify(uploadRangeService).prepareAndSendIndexRanges(INSTANCE, REINDEX_JOB_ID);
    verify(reindexCommonService, never()).recreateIndex(any(), any(), any());
  }

  @Test
  void submitUploadReindex_positive_recreateIndex() {
    var uploadDto = new ReindexUploadDto().entityTypes(List.of(ReindexUploadDto.EntityTypesEnum.INSTANCE));
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(entityTypeMapper.convert(uploadDto.getEntityTypes())).thenReturn(List.of(INSTANCE));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitUploadReindex(TENANT_ID, uploadDto);

    verify(statusService).getTargetTenantId();
    verify(statusService).upsertUploadStatusRecord(eq(INSTANCE), any());
    verify(reindexCommonService).recreateIndex(eq(INSTANCE), eq(TENANT_ID), any());
    verify(reindexCommonService).enableAutoVacuumEntityTables();
    verify(uploadRangeService).prepareAndSendIndexRanges(INSTANCE, REINDEX_JOB_ID);
  }

  @Test
  void submitUploadReindex_positive_filtersOutNonUploadEntityTypes() {
    // mapper returns HOLDINGS which has supportsUpload=false, so it should be filtered out
    var uploadDto = new ReindexUploadDto()
      .entityTypes(List.of(ReindexUploadDto.EntityTypesEnum.INSTANCE, ReindexUploadDto.EntityTypesEnum.SUBJECT));
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(entityTypeMapper.convert(uploadDto.getEntityTypes())).thenReturn(List.of(INSTANCE, HOLDINGS));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitUploadReindex(TENANT_ID, uploadDto);

    verify(uploadRangeService).prepareAndSendIndexRanges(INSTANCE, REINDEX_JOB_ID);
    verify(uploadRangeService, never()).prepareAndSendIndexRanges(eq(HOLDINGS), any());
  }

  @Test
  void submitUploadReindex_negative_failedToPrepareUploadRangesAndSendThem() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    doThrow(RuntimeException.class).when(uploadRangeService).prepareAndSendIndexRanges(INSTANCE, REINDEX_JOB_ID);

    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitUploadReindex(TENANT_ID, List.of(ReindexEntityType.INSTANCE));

    verify(statusService).updateReindexUploadFailed(INSTANCE);
  }

  @Test
  void submitFailedMergeRangesReindex_negative_shouldFailForEcsMemberTenant() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of("central"));

    assertThrows(RequestValidationException.class, () -> reindexService.submitFailedMergeRangesReindex(TENANT_ID),
      REQUEST_NOT_ALLOWED_FOR_CONSORTIUM_MEMBER_MSG);
  }

  @Test
  @SneakyThrows
  void submitFailedMergeRangesReindex_negative_noFailedRanges() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(mergeRangeService.fetchFailedMergeRanges()).thenReturn(emptyList());

    reindexService.submitFailedMergeRangesReindex(TENANT_ID).get();

    verifyNoInteractions(statusService);
    verifyNoInteractions(inventoryService);
  }

  @Test
  @SneakyThrows
  void submitFailedMergeRangesReindex_positive() {
    var failedRanges = List.of(
      createMergeRangeEntity(ReindexEntityType.ITEM),
      createMergeRangeEntity(ReindexEntityType.HOLDINGS),
      createMergeRangeEntity(ReindexEntityType.HOLDINGS),
      createMergeRangeEntity(ReindexEntityType.INSTANCE),
      createMergeRangeEntity(ReindexEntityType.INSTANCE),
      createMergeRangeEntity(ReindexEntityType.INSTANCE));

    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(mergeRangeService.fetchFailedMergeRanges()).thenReturn(failedRanges);
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());
    doAnswer(invocation -> invocation.<Callable<?>>getArgument(1).call())
      .when(executionService).executeSystemUserScoped(any(), any());

    reindexService.submitFailedMergeRangesReindex(TENANT_ID).get();

    verify(statusService).updateReindexMergeInProgress(
      Set.of(ReindexEntityType.ITEM, ReindexEntityType.HOLDINGS, ReindexEntityType.INSTANCE));
    failedRanges.forEach(range ->
      verify(inventoryService).publishReindexRecordsRange(range));
  }

  @Test
  void submitFullReindex_negative_shouldThrowWhenReindexAlreadyInProgressWithUploadStatus() {
    var tenant = "central";
    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.of(tenant));
    when(statusService.getStatusesByType()).thenReturn(Map.of(INSTANCE, ReindexStatus.UPLOAD_IN_PROGRESS));

    assertThrows(RequestValidationException.class,
      () -> reindexService.submitFullReindex(tenant, null),
      "Reindex is already in progress for: instance");
  }

  @Test
  void submitFullReindex_negative_shouldThrowWhenReindexAlreadyInProgressWithMergeStatus() {
    var tenant = "central";
    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.of(tenant));
    when(statusService.getStatusesByType()).thenReturn(Map.of(HOLDINGS, ReindexStatus.MERGE_IN_PROGRESS));

    assertThrows(RequestValidationException.class,
      () -> reindexService.submitFullReindex(tenant, null),
      "Reindex is already in progress for: holdings");
  }

  @Test
  void submitFullReindex_negative_shouldThrowForNonConsortiumTenantWithTargetTenantId() {
    var tenant = "standalone";
    var targetTenant = "other";
    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.empty());

    assertThrows(RequestValidationException.class,
      () -> reindexService.submitFullReindex(tenant, null, targetTenant),
      REQUEST_NOT_ALLOWED_WITH_TARGET_TENANT_MSG);
  }

  @Test
  void submitFullReindex_negative_shouldThrowWhenTargetTenantIsNotConsortiumMember() {
    var tenant = "central";
    var targetTenant = "nonMember";
    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.of(tenant));
    when(consortiumService.getConsortiumTenants(tenant)).thenReturn(List.of("member1", "member2"));

    assertThrows(RequestValidationException.class,
      () -> reindexService.submitFullReindex(tenant, null, targetTenant),
      REQUEST_NOT_ALLOWED_WITH_TARGET_TENANT_MSG);
  }

  @Test
  void submitFullReindex_positive_withTargetTenantId() throws InterruptedException {
    var tenant = "central";
    var targetTenant = "member";
    var rangeEntity = buildMergeRangeEntity(UUID.randomUUID(), targetTenant);

    when(consortiumService.getCentralTenant(tenant)).thenReturn(Optional.of(tenant));
    when(consortiumService.getConsortiumTenants(tenant)).thenReturn(List.of(targetTenant));
    when(statusService.getStatusesByType()).thenReturn(Map.of());
    when(executionService.executeSystemUserScoped(eq(targetTenant), any())).thenReturn(List.of(rangeEntity));
    when(mergeRangeService.fetchMergeRanges(any(ReindexEntityType.class))).thenReturn(List.of(rangeEntity));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());
    final var expectedCallsCount = ReindexEntityType.supportMergeTypes().size();

    reindexService.submitFullReindex(tenant, null, targetTenant);
    ThreadUtils.sleep(Duration.ofSeconds(1));

    verify(reindexCommonService).deleteAllRecords(targetTenant);
    verify(statusService).recreateMergeStatusRecords(targetTenant);
    verify(reindexCommonService, times(ReindexEntityType.supportUploadTypes().size()))
      .ensureIndexExists(any(), eq(tenant), any());
    verify(reindexCommonService, never()).recreateIndex(any(), any(), any());
    verify(mergeRangeService).truncateMergeRanges();
    verify(mergeRangeService).saveMergeRanges(anyList());
    verify(statusService, times(expectedCallsCount))
      .updateReindexMergeStarted(any(ReindexEntityType.class), eq(1));
  }

  @Test
  void submitUploadReindex_negative_notAllowedToRunUploadWhenMergePhaseIsFailed() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(statusService.getStatusesByType())
      .thenReturn(Map.of(INSTANCE, ReindexStatus.MERGE_FAILED));
    var entityTypes = List.of(ReindexEntityType.INSTANCE);

    assertThrows(RequestValidationException.class,
      () -> reindexService.submitUploadReindex(TENANT_ID, entityTypes),
      "Merge phase is in progress or failed for: instance");
  }

  @Test
  void submitUploadReindex_negative_notAllowedToRunUploadWhenUploadAlreadyInProgress() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    when(statusService.getStatusesByType())
      .thenReturn(Map.of(INSTANCE, ReindexStatus.UPLOAD_IN_PROGRESS));
    var entityTypes = List.of(ReindexEntityType.INSTANCE);

    assertThrows(RequestValidationException.class,
      () -> reindexService.submitUploadReindex(TENANT_ID, entityTypes),
      "Reindex Upload in Progress");
  }

  @Test
  void submitUploadReindexWithTenantCleanup_positive_withTargetTenantId() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitUploadReindexWithTenantCleanup(TENANT_ID, List.of(INSTANCE), "member");

    verify(reindexCommonService).deleteInstanceDocumentsByTenantId("member");
    verify(statusService).upsertUploadStatusRecord(eq(INSTANCE), any());
    verify(uploadRangeService).prepareAndSendIndexRanges(INSTANCE, REINDEX_JOB_ID);
    verifyNoInteractions(mergeRangeService);
  }

  @Test
  void submitUploadReindexWithTenantCleanup_positive_withNullTargetTenantId() {
    when(consortiumService.getCentralTenant(TENANT_ID)).thenReturn(Optional.of(TENANT_ID));
    doAnswer(executeRunnable()).when(reindexExecutor).execute(any());

    reindexService.submitUploadReindexWithTenantCleanup(TENANT_ID, List.of(INSTANCE), null);

    verify(reindexCommonService, never()).deleteInstanceDocumentsByTenantId(any());
    verify(statusService).upsertUploadStatusRecord(eq(INSTANCE), any());
    verify(uploadRangeService).prepareAndSendIndexRanges(INSTANCE, REINDEX_JOB_ID);
    verify(reindexCommonService).enableAutoVacuumEntityTables();
  }

  @Test
  void submitUploadReindexWithTenantCleanup_negative_shouldThrowReindexExceptionWhenCleanupFails() {
    doThrow(new RuntimeException("ES error")).when(reindexCommonService)
      .deleteInstanceDocumentsByTenantId("member");

    var entityTypes = List.of(INSTANCE);

    assertThrows(ReindexException.class,
      () -> reindexService.submitUploadReindexWithTenantCleanup(TENANT_ID, entityTypes, "member"),
      "Failed to cleanup tenant documents before upload");
    verifyNoInteractions(mergeRangeService);
  }

  private MergeRangeEntity buildMergeRangeEntity(UUID id, String tenant) {
    var bound = UUID.randomUUID().toString();
    return new MergeRangeEntity(id, null, INSTANCE, tenant, bound, bound, Timestamp.from(Instant.now()), null, null);
  }

  private MergeRangeEntity createMergeRangeEntity(ReindexEntityType entityType) {
    var id = UUID.randomUUID();
    return new MergeRangeEntity(id, null, entityType, TENANT_ID, id.toString(), id.toString(),
      Timestamp.from(Instant.now()), null, null);
  }

  private Answer<?> executeRunnable() {
    return invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    };
  }
}
