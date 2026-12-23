package it.gov.pagopa.backfill.service;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobStorageException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.gov.pagopa.backfill.model.BackfillCheckpoint;
import it.gov.pagopa.backfill.model.BackfillSizeStats;
import it.gov.pagopa.backfill.model.BackfillStatus;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BlobBackfillCheckpointStoreTest {

  @Mock
  private BlobContainerClient container;

  @Mock
  private BlobClient blobClient;

  private ObjectMapper objectMapper;

  private BlobBackfillCheckpointStore checkpointStore;

  @BeforeEach
  void setUp() {

    objectMapper =
        new ObjectMapper()
            .registerModule(new JavaTimeModule());

    checkpointStore =
        new BlobBackfillCheckpointStore(
            container,
            objectMapper);
  }

  @Test
  void shouldGenerateDryRunCheckpointBlobName() {

    String blobName =
        BlobBackfillCheckpointStore.checkpointBlobName(true);

    assertEquals(
        "backfill-checkpoints/dry-run/checkpoint.json",
        blobName);
  }

  @Test
  void shouldGenerateMigrationCheckpointBlobName() {

    String blobName =
        BlobBackfillCheckpointStore.checkpointBlobName(false);

    assertEquals(
        "backfill-checkpoints/migration/checkpoint.json",
        blobName);
  }

  @Test
  void shouldLoadDryRunCheckpoint() throws Exception {

    when(container.getBlobClient(
        "backfill-checkpoints/dry-run/checkpoint.json"))
        .thenReturn(blobClient);

    BackfillCheckpoint expected =
        createCheckpoint();

    byte[] json =
        objectMapper.writeValueAsBytes(expected);

    when(blobClient.downloadContent())
        .thenReturn(BinaryData.fromBytes(json));

    Optional<BackfillCheckpoint> result =
        checkpointStore.load(true);

    assertTrue(result.isPresent());

    BackfillCheckpoint actual =
        result.get();

    assertEquals(
        "token-page-2",
        actual.getContinuationToken());

    assertEquals(100, actual.getScanned());
    assertEquals(90, actual.getMigrated());
    assertEquals(5, actual.getAlreadyMigrated());
    assertEquals(2, actual.getInconsistent());
    assertEquals(1, actual.getHashMismatch());
    assertEquals(2, actual.getFailed());

    assertEquals(
        BackfillStatus.IN_PROGRESS,
        actual.getStatus());

    assertEquals(
        OffsetDateTime.parse("2026-10-30T16:00:00Z"),
        actual.getUpdatedAt());
  }

  @Test
  void shouldLoadMigrationCheckpoint() throws Exception {

    when(container.getBlobClient(
        "backfill-checkpoints/migration/checkpoint.json"))
        .thenReturn(blobClient);

    BackfillCheckpoint expected =
        createCheckpoint();

    byte[] json =
        objectMapper.writeValueAsBytes(expected);

    when(blobClient.downloadContent())
        .thenReturn(BinaryData.fromBytes(json));

    Optional<BackfillCheckpoint> result =
        checkpointStore.load(false);

    assertTrue(result.isPresent());

    assertEquals(
        "token-page-2",
        result.get().getContinuationToken());

    assertEquals(
        BackfillStatus.IN_PROGRESS,
        result.get().getStatus());
  }

  @Test
  void shouldReturnEmptyWhenDryRunCheckpointDoesNotExist() {

    when(container.getBlobClient(
        "backfill-checkpoints/dry-run/checkpoint.json"))
        .thenReturn(blobClient);

    BlobStorageException exception =
        mock(BlobStorageException.class);

    when(exception.getStatusCode())
        .thenReturn(404);

    when(blobClient.downloadContent())
        .thenThrow(exception);

    Optional<BackfillCheckpoint> result =
        checkpointStore.load(true);

    assertTrue(result.isEmpty());
  }

  @Test
  void shouldSaveDryRunCheckpointWithOverwrite() {

    when(container.getBlobClient(
        "backfill-checkpoints/dry-run/checkpoint.json"))
        .thenReturn(blobClient);

    BackfillCheckpoint checkpoint =
        createCheckpoint();

    checkpointStore.save(
        checkpoint,
        true);

    verify(blobClient)
        .upload(
            any(InputStream.class),
            anyLong(),
            eq(true));
  }

  @Test
  void shouldSaveMigrationCheckpointWithOverwrite() {

    when(container.getBlobClient(
        "backfill-checkpoints/migration/checkpoint.json"))
        .thenReturn(blobClient);

    BackfillCheckpoint checkpoint =
        createCheckpoint();

    checkpointStore.save(
        checkpoint,
        false);

    verify(blobClient)
        .upload(
            any(InputStream.class),
            anyLong(),
            eq(true));
  }

  @Test
  void shouldDeleteDryRunCheckpoint() {

    when(container.getBlobClient(
        "backfill-checkpoints/dry-run/checkpoint.json"))
        .thenReturn(blobClient);

    when(blobClient.deleteIfExists())
        .thenReturn(true);

    checkpointStore.delete(true);

    verify(blobClient)
        .deleteIfExists();
  }

  @Test
  void shouldDeleteMigrationCheckpoint() {

    when(container.getBlobClient(
        "backfill-checkpoints/migration/checkpoint.json"))
        .thenReturn(blobClient);

    when(blobClient.deleteIfExists())
        .thenReturn(true);

    checkpointStore.delete(false);

    verify(blobClient)
        .deleteIfExists();
  }
  @Test
  void shouldSaveAndLoadDryRunCheckpointWithSizeStats() throws Exception {

    when(container.getBlobClient(
        "backfill-checkpoints/dry-run/checkpoint.json"))
        .thenReturn(blobClient);

    BackfillSizeStats stats = new BackfillSizeStats();
    stats.add(1000, 400, 600, true);
    stats.add(200, 200, 0, false);

    BackfillCheckpoint checkpoint =
        BackfillCheckpoint.builder()
            .continuationToken("token-page-2")
            .scanned(2)
            .migrated(1)
            .alreadyMigrated(1)
            .inconsistent(0)
            .hashMismatch(0)
            .failed(0)
            .status(BackfillStatus.IN_PROGRESS)
            .updatedAt(OffsetDateTime.parse("2026-10-30T16:00:00Z"))
            .statsByCf(Map.of("80007580279", stats))
            .build();

    checkpointStore.save(checkpoint, true);

    ArgumentCaptor<InputStream> contentCaptor =
        ArgumentCaptor.forClass(InputStream.class);

    verify(blobClient)
        .upload(
            contentCaptor.capture(),
            anyLong(),
            eq(true));

    byte[] json = contentCaptor.getValue().readAllBytes();

    when(blobClient.downloadContent())
        .thenReturn(BinaryData.fromBytes(json));

    BackfillCheckpoint restored =
        checkpointStore.load(true).orElseThrow();

    assertEquals("token-page-2", restored.getContinuationToken());
    assertEquals(2, restored.getScanned());
    assertEquals(BackfillStatus.IN_PROGRESS, restored.getStatus());

    assertNotNull(restored.getStatsByCf());

    BackfillSizeStats restoredStats =
        restored.getStatsByCf().get("80007580279");

    assertNotNull(restoredStats);

    assertEquals(2, restoredStats.getEntityCount());
    assertEquals(1200, restoredStats.getCurrentBytes());
    assertEquals(600, restoredStats.getProjectedBytes());
    assertEquals(600, restoredStats.getXmlBytes());
    assertEquals(1, restoredStats.getReceiptsToMigrate());

    assertEquals(600, restoredStats.getSavedBytes());
    assertEquals(50.0, restoredStats.getReductionPercentage());
  }

  @Test
  void shouldLoadLegacyCheckpointWithoutSizeStats() {

    when(container.getBlobClient(
        "backfill-checkpoints/dry-run/checkpoint.json"))
        .thenReturn(blobClient);

    String json = """
      {
        "continuationToken": "token-page-2",
        "scanned": 100,
        "migrated": 90,
        "alreadyMigrated": 5,
        "inconsistent": 2,
        "hashMismatch": 1,
        "failed": 2,
        "status": "IN_PROGRESS",
        "updatedAt": "2026-10-30T16:00:00Z"
      }
      """;

    when(blobClient.downloadContent())
        .thenReturn(BinaryData.fromString(json));

    BackfillCheckpoint restored =
        checkpointStore.load(true).orElseThrow();

    assertEquals("token-page-2", restored.getContinuationToken());
    assertEquals(100, restored.getScanned());
    assertEquals(90, restored.getMigrated());
    assertEquals(BackfillStatus.IN_PROGRESS, restored.getStatus());

    assertNull(restored.getStatsByCf());
  }

  private BackfillCheckpoint createCheckpoint() {
    return BackfillCheckpoint.builder()
        .continuationToken("token-page-2")
        .scanned(100)
        .migrated(90)
        .alreadyMigrated(5)
        .inconsistent(2)
        .hashMismatch(1)
        .failed(2)
        .status(BackfillStatus.IN_PROGRESS)
        .updatedAt(OffsetDateTime.parse("2026-10-30T16:00:00Z"))
        .build();
  }
}