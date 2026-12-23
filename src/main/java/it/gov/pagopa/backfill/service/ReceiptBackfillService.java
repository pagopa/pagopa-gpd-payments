package it.gov.pagopa.backfill.service;

import com.azure.core.http.rest.PagedIterable;
import com.azure.core.http.rest.PagedResponse;
import com.azure.data.tables.TableClient;
import com.azure.data.tables.models.ListEntitiesOptions;
import com.azure.data.tables.models.TableEntity;
import com.azure.data.tables.models.TableEntityUpdateMode;
import com.azure.data.tables.models.TableServiceException;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobStorageException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.gov.pagopa.backfill.model.BackfillCheckpoint;
import it.gov.pagopa.backfill.model.BackfillMetrics;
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
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.gov.pagopa.payments.config.logging.LogContext;
import org.slf4j.event.Level;

@Slf4j
@Service
public class ReceiptBackfillService {



  private static final String RECEIPT_LOG_CONTEXT =
      "organizationFiscalCode={}, iuv={}";
  private static final String DOCUMENT_PROPERTY = "document";
  private static final String CONTENT_HASH_PROPERTY = "contentHash";

  private final TableClient tableClient;
  private final ReceiptBlobStore receiptBlobStore;
  private final BackfillCheckpointStore checkpointStore;
  private final BackfillAnomalyStore anomalyStore;

  private final ObjectMapper objectMapper =
      new ObjectMapper().findAndRegisterModules();

  @Value("${receipts.backfill.test.stop-after-pages:0}")
  private int stopAfterPages;

  @Value("${receipts.backfill.test.stop-after-entities:0}")
  private int stopAfterEntities;

  private final BackfillMetrics backfillMetrics = new BackfillMetrics();

  private final BlobBackfillMetricsStore metricsStore;


  public ReceiptBackfillService(
      TableClient tableClient,
      ReceiptBlobStore receiptBlobStore,
      BackfillCheckpointStore checkpointStore,
      BackfillAnomalyStore anomalyStore,
      BlobBackfillMetricsStore metricsStore) {

    this.tableClient = tableClient;
    this.receiptBlobStore = receiptBlobStore;
    this.checkpointStore = checkpointStore;
    this.anomalyStore = anomalyStore;
    this.metricsStore = metricsStore;
  }

  public MigrationResult migrateOne(TableEntity entity) {

    long migrationStart = System.nanoTime();

    String organizationFiscalCode = entity.getPartitionKey();
    String iuv = entity.getRowKey();

    Object documentProperty = entity.getProperty(DOCUMENT_PROPERTY);
    Object contentHashProperty = entity.getProperty(CONTENT_HASH_PROPERTY);

    if (documentProperty == null && contentHashProperty != null) {
      log.debug(
          "Receipt already migrated. " + RECEIPT_LOG_CONTEXT,
          organizationFiscalCode,
          iuv);

      return MigrationResult.ALREADY_MIGRATED;
    }

    if (documentProperty == null) {
      log.error(
          "Inconsistent receipt. Missing document and contentHash. "
          + RECEIPT_LOG_CONTEXT,
          organizationFiscalCode,
          iuv);

      return MigrationResult.INCONSISTENT;
    }

    byte[] document =
        documentProperty.toString().getBytes(StandardCharsets.UTF_8);

    String expectedHash = ReceiptPayloadReader.sha256Hex(document);

    try {

      boolean blobAlreadyExists =
          uploadReceiptBlob(organizationFiscalCode, iuv, document);

      if (blobAlreadyExists
          && !verifyExistingBlob(organizationFiscalCode, iuv, expectedHash)) {

        return MigrationResult.HASH_MISMATCH;
      }

      entity.getProperties().remove(DOCUMENT_PROPERTY);
      entity.addProperty(CONTENT_HASH_PROPERTY, expectedHash);

      updateReceiptEntity(entity);

      log.debug(
          "Receipt migrated successfully. " + RECEIPT_LOG_CONTEXT,
          organizationFiscalCode,
          iuv);

      return MigrationResult.MIGRATED;

    } catch (TableServiceException e) {

      if (e.getResponse() != null
          && e.getResponse().getStatusCode() == 412) {

        log.warn(
            "Receipt changed during migration, will be retried. "
            + RECEIPT_LOG_CONTEXT,
            organizationFiscalCode,
            iuv);

        return MigrationResult.RETRYABLE_ERROR;
      }

      log.error(
          "Table error migrating receipt. " + RECEIPT_LOG_CONTEXT,
          organizationFiscalCode,
          iuv,
          e);

      return MigrationResult.RETRYABLE_ERROR;

    } catch (Exception e) {

      log.error(
          "Error migrating receipt. " + RECEIPT_LOG_CONTEXT,
          organizationFiscalCode,
          iuv,
          e);

      return MigrationResult.RETRYABLE_ERROR;

    } finally {

      backfillMetrics.recordMigrationDuration(
          System.nanoTime() - migrationStart);
    }
  }

  private boolean uploadReceiptBlob(
      String organizationFiscalCode,
      String iuv,
      byte[] document) {

    long uploadStart = System.nanoTime();

    try {

      receiptBlobStore.upload(
          organizationFiscalCode,
          iuv,
          document,
          false);

      return false;

    } catch (BlobStorageException e) {

      if (e.getStatusCode() == 409
          && e.getErrorCode() == BlobErrorCode.BLOB_ALREADY_EXISTS) {

        log.warn(
            "Receipt Blob already exists, verifying content. "
            + RECEIPT_LOG_CONTEXT,
            organizationFiscalCode,
            iuv);

        return true;
      }

      throw e;

    } finally {

      backfillMetrics.recordBlobUpload(
          System.nanoTime() - uploadStart);
    }
  }

  private boolean verifyExistingBlob(
      String organizationFiscalCode,
      String iuv,
      String expectedHash) {

    long downloadStart = System.nanoTime();

    byte[] storedDocument;

    try {

      storedDocument = receiptBlobStore.download(
          organizationFiscalCode,
          iuv);

    } finally {

      backfillMetrics.recordBlobDownload(
          System.nanoTime() - downloadStart);
    }

    String actualHash =
        ReceiptPayloadReader.sha256Hex(storedDocument);

    if (!expectedHash.equals(actualHash)) {

      log.error(
          "Receipt Blob hash mismatch. " + RECEIPT_LOG_CONTEXT,
          organizationFiscalCode,
          iuv);

      return false;
    }

    return true;
  }
  private void updateReceiptEntity(TableEntity entity) {

    long tableUpdateStart = System.nanoTime();

    try {

      tableClient.updateEntityWithResponse(
          entity,
          TableEntityUpdateMode.REPLACE,
          true,
          null,
          null);

    } finally {

      backfillMetrics.recordTableUpdate(
          System.nanoTime() - tableUpdateStart);
    }
  }



  public MigrationSummary migrateAll(boolean dryRun) {

    String executionId = OffsetDateTime.now(ZoneOffset.UTC)
                             .format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
                         + "-" + UUID.randomUUID();

    long executionStart = System.nanoTime();

    MigrationSummary executionSummary = new MigrationSummary();
    MigrationSummary summary = null;

    String executionStatus = "FAILED";
    try {
      log.info(
          "Starting receipt backfill. dryRun={}",
          dryRun);

      Optional<BackfillCheckpoint> existingCheckpoint =
          checkpointStore.load(dryRun);

      validateDryRunCheckpoint(dryRun, existingCheckpoint.orElse(null));

      if (existingCheckpoint.isPresent()
          && existingCheckpoint.get().getStatus()
             == BackfillStatus.COMPLETED) {

        log.info(
            "Receipt backfill already completed. dryRun={}",
            dryRun);

        summary = new MigrationSummary(existingCheckpoint.get());
        executionStatus = "ALREADY_COMPLETED";

        return summary;
      }

      summary =
          existingCheckpoint
              .map(MigrationSummary::new)
              .orElseGet(MigrationSummary::new);

      String continuationToken =
          existingCheckpoint
              .map(BackfillCheckpoint::getContinuationToken)
              .orElse(null);

      if (continuationToken != null) {
        log.info(
            "Resuming receipt backfill from checkpoint. "
            + "continuationToken={}, summary={}",
            continuationToken,
            summary);
      }

      PagedIterable<TableEntity> entities =
          tableClient.listEntities(
              new ListEntitiesOptions(),
              null,
              null);

      Iterable<PagedResponse<TableEntity>> pages =
          continuationToken == null
              ? entities.iterableByPage()
              : entities.iterableByPage(continuationToken);

      Map<String, BackfillSizeStats> statsByCf =
          dryRun
              ? existingCheckpoint
              .map(BackfillCheckpoint::getStatsByCf)
              .map(this::copySizeStats)
              .orElseGet(LinkedHashMap::new)
              : new LinkedHashMap<>();

      int processedPages = 0;

      for (PagedResponse<TableEntity> page : pages) {

        MigrationSummary pageSummary = processPage(page, dryRun, statsByCf, executionSummary);

        String nextContinuationToken =
            page.getContinuationToken();

        BackfillStatus status =
            nextContinuationToken == null
                ? BackfillStatus.COMPLETED
                : BackfillStatus.IN_PROGRESS;

        BackfillCheckpoint checkpoint =
            BackfillCheckpoint.builder()
                .continuationToken(nextContinuationToken)
                .scanned(summary.getScanned() + pageSummary.getScanned())
                .migrated(summary.getMigrated() + pageSummary.getMigrated())
                .alreadyMigrated(summary.getAlreadyMigrated() + pageSummary.getAlreadyMigrated())
                .inconsistent(summary.getInconsistent() + pageSummary.getInconsistent())
                .hashMismatch(summary.getHashMismatch() + pageSummary.getHashMismatch())
                .failed(summary.getFailed() + pageSummary.getFailed())
                .status(status)
                .updatedAt(OffsetDateTime.now(ZoneOffset.UTC))
                .statsByCf(dryRun ? copySizeStats(statsByCf) : null)
                .build();

        checkpointStore.save(
            checkpoint,
            dryRun);

        summary.add(pageSummary);

        logProgressMetrics(
            executionId,
            dryRun,
            status.name(),
            summary,
            executionSummary,
            (System.nanoTime() - executionStart) / 1_000_000_000.0);

        processedPages++;

        if (dryRun
            && stopAfterPages > 0
            && processedPages >= stopAfterPages
            && status == BackfillStatus.IN_PROGRESS) {

          log.warn(
              "[DRY-RUN TEST] Simulated interruption after {} pages. "
              + "Checkpoint saved. continuationToken={}, summary={}",
              processedPages,
              nextContinuationToken,
              summary);

          throw new IllegalStateException(
              "Simulated dry-run interruption after "
              + processedPages + " pages");
        }
      }

      log.info(
          "Receipt backfill completed. dryRun={}, summary={}",
          dryRun,
          summary);

      if (dryRun) {
        BackfillSizeStats total = new BackfillSizeStats();

        statsByCf.forEach((cf, stats) -> {
          total.merge(stats);

          log.info(
              "[DRY-RUN SIZE] CF={}, entities={}, toMigrate={}, "
              + "currentBytes={}, xmlBytes={}, projectedBytes={}, "
              + "savedBytes={}, reduction={}%",
              cf,
              stats.getEntityCount(),
              stats.getReceiptsToMigrate(),
              stats.getCurrentBytes(),
              stats.getXmlBytes(),
              stats.getProjectedBytes(),
              stats.getSavedBytes(),
              String.format(java.util.Locale.ROOT,
                  "%.2f", stats.getReductionPercentage()));
        });

        log.info(
            "[DRY-RUN SIZE TOTAL] entities={}, toMigrate={}, "
            + "currentBytes={}, xmlBytes={}, projectedBytes={}, "
            + "savedBytes={}, reduction={}%",
            total.getEntityCount(),
            total.getReceiptsToMigrate(),
            total.getCurrentBytes(),
            total.getXmlBytes(),
            total.getProjectedBytes(),
            total.getSavedBytes(),
            String.format(java.util.Locale.ROOT,
                "%.2f", total.getReductionPercentage()));
      }
      executionStatus = "COMPLETED";
      return summary;
    } finally {

      double durationSeconds =
          (System.nanoTime() - executionStart)
          / 1_000_000_000.0;

      saveExecutionMetrics(
          executionId,
          dryRun,
          executionStatus,
          summary,
          executionSummary,
          durationSeconds);
    }
  }

  private void logProgressMetrics(
      String executionId,
      boolean dryRun,
      String status,
      MigrationSummary summary,
      MigrationSummary executionSummary,
      double durationSeconds) {

    try {
      BackfillMetricsReport report = buildMetricsReport(
          executionId,
          dryRun,
          status,
          summary,
          executionSummary,
          durationSeconds);

      logBackfillMetrics(
          report,
          "Receipt backfill progress metrics");

    } catch (Exception e) {
      log.error(
          "Failed to log backfill progress metrics. executionId={}",
          executionId,
          e);
    }
  }

  private BackfillMetricsReport buildMetricsReport(
      String executionId,
      boolean dryRun,
      String status,
      MigrationSummary summary,
      MigrationSummary executionSummary,
      double durationSeconds) {

    long scanned = summary != null
        ? summary.getScanned() : 0;

    long migrated = summary != null
        ? summary.getMigrated() : 0;

    long executionScanned = executionSummary.getScanned();
    long executionMigrated = executionSummary.getMigrated();

    double scanRate = durationSeconds > 0
        ? executionScanned / durationSeconds : 0;

    double migrationRate = durationSeconds > 0
        ? executionMigrated / durationSeconds : 0;

    Double estimatedProductionHours =
        !dryRun && migrationRate > 0
            ? 12_200_000.0 / migrationRate / 3600.0
            : null;

    return BackfillMetricsReport.builder()
        .executionId(executionId)
        .dryRun(dryRun)
        .status(status)
        .scanned(scanned)
        .migrated(migrated)
        .alreadyMigrated(summary != null
            ? summary.getAlreadyMigrated() : 0)
        .inconsistent(summary != null
            ? summary.getInconsistent() : 0)
        .hashMismatch(summary != null
            ? summary.getHashMismatch() : 0)
        .failed(summary != null
            ? summary.getFailed() : 0)
        .executionScanned(executionScanned)
        .executionMigrated(executionMigrated)
        .executionAlreadyMigrated(executionSummary.getAlreadyMigrated())
        .executionInconsistent(executionSummary.getInconsistent())
        .executionHashMismatch(executionSummary.getHashMismatch())
        .executionFailed(executionSummary.getFailed())
        .durationSeconds(durationSeconds)
        .scanRate(scanRate)
        .migrationRate(migrationRate)
        .blobUploadAvgMs(
            backfillMetrics.getAverageUploadMs())
        .blobDownloadAvgMs(
            backfillMetrics.getAverageDownloadMs())
        .tableUpdateAvgMs(
            backfillMetrics.getAverageTableUpdateMs())
        .migrationAvgMs(
            backfillMetrics.getAverageMigrationMs())
        .estimatedProductionHours(
            estimatedProductionHours)
        .build();
  }


  private void saveExecutionMetrics(
      String executionId,
      boolean dryRun,
      String status,
      MigrationSummary summary,
      MigrationSummary executionSummary,
      double durationSeconds) {

    BackfillMetricsReport report;

    try {
      report = buildMetricsReport(
          executionId,
          dryRun,
          status,
          summary,
          executionSummary,
          durationSeconds);

    } catch (Exception e) {
      log.error(
          "Failed to build backfill metrics. executionId={}",
          executionId,
          e);
      return;
    }

    try {
      logBackfillMetrics(
          report,
          "Receipt backfill execution metrics");

    } catch (Exception e) {
      log.error(
          "Failed to log backfill metrics. executionId={}",
          executionId,
          e);
    }

    try {
      metricsStore.save(executionId, dryRun, report);

    } catch (Exception e) {
      log.error(
          "Failed to persist backfill metrics. executionId={}",
          executionId,
          e);
    }
  }

  private void logBackfillMetrics(
      BackfillMetricsReport report,
      String message) {

    ObjectNode fields = LogContext.event();

    fields.put("backfill_execution_id", report.getExecutionId());
    fields.put("backfill_dry_run", report.isDryRun());
    fields.put("backfill_status", report.getStatus());

    // Cumulative counters
    fields.put("backfill_scanned", report.getScanned());
    fields.put("backfill_migrated", report.getMigrated());
    fields.put("backfill_already_migrated", report.getAlreadyMigrated());
    fields.put("backfill_inconsistent", report.getInconsistent());
    fields.put("backfill_hash_mismatch", report.getHashMismatch());
    fields.put("backfill_failed", report.getFailed());

    // Execution counters
    fields.put("backfill_execution_scanned", report.getExecutionScanned());
    fields.put("backfill_execution_migrated", report.getExecutionMigrated());
    fields.put("backfill_execution_already_migrated", report.getExecutionAlreadyMigrated());
    fields.put("backfill_execution_inconsistent", report.getExecutionInconsistent());
    fields.put("backfill_execution_hash_mismatch", report.getExecutionHashMismatch());
    fields.put("backfill_execution_failed", report.getExecutionFailed());
    // Performance metrics
    fields.put("backfill_duration_seconds", report.getDurationSeconds());
    fields.put("backfill_scan_rate", report.getScanRate());
    fields.put("backfill_migration_rate", report.getMigrationRate());

    fields.put("backfill_blob_upload_avg_ms", report.getBlobUploadAvgMs());
    fields.put("backfill_blob_download_avg_ms", report.getBlobDownloadAvgMs());
    fields.put("backfill_table_update_avg_ms", report.getTableUpdateAvgMs());
    fields.put("backfill_migration_avg_ms", report.getMigrationAvgMs());

    // Production estimation
    if (report.getEstimatedProductionHours() != null) {
      fields.put(
          "backfill_estimated_production_hours",
          report.getEstimatedProductionHours());
    }

    LogContext.log(log, Level.INFO, message, fields);
  }


  private MigrationSummary processPage(
      PagedResponse<TableEntity> page,
      boolean dryRun,
      Map<String, BackfillSizeStats> statsByCf,
      MigrationSummary executionSummary) {

    MigrationSummary pageSummary = new MigrationSummary();

    boolean pageFailed = false;

    for (TableEntity entity : page.getValue()) {
      pageSummary.incrementScanned();
      executionSummary.incrementScanned();

      if (dryRun) {
        BackfillSizeStats stats = statsByCf.computeIfAbsent(
            entity.getPartitionKey(),
            key -> new BackfillSizeStats());

        collectSizeStats(entity, stats);
      }

      MigrationResult result =
          dryRun ? analyze(entity) : migrateOne(entity);

      executionSummary.increment(result);

      if (result == MigrationResult.INCONSISTENT) {
        anomalyStore.saveInconsistent(
            entity.getPartitionKey(),
            entity.getRowKey(),
            dryRun);

        log.warn(
            "Inconsistent receipt persisted. "
            + RECEIPT_LOG_CONTEXT,
            entity.getPartitionKey(),
            entity.getRowKey());
      }

      pageSummary.increment(result);

      if (dryRun
          && stopAfterEntities > 0
          && pageSummary.getScanned() >= stopAfterEntities) {

        log.warn(
            "[DRY-RUN TEST] Simulated interruption inside page "
            + "after {} entities. "
            + "Page checkpoint NOT saved. "
            + "pageSummary={}",
            pageSummary.getScanned(),
            pageSummary);

        throw new IllegalStateException(
            "Simulated dry-run interruption inside page after "
            + pageSummary.getScanned()
            + " entities");
      }

      if (result == MigrationResult.RETRYABLE_ERROR
          || result == MigrationResult.HASH_MISMATCH) {
        pageFailed = true;
      }
    }

    if (pageFailed) {
      throw new IllegalStateException(
          "Errors occurred while processing the backfill page");
    }
    return pageSummary;
  }

  private MigrationResult analyze(TableEntity entity) {

    Object documentProperty =
        entity.getProperty(DOCUMENT_PROPERTY);

    Object contentHashProperty =
        entity.getProperty(CONTENT_HASH_PROPERTY);

    if (documentProperty == null
        && contentHashProperty != null) {

      return MigrationResult.ALREADY_MIGRATED;
    }

    if (documentProperty == null) {
      return MigrationResult.INCONSISTENT;
    }

    return MigrationResult.MIGRATED;
  }

  private long estimateEntitySize(TableEntity entity) {
    try {
      Map<String, Object> properties = new LinkedHashMap<>();

      properties.put("PartitionKey", entity.getPartitionKey());
      properties.put("RowKey", entity.getRowKey());
      properties.putAll(entity.getProperties());

      return objectMapper.writeValueAsBytes(properties).length;

    } catch (JsonProcessingException e) {
      throw new IllegalStateException(
          "Cannot estimate entity size", e);
    }
  }

  private void collectSizeStats(
      TableEntity entity,
      BackfillSizeStats stats) {

    long currentSize = estimateEntitySize(entity);

    Object documentProperty = entity.getProperty(DOCUMENT_PROPERTY);

    if (documentProperty == null) {
      stats.add(currentSize, currentSize, 0, false);
      return;
    }

    byte[] document = documentProperty.toString()
        .getBytes(StandardCharsets.UTF_8);

    TableEntity projected = new TableEntity(
        entity.getPartitionKey(),
        entity.getRowKey());

    projected.getProperties().putAll(entity.getProperties());
    projected.getProperties().remove(DOCUMENT_PROPERTY);

    projected.addProperty(
        CONTENT_HASH_PROPERTY,
        ReceiptPayloadReader.sha256Hex(document));

    long projectedSize = estimateEntitySize(projected);

    stats.add(currentSize, projectedSize, document.length, true);
  }

  private Map<String, BackfillSizeStats> copySizeStats(Map<String, BackfillSizeStats> source) {
    Map<String, BackfillSizeStats> copy = new LinkedHashMap<>();
    source.forEach((cf, stats) -> {
      BackfillSizeStats snapshot = new BackfillSizeStats();
      snapshot.merge(stats);
      copy.put(cf, snapshot);
    });
    return copy;
  }

  private void validateDryRunCheckpoint(boolean dryRun, BackfillCheckpoint checkpoint) {
    if (dryRun
        && checkpoint != null
        && checkpoint.getStatus() != BackfillStatus.COMPLETED
        && checkpoint.getScanned() > 0
        && checkpoint.getStatsByCf() == null) {
      throw new IllegalStateException(
          "Existing dry-run checkpoint does not contain size statistics. "
          + "A new dry-run is required to calculate complete size totals.");
    }
  }
}
