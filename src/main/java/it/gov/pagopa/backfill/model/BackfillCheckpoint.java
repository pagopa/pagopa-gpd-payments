package it.gov.pagopa.backfill.model;

import java.time.OffsetDateTime;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BackfillCheckpoint {

  private String continuationToken;

  private long scanned;
  private long migrated;
  private long alreadyMigrated;
  private long inconsistent;
  private long hashMismatch;
  private long failed;
  private BackfillStatus status;
  private OffsetDateTime updatedAt;

  private Map<String, BackfillSizeStats> statsByCf;
}