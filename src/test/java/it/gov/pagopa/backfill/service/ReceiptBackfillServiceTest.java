package it.gov.pagopa.backfill.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.azure.core.http.rest.PagedIterable;
import com.azure.core.http.rest.PagedResponse;
import com.azure.data.tables.TableClient;
import com.azure.data.tables.models.ListEntitiesOptions;
import com.azure.data.tables.models.TableEntity;
import com.azure.data.tables.models.TableEntityUpdateMode;
import it.gov.pagopa.backfill.model.BackfillCheckpoint;
import it.gov.pagopa.backfill.model.BackfillMetricsReport;
import it.gov.pagopa.backfill.model.BackfillSizeStats;
import it.gov.pagopa.backfill.model.BackfillStatus;
import it.gov.pagopa.backfill.model.MigrationResult;
import it.gov.pagopa.backfill.model.MigrationSummary;
import it.gov.pagopa.payments.service.ReceiptBlobStore;
import it.gov.pagopa.payments.service.ReceiptPayloadReader;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobStorageException;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.fasterxml.jackson.databind.JsonNode;
import it.gov.pagopa.payments.config.LogCapture;


@ExtendWith(MockitoExtension.class)
class ReceiptBackfillServiceTest {

  private static final String ORGANIZATION_CF = "80007580279";
  private static final String IUV = "123456789";
  private static final String DOCUMENT = "<receipt>test</receipt>";

  @Mock private TableClient tableClient;
  @Mock private ReceiptBlobStore receiptBlobStore;
  @Mock private BackfillCheckpointStore checkpointStore;
  @Mock private BackfillAnomalyStore anomalyStore;
  @Mock private BlobBackfillMetricsStore metricsStore;
  private ReceiptBackfillService receiptBackfillService;

  @BeforeEach
  void setUp() {
    receiptBackfillService =
        new ReceiptBackfillService(
            tableClient,
            receiptBlobStore,
            checkpointStore,
            anomalyStore,
            metricsStore);
  }

  @Test
  void shouldMigrateLegacyReceipt() {

    byte[] document =
        DOCUMENT.getBytes(StandardCharsets.UTF_8);

    String expectedHash =
        ReceiptPayloadReader.sha256Hex(document);

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("document", DOCUMENT)
            .addProperty("status", "PAID");

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(MigrationResult.MIGRATED, result);

    verify(receiptBlobStore)
        .upload(ORGANIZATION_CF, IUV, document, false);

    verify(receiptBlobStore, never())
        .download(anyString(), anyString());

    assertNull(entity.getProperty("document"));

    assertEquals(
        expectedHash,
        entity.getProperty("contentHash"));

    assertEquals(
        "PAID",
        entity.getProperty("status"));

    verify(tableClient)
        .updateEntityWithResponse(
            entity,
            TableEntityUpdateMode.REPLACE,
            true,
            null,
            null);
  }

  @Test
  void shouldSkipAlreadyMigratedReceipt() {

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("contentHash", "abc123")
            .addProperty("status", "PAID");

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(
        MigrationResult.ALREADY_MIGRATED,
        result);

    verifyNoInteractions(receiptBlobStore);
    verifyNoInteractions(tableClient);
  }

  @Test
  void shouldReturnInconsistentWhenDocumentAndHashAreMissing() {

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("status", "PAID");

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(
        MigrationResult.INCONSISTENT,
        result);

    verifyNoInteractions(receiptBlobStore);
    verifyNoInteractions(tableClient);
  }

  @Test
  void shouldVerifyExistingBlobAndMigrate() {

    byte[] document =
        DOCUMENT.getBytes(StandardCharsets.UTF_8);

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("document", DOCUMENT);

    mockBlobAlreadyExists(ORGANIZATION_CF, IUV);

    when(receiptBlobStore.download(ORGANIZATION_CF, IUV))
        .thenReturn(document);

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(MigrationResult.MIGRATED, result);

    verify(receiptBlobStore)
        .upload(ORGANIZATION_CF, IUV, document, false);

    verify(receiptBlobStore)
        .download(ORGANIZATION_CF, IUV);

    assertNull(entity.getProperty("document"));

    assertEquals(
        ReceiptPayloadReader.sha256Hex(document),
        entity.getProperty("contentHash"));

    verify(tableClient)
        .updateEntityWithResponse(
            entity,
            TableEntityUpdateMode.REPLACE,
            true,
            null,
            null);
  }

  @Test
  void shouldReturnHashMismatchWhenDownloadedContentDiffers() {

    byte[] document =
        DOCUMENT.getBytes(StandardCharsets.UTF_8);

    byte[] differentDocument =
        "<receipt>different</receipt>"
            .getBytes(StandardCharsets.UTF_8);

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("document", DOCUMENT);

    mockBlobAlreadyExists(ORGANIZATION_CF, IUV);

    when(receiptBlobStore.download(ORGANIZATION_CF, IUV))
        .thenReturn(differentDocument);

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(
        MigrationResult.HASH_MISMATCH,
        result);

    verify(receiptBlobStore)
        .upload(
            ORGANIZATION_CF,
            IUV,
            document,
            false);

    verify(tableClient, never())
        .updateEntityWithResponse(
            any(),
            any(),
            any(Boolean.class),
            isNull(),
            isNull());

    assertNotNull(
        entity.getProperty("document"));

    assertNull(
        entity.getProperty("contentHash"));
  }

  @Test
  void shouldReturnRetryableErrorWhenBlobUploadFails() {

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("document", DOCUMENT);

    doThrow(new RuntimeException("Blob upload error"))
        .when(receiptBlobStore)
        .upload(any(), any(), any(), eq(false));

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(
        MigrationResult.RETRYABLE_ERROR,
        result);

    verify(receiptBlobStore, never())
        .download(any(), any());

    verify(tableClient, never())
        .updateEntityWithResponse(
            any(),
            any(),
            any(Boolean.class),
            isNull(),
            isNull());
  }

  @Test
  void shouldReturnRetryableErrorWhenTableUpdateFails() {

    byte[] document =
        DOCUMENT.getBytes(StandardCharsets.UTF_8);

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("document", DOCUMENT);

    doThrow(new RuntimeException("Table update error"))
        .when(tableClient)
        .updateEntityWithResponse(
            any(TableEntity.class),
            eq(TableEntityUpdateMode.REPLACE),
            eq(true),
            isNull(),
            isNull());

    MigrationResult result =
        receiptBackfillService.migrateOne(entity);

    assertEquals(
        MigrationResult.RETRYABLE_ERROR,
        result);

    verify(receiptBlobStore)
        .upload(
            ORGANIZATION_CF,
            IUV,
            document,
            false);

    verify(receiptBlobStore, never())
        .download(anyString(), anyString());
  }

  @Test
  void shouldMigrateAllReceiptsWithoutOrganizationFilter() {

    String organizationCf1 = "80007580279";
    String organizationCf2 = "99999999999";

    TableEntity entity1 =
        new TableEntity(organizationCf1, "IUV001")
            .addProperty(
                "document",
                "<receipt>1</receipt>");

    TableEntity entity2 =
        new TableEntity(organizationCf2, "IUV002")
            .addProperty(
                "document",
                "<receipt>2</receipt>");

    byte[] document1 =
        "<receipt>1</receipt>"
            .getBytes(StandardCharsets.UTF_8);

    byte[] document2 =
        "<receipt>2</receipt>"
            .getBytes(StandardCharsets.UTF_8);

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of(entity1, entity2));

    when(page.getContinuationToken())
        .thenReturn(null);

    MigrationSummary summary =
        receiptBackfillService.migrateAll(false);

    assertEquals(2, summary.getScanned());
    assertEquals(2, summary.getMigrated());
    assertEquals(0, summary.getAlreadyMigrated());
    assertEquals(0, summary.getInconsistent());
    assertEquals(0, summary.getHashMismatch());
    assertEquals(0, summary.getFailed());

    verify(receiptBlobStore)
        .upload(
            organizationCf1,
            "IUV001",
            document1,
            false);

    verify(receiptBlobStore)
        .upload(
            organizationCf2,
            "IUV002",
            document2,
            false);

    verify(tableClient, times(2))
        .updateEntityWithResponse(
            any(TableEntity.class),
            eq(TableEntityUpdateMode.REPLACE),
            eq(true),
            isNull(),
            isNull());

    ArgumentCaptor<BackfillCheckpoint> checkpointCaptor =
        ArgumentCaptor.forClass(
            BackfillCheckpoint.class);

    verify(checkpointStore)
        .save(
            checkpointCaptor.capture(),
            eq(false));

    BackfillCheckpoint checkpoint =
        checkpointCaptor.getValue();

    assertNull(
        checkpoint.getContinuationToken());

    assertEquals(
        BackfillStatus.COMPLETED,
        checkpoint.getStatus());

    assertEquals(
        2,
        checkpoint.getScanned());

    assertEquals(
        2,
        checkpoint.getMigrated());

    verify(receiptBlobStore, never())
        .download(anyString(), anyString());

  }

  @Test
  void shouldAnalyzeReceiptsWithoutWritingWhenDryRun() {

    TableEntity legacyEntity =
        new TableEntity("CF001", "IUV001")
            .addProperty(
                "document",
                "<receipt>1</receipt>");

    TableEntity migratedEntity =
        new TableEntity("CF002", "IUV002")
            .addProperty(
                "contentHash",
                "abc123");

    TableEntity inconsistentEntity =
        new TableEntity("CF003", "IUV003");

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(true))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(
            List.of(
                legacyEntity,
                migratedEntity,
                inconsistentEntity));

    when(page.getContinuationToken())
        .thenReturn(null);

    MigrationSummary summary =
        receiptBackfillService.migrateAll(true);

    assertEquals(3, summary.getScanned());
    assertEquals(1, summary.getMigrated());
    assertEquals(1, summary.getAlreadyMigrated());
    assertEquals(1, summary.getInconsistent());
    assertEquals(0, summary.getHashMismatch());
    assertEquals(0, summary.getFailed());

    verifyNoInteractions(receiptBlobStore);

    verify(tableClient, never())
        .updateEntityWithResponse(
            any(),
            any(),
            any(Boolean.class),
            isNull(),
            isNull());

    verify(checkpointStore)
        .save(
            any(BackfillCheckpoint.class),
            eq(true));
  }

  @Test
  void shouldMigrateReceiptsAcrossMultiplePages() {

    TableEntity entity1 =
        new TableEntity("CF001", "IUV001")
            .addProperty(
                "document",
                "<receipt>1</receipt>");

    TableEntity entity2 =
        new TableEntity("CF002", "IUV002")
            .addProperty(
                "document",
                "<receipt>2</receipt>");

    byte[] document1 =
        "<receipt>1</receipt>"
            .getBytes(StandardCharsets.UTF_8);

    byte[] document2 =
        "<receipt>2</receipt>"
            .getBytes(StandardCharsets.UTF_8);

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page1 =
        mock(PagedResponse.class);

    PagedResponse<TableEntity> page2 =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page1, page2));

    when(page1.getValue())
        .thenReturn(List.of(entity1));

    when(page1.getContinuationToken())
        .thenReturn("token-page-2");

    when(page2.getValue())
        .thenReturn(List.of(entity2));

    when(page2.getContinuationToken())
        .thenReturn(null);

    MigrationSummary summary =
        receiptBackfillService.migrateAll(false);

    assertEquals(2, summary.getScanned());
    assertEquals(2, summary.getMigrated());
    assertEquals(0, summary.getFailed());

    verify(receiptBlobStore)
        .upload(
            "CF001",
            "IUV001",
            document1,
            false);

    verify(receiptBlobStore)
        .upload(
            "CF002",
            "IUV002",
            document2,
            false);

    verify(checkpointStore, times(2))
        .save(
            any(BackfillCheckpoint.class),
            eq(false));

    ArgumentCaptor<BackfillCheckpoint> captor =
        ArgumentCaptor.forClass(
            BackfillCheckpoint.class);

    verify(checkpointStore, times(2))
        .save(
            captor.capture(),
            eq(false));

    List<BackfillCheckpoint> checkpoints =
        captor.getAllValues();

    assertEquals(
        "token-page-2",
        checkpoints.get(0).getContinuationToken());

    assertEquals(
        BackfillStatus.IN_PROGRESS,
        checkpoints.get(0).getStatus());

    assertNull(
        checkpoints.get(1).getContinuationToken());

    assertEquals(
        BackfillStatus.COMPLETED,
        checkpoints.get(1).getStatus());

    verify(receiptBlobStore, never())
        .download(anyString(), anyString());
  }

  @Test
  void shouldResumeFromCheckpoint() {

    BackfillCheckpoint checkpoint =
        BackfillCheckpoint.builder()
            .continuationToken("token-page-2")
            .scanned(100)
            .migrated(90)
            .alreadyMigrated(5)
            .inconsistent(2)
            .hashMismatch(1)
            .failed(2)
            .status(BackfillStatus.IN_PROGRESS)
            .updatedAt(OffsetDateTime.now(ZoneOffset.UTC))
            .build();

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.of(checkpoint));

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage("token-page-2"))
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of());

    when(page.getContinuationToken())
        .thenReturn(null);

    MigrationSummary summary =
        receiptBackfillService.migrateAll(false);

    verify(pagedIterable)
        .iterableByPage("token-page-2");

    assertEquals(100, summary.getScanned());
    assertEquals(90, summary.getMigrated());

    verify(checkpointStore)
        .save(
            any(BackfillCheckpoint.class),
            eq(false));
  }

  @Test
  void shouldNotRunAgainWhenCheckpointIsCompleted() {

    BackfillCheckpoint checkpoint =
        BackfillCheckpoint.builder()
            .continuationToken(null)
            .scanned(1000)
            .migrated(900)
            .alreadyMigrated(50)
            .inconsistent(20)
            .hashMismatch(10)
            .failed(20)
            .status(BackfillStatus.COMPLETED)
            .updatedAt(OffsetDateTime.now(ZoneOffset.UTC))
            .build();

    when(checkpointStore.load(false))
        .thenReturn(Optional.of(checkpoint));

    MigrationSummary summary =
        receiptBackfillService.migrateAll(false);

    assertEquals(1000, summary.getScanned());
    assertEquals(900, summary.getMigrated());

    verifyNoInteractions(tableClient);
    verifyNoInteractions(receiptBlobStore);

    verify(checkpointStore, never())
        .save(
            any(BackfillCheckpoint.class),
            anyBoolean());
  }

  @Test
  void shouldNotAdvanceCheckpointWhenRetryableErrorOccurs() {

    TableEntity entity =
        new TableEntity("CF001", "IUV001")
            .addProperty(
                "document",
                "<receipt>1</receipt>");

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of(entity));

    doThrow(new RuntimeException("Blob error"))
        .when(receiptBlobStore)
        .upload(any(), any(), any(), eq(false));

    assertThrows(
        IllegalStateException.class,
        () -> receiptBackfillService.migrateAll(false));

    verify(checkpointStore, never())
        .save(
            any(BackfillCheckpoint.class),
            eq(false));

    // THEN - Verify execution metrics
    ArgumentCaptor<BackfillMetricsReport> metricsCaptor =
        ArgumentCaptor.forClass(BackfillMetricsReport.class);

    verify(metricsStore, times(1))
        .save(anyString(), eq(false), metricsCaptor.capture());

    BackfillMetricsReport report = metricsCaptor.getValue();

    assertNotNull(report.getExecutionId());
    assertEquals("FAILED", report.getStatus());
    assertFalse(report.isDryRun());

    assertEquals(0, report.getScanned());
    assertEquals(0, report.getMigrated());
    assertEquals(0, report.getAlreadyMigrated());
    assertEquals(0, report.getInconsistent());
    assertEquals(0, report.getHashMismatch());
    assertEquals(0, report.getFailed());

    assertEquals(1, report.getExecutionScanned());
    assertEquals(0, report.getExecutionMigrated());
    assertEquals(0, report.getExecutionAlreadyMigrated());
    assertEquals(0, report.getExecutionInconsistent());
    assertEquals(0, report.getExecutionHashMismatch());
    assertEquals(1, report.getExecutionFailed());
  }

  @Test
  void shouldNotAdvanceCheckpointWhenHashMismatchOccurs() {

    String document = "<receipt>1</receipt>";

    TableEntity entity =
        new TableEntity("CF001", "IUV001")
            .addProperty(
                "document",
                document);

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of(entity));

    mockBlobAlreadyExists("CF001", "IUV001");

    when(receiptBlobStore.download(
        "CF001",
        "IUV001"))
        .thenReturn(
            "<receipt>different</receipt>"
                .getBytes(StandardCharsets.UTF_8));

    assertThrows(
        IllegalStateException.class,
        () -> receiptBackfillService.migrateAll(false));

    verify(checkpointStore, never())
        .save(
            any(BackfillCheckpoint.class),
            eq(false));
  }
  @Test
  void shouldContinueBackfillWhenInconsistentReceiptIsPersisted() {

    TableEntity entity = new TableEntity(
        "80007580279",
        "123456789");

    // Nessun document e nessun contentHash.

    PagedResponse<TableEntity> page = mock(PagedResponse.class);

    when(page.getValue())
        .thenReturn(List.of(entity));

    when(page.getContinuationToken())
        .thenReturn(null);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    PagedIterable<TableEntity> iterable =
        mock(PagedIterable.class);

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(iterable);

    when(iterable.iterableByPage())
        .thenReturn(List.of(page));

    MigrationSummary summary =
        receiptBackfillService.migrateAll(false);

    verify(anomalyStore).saveInconsistent(
        "80007580279",
        "123456789",
        false);

    assertEquals(1, summary.getScanned());
    assertEquals(1, summary.getInconsistent());

    ArgumentCaptor<BackfillCheckpoint> checkpointCaptor =
        ArgumentCaptor.forClass(BackfillCheckpoint.class);

    verify(checkpointStore).save(
        checkpointCaptor.capture(),
        eq(false));

    assertEquals(
        BackfillStatus.COMPLETED,
        checkpointCaptor.getValue().getStatus());
  }

  @Test
  void shouldNotAdvanceCheckpointWhenAnomalyPersistenceFails() {

    TableEntity entity = new TableEntity(
        "80007580279",
        "123456789");

    PagedResponse<TableEntity> page = mock(PagedResponse.class);

    when(page.getValue())
        .thenReturn(List.of(entity));

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    PagedIterable<TableEntity> iterable =
        mock(PagedIterable.class);

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(iterable);

    when(iterable.iterableByPage())
        .thenReturn(List.of(page));

    doThrow(new IllegalStateException("Blob unavailable"))
        .when(anomalyStore)
        .saveInconsistent(
            "80007580279",
            "123456789",
            false);

    assertThrows(
        IllegalStateException.class,
        () -> receiptBackfillService.migrateAll(false));

    verify(checkpointStore, never()).save(
        any(BackfillCheckpoint.class),
        anyBoolean());
  }

  @Test
  void shouldProcessMixedPageAndSaveCheckpointOnce() {

    // GIVEN
    String cf = "80007580279";

    // Receipt to migrate
    TableEntity toMigrate = new TableEntity(cf, "IUV001");
    toMigrate.addProperty("document", "<receipt>test</receipt>");

    // Already migrated receipt
    TableEntity alreadyMigrated = new TableEntity(cf, "IUV002");
    alreadyMigrated.addProperty("contentHash", "existing-hash");

    // Inconsistent receipt
    TableEntity inconsistent = new TableEntity(cf, "IUV003");

    PagedResponse<TableEntity> page = mock(PagedResponse.class);

    when(page.getValue()).thenReturn(
        List.of(toMigrate, alreadyMigrated, inconsistent));

    when(page.getContinuationToken()).thenReturn(null);

    when(checkpointStore.load(true))
        .thenReturn(Optional.empty());

    PagedIterable<TableEntity> iterable = mock(PagedIterable.class);

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(iterable);

    when(iterable.iterableByPage())
        .thenReturn(List.of(page));

    // WHEN
    MigrationSummary summary =
        receiptBackfillService.migrateAll(true);

    // THEN - Summary
    assertEquals(3, summary.getScanned());
    assertEquals(1, summary.getMigrated());
    assertEquals(1, summary.getAlreadyMigrated());
    assertEquals(1, summary.getInconsistent());
    assertEquals(0, summary.getHashMismatch());
    assertEquals(0, summary.getFailed());

    // THEN - Inconsistent receipt persisted
    verify(anomalyStore, times(1))
        .saveInconsistent(cf, "IUV003", true);

    // THEN - Checkpoint saved exactly once
    ArgumentCaptor<BackfillCheckpoint> checkpointCaptor =
        ArgumentCaptor.forClass(BackfillCheckpoint.class);

    verify(checkpointStore, times(1))
        .save(checkpointCaptor.capture(), eq(true));

    BackfillCheckpoint checkpoint = checkpointCaptor.getValue();

    assertMixedPageCheckpoint(checkpoint);


    assertEquals(3, checkpoint.getScanned());
    assertEquals(1, checkpoint.getMigrated());
    assertEquals(1, checkpoint.getAlreadyMigrated());
    assertEquals(1, checkpoint.getInconsistent());
    assertEquals(0, checkpoint.getHashMismatch());
    assertEquals(0, checkpoint.getFailed());

    assertEquals(BackfillStatus.COMPLETED, checkpoint.getStatus());
    assertNull(checkpoint.getContinuationToken());

    // THEN - No actual migration in dry-run
    verifyNoInteractions(receiptBlobStore);
    verify(tableClient, never()).updateEntityWithResponse(
        any(TableEntity.class),
        any(TableEntityUpdateMode.class),
        anyBoolean(),
        any(),
        any());
  }

  @Test
  void shouldMigrateMixedPageAndSaveCheckpointOnce() {

    // GIVEN
    String cf = "80007580279";

    String document = "<receipt>test</receipt>";
    byte[] documentBytes = document.getBytes(StandardCharsets.UTF_8);

    // 1. Receipt to migrate
    TableEntity toMigrate = new TableEntity(cf, "IUV001");
    toMigrate.addProperty("document", document);

    // 2. Already migrated receipt
    TableEntity alreadyMigrated = new TableEntity(cf, "IUV002");
    alreadyMigrated.addProperty("contentHash", "existing-hash");

    // 3. Inconsistent receipt
    TableEntity inconsistent = new TableEntity(cf, "IUV003");

    // Mock Cosmos Table page
    PagedResponse<TableEntity> page = mock(PagedResponse.class);

    when(page.getValue()).thenReturn(
        List.of(toMigrate, alreadyMigrated, inconsistent));

    when(page.getContinuationToken()).thenReturn(null);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    PagedIterable<TableEntity> iterable = mock(PagedIterable.class);

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(iterable);

    when(iterable.iterableByPage())
        .thenReturn(List.of(page));

    // WHEN
    MigrationSummary summary =
        receiptBackfillService.migrateAll(false);

    // THEN - Verify Blob upload
    verify(receiptBlobStore, times(1))
        .upload(
            eq(cf),
            eq("IUV001"),
            aryEq(documentBytes),
            eq(false));

    // THEN - Verify no Blob download after successful upload
    verify(receiptBlobStore, never())
        .download(cf, "IUV001");

    // THEN - Verify Table update
    ArgumentCaptor<TableEntity> entityCaptor =
        ArgumentCaptor.forClass(TableEntity.class);

    verify(tableClient, times(1))
        .updateEntityWithResponse(
            entityCaptor.capture(),
            eq(TableEntityUpdateMode.REPLACE),
            eq(true),
            isNull(),
            isNull());

    TableEntity updatedEntity = entityCaptor.getValue();

    assertEquals(cf, updatedEntity.getPartitionKey());
    assertEquals("IUV001", updatedEntity.getRowKey());

    // Document removed after migration
    assertNull(updatedEntity.getProperty("document"));

    // SHA-256 persisted in Table
    String expectedHash =
        ReceiptPayloadReader.sha256Hex(documentBytes);

    assertEquals(
        expectedHash,
        updatedEntity.getProperty("contentHash"));

    // THEN - Verify inconsistent receipt persisted
    verify(anomalyStore, times(1))
        .saveInconsistent(cf, "IUV003", false);

    // THEN - Verify summary
    assertMixedPageSummary(summary);

    // THEN - Verify checkpoint saved exactly once
    ArgumentCaptor<BackfillCheckpoint> checkpointCaptor =
        ArgumentCaptor.forClass(BackfillCheckpoint.class);

    verify(checkpointStore, times(1))
        .save(checkpointCaptor.capture(), eq(false));

    BackfillCheckpoint checkpoint = checkpointCaptor.getValue();

    assertMixedPageCheckpoint(checkpoint);

    // No upload for already migrated or inconsistent receipts
    verify(receiptBlobStore, times(1))
        .upload(anyString(), anyString(), any(byte[].class), eq(false));

    verify(receiptBlobStore, never())
        .download(anyString(), anyString());

    // THEN - Verify execution metrics
    ArgumentCaptor<BackfillMetricsReport> metricsCaptor =
        ArgumentCaptor.forClass(BackfillMetricsReport.class);

    verify(metricsStore, times(1))
        .save(anyString(), eq(false), metricsCaptor.capture());

    BackfillMetricsReport report = metricsCaptor.getValue();

    assertMixedPageMetrics(report);
  }

  private void assertMixedPageSummary(MigrationSummary summary) {
    assertEquals(3, summary.getScanned());
    assertEquals(1, summary.getMigrated());
    assertEquals(1, summary.getAlreadyMigrated());
    assertEquals(1, summary.getInconsistent());
    assertEquals(0, summary.getHashMismatch());
    assertEquals(0, summary.getFailed());
  }

  private void assertMixedPageCheckpoint(BackfillCheckpoint checkpoint) {
    assertEquals(3, checkpoint.getScanned());
    assertEquals(1, checkpoint.getMigrated());
    assertEquals(1, checkpoint.getAlreadyMigrated());
    assertEquals(1, checkpoint.getInconsistent());
    assertEquals(0, checkpoint.getHashMismatch());
    assertEquals(0, checkpoint.getFailed());

    assertEquals(BackfillStatus.COMPLETED, checkpoint.getStatus());
    assertNull(checkpoint.getContinuationToken());
  }

  private void assertMixedPageMetrics(BackfillMetricsReport report) {
    assertNotNull(report.getExecutionId());
    assertEquals("COMPLETED", report.getStatus());
    assertFalse(report.isDryRun());

    // Cumulative counters
    assertEquals(3, report.getScanned());
    assertEquals(1, report.getMigrated());
    assertEquals(1, report.getAlreadyMigrated());
    assertEquals(1, report.getInconsistent());
    assertEquals(0, report.getHashMismatch());
    assertEquals(0, report.getFailed());

    // Execution counters
    assertEquals(3, report.getExecutionScanned());
    assertEquals(1, report.getExecutionMigrated());
    assertEquals(1, report.getExecutionAlreadyMigrated());
    assertEquals(1, report.getExecutionInconsistent());
    assertEquals(0, report.getExecutionHashMismatch());
    assertEquals(0, report.getExecutionFailed());
  }

  @Test
  void shouldNotAdvanceCumulativeMetricsWhenCheckpointSaveFails() {

    TableEntity entity =
        new TableEntity("CF001", "IUV001")
            .addProperty("document", DOCUMENT);

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of(entity));

    when(page.getContinuationToken())
        .thenReturn(null);

    doThrow(new IllegalStateException("Checkpoint save failed"))
        .when(checkpointStore)
        .save(any(BackfillCheckpoint.class), eq(false));

    // WHEN
    assertThrows(
        IllegalStateException.class,
        () -> receiptBackfillService.migrateAll(false));

    // THEN - Receipt successfully migrated
    verify(receiptBlobStore)
        .upload(
            eq("CF001"),
            eq("IUV001"),
            any(byte[].class),
            eq(false));

    verify(tableClient)
        .updateEntityWithResponse(
            any(TableEntity.class),
            eq(TableEntityUpdateMode.REPLACE),
            eq(true),
            isNull(),
            isNull());

    // THEN - Checkpoint save attempted
    verify(checkpointStore, times(1))
        .save(any(BackfillCheckpoint.class), eq(false));

    // THEN - Verify metrics
    ArgumentCaptor<BackfillMetricsReport> metricsCaptor =
        ArgumentCaptor.forClass(BackfillMetricsReport.class);

    verify(metricsStore, times(1))
        .save(anyString(), eq(false), metricsCaptor.capture());

    BackfillMetricsReport report = metricsCaptor.getValue();

    assertNotNull(report.getExecutionId());
    assertEquals("FAILED", report.getStatus());
    assertFalse(report.isDryRun());

    assertEquals(0, report.getScanned());
    assertEquals(0, report.getMigrated());
    assertEquals(0, report.getAlreadyMigrated());
    assertEquals(0, report.getInconsistent());
    assertEquals(0, report.getHashMismatch());
    assertEquals(0, report.getFailed());

    assertEquals(1, report.getExecutionScanned());
    assertEquals(1, report.getExecutionMigrated());
    assertEquals(0, report.getExecutionAlreadyMigrated());
    assertEquals(0, report.getExecutionInconsistent());
    assertEquals(0, report.getExecutionHashMismatch());
    assertEquals(0, report.getExecutionFailed());
  }

  @Test
  void shouldEmitStructuredBackfillMetricsAsJson() {

    // GIVEN
    TableEntity entity =
        new TableEntity("CF001", "IUV001")
            .addProperty("document", DOCUMENT);

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(false))
        .thenReturn(Optional.empty());

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage())
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of(entity));

    when(page.getContinuationToken())
        .thenReturn(null);

    try (LogCapture logs =
        new LogCapture(ReceiptBackfillService.class)) {

      // WHEN
      receiptBackfillService.migrateAll(false);

      // THEN - Find progress metrics
      JsonNode progressEvent = logs.events().stream()
          .filter(event ->
              "Receipt backfill progress metrics"
                  .equals(event.path("message").asText()))
          .findFirst()
          .orElseThrow();

      // THEN - Find execution metrics
      JsonNode executionEvent = logs.events().stream()
          .filter(event ->
              "Receipt backfill execution metrics"
                  .equals(event.path("message").asText()))
          .findFirst()
          .orElseThrow();

      // Verify exactly two structured metrics events
      assertEquals(2L, logs.events().stream()
          .filter(event -> event.has("backfill_execution_id"))
          .count());

      // Verify both events belong to the same execution
      assertTrue(
          executionEvent.path("backfill_execution_id").isTextual());

      assertTrue(
          !executionEvent.path("backfill_execution_id")
              .asText().isBlank());

      assertEquals(
          progressEvent.path("backfill_execution_id"),
          executionEvent.path("backfill_execution_id"));

      // Verify both structured events
      for (JsonNode event : List.of(progressEvent, executionEvent)) {

        assertEquals(
            "COMPLETED",
            event.path("backfill_status").asText());

        assertTrue(
            event.path("backfill_dry_run").isBoolean());

        assertEquals(
            false,
            event.path("backfill_dry_run").booleanValue());

        // Cumulative counters
        assertEquals(1, event.path("backfill_scanned").longValue());
        assertEquals(1, event.path("backfill_migrated").longValue());

        // Execution counters
        assertEquals(1, event.path("backfill_execution_scanned").longValue());
        assertEquals(1, event.path("backfill_execution_migrated").longValue());
        assertEquals(0, event.path("backfill_execution_failed").longValue());

        // Verify JSON integer types
        for (String field : List.of(
            "backfill_scanned",
            "backfill_migrated",
            "backfill_already_migrated",
            "backfill_inconsistent",
            "backfill_hash_mismatch",
            "backfill_failed",
            "backfill_execution_scanned",
            "backfill_execution_migrated",
            "backfill_execution_already_migrated",
            "backfill_execution_inconsistent",
            "backfill_execution_hash_mismatch",
            "backfill_execution_failed")) {

          assertTrue(
              event.path(field).isIntegralNumber(),
              field + " must be a JSON integer");
        }

        // Verify JSON performance metric types
        for (String field : List.of(
            "backfill_duration_seconds",
            "backfill_scan_rate",
            "backfill_migration_rate",
            "backfill_blob_upload_avg_ms",
            "backfill_blob_download_avg_ms",
            "backfill_table_update_avg_ms",
            "backfill_migration_avg_ms",
            "backfill_estimated_production_hours")) {

          assertTrue(
              event.path(field).isNumber(),
              field + " must be a JSON number");
        }
      }
    }
  }

  @Test
  void shouldResumeDryRunWithSizeStatsFromCheckpoint() {

    BackfillSizeStats previousStats = new BackfillSizeStats();
    previousStats.add(1000, 400, 600, true);

    BackfillCheckpoint checkpoint =
        BackfillCheckpoint.builder()
            .continuationToken("token-page-2")
            .scanned(1)
            .migrated(1)
            .alreadyMigrated(0)
            .inconsistent(0)
            .hashMismatch(0)
            .failed(0)
            .status(BackfillStatus.IN_PROGRESS)
            .updatedAt(OffsetDateTime.now(ZoneOffset.UTC))
            .statsByCf(Map.of(ORGANIZATION_CF, previousStats))
            .build();

    TableEntity entity =
        new TableEntity(ORGANIZATION_CF, IUV)
            .addProperty("document", DOCUMENT);

    PagedIterable<TableEntity> pagedIterable =
        mock(PagedIterable.class);

    PagedResponse<TableEntity> page =
        mock(PagedResponse.class);

    when(checkpointStore.load(true))
        .thenReturn(Optional.of(checkpoint));

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class),
        isNull(),
        isNull()))
        .thenReturn(pagedIterable);

    when(pagedIterable.iterableByPage("token-page-2"))
        .thenReturn(List.of(page));

    when(page.getValue())
        .thenReturn(List.of(entity));

    when(page.getContinuationToken())
        .thenReturn(null);

    MigrationSummary summary =
        receiptBackfillService.migrateAll(true);

    assertEquals(2, summary.getScanned());
    assertEquals(2, summary.getMigrated());

    ArgumentCaptor<BackfillCheckpoint> captor =
        ArgumentCaptor.forClass(BackfillCheckpoint.class);

    verify(checkpointStore)
        .save(captor.capture(), eq(true));

    BackfillCheckpoint savedCheckpoint = captor.getValue();

    assertEquals(
        BackfillStatus.COMPLETED,
        savedCheckpoint.getStatus());

    assertNull(savedCheckpoint.getContinuationToken());

    BackfillSizeStats savedStats =
        savedCheckpoint.getStatsByCf().get(ORGANIZATION_CF);

    assertNotNull(savedStats);
    assertEquals(2, savedStats.getEntityCount());
    assertEquals(2, savedStats.getReceiptsToMigrate());

    assertEquals(
        600 + DOCUMENT.getBytes(StandardCharsets.UTF_8).length,
        savedStats.getXmlBytes());

    // The original checkpoint must remain unchanged.
    assertEquals(1, previousStats.getEntityCount());
    assertEquals(1000, previousStats.getCurrentBytes());
    assertEquals(400, previousStats.getProjectedBytes());
    assertEquals(600, previousStats.getXmlBytes());
    assertEquals(1, previousStats.getReceiptsToMigrate());

    verify(pagedIterable)
        .iterableByPage("token-page-2");

    verifyNoInteractions(receiptBlobStore);
  }

  @Test
  void shouldRejectLegacyDryRunCheckpointWithoutSizeStats() {

    BackfillCheckpoint checkpoint =
        BackfillCheckpoint.builder()
            .continuationToken("token-page-2")
            .scanned(100)
            .migrated(100)
            .alreadyMigrated(0)
            .inconsistent(0)
            .hashMismatch(0)
            .failed(0)
            .status(BackfillStatus.IN_PROGRESS)
            .updatedAt(OffsetDateTime.now(ZoneOffset.UTC))
            .build();

    when(checkpointStore.load(true))
        .thenReturn(Optional.of(checkpoint));

    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () -> receiptBackfillService.migrateAll(true));

    assertEquals(
        "Existing dry-run checkpoint does not contain size statistics. "
        + "A new dry-run is required to calculate complete size totals.",
        exception.getMessage());

    verifyNoInteractions(tableClient);
    verifyNoInteractions(receiptBlobStore);

    verify(checkpointStore, never())
        .save(any(BackfillCheckpoint.class), anyBoolean());
  }

  private void mockBlobAlreadyExists(String cf, String iuv) {

    BlobStorageException exception =
        mock(BlobStorageException.class);

    when(exception.getStatusCode())
        .thenReturn(409);

    when(exception.getErrorCode())
        .thenReturn(BlobErrorCode.BLOB_ALREADY_EXISTS);

    doThrow(exception)
        .when(receiptBlobStore)
        .upload(eq(cf), eq(iuv), any(byte[].class), eq(false));
  }

}
