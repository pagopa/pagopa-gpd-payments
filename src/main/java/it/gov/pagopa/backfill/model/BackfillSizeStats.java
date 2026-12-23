package it.gov.pagopa.backfill.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;

@Getter
public class BackfillSizeStats {

  @JsonProperty
  private long entityCount;

  @JsonProperty
  private long currentBytes;

  @JsonProperty
  private long projectedBytes;

  @JsonProperty
  private long xmlBytes;

  @JsonProperty
  private long receiptsToMigrate;

  public void add(long current, long projected, long xml, boolean toMigrate) {
    entityCount++;
    currentBytes += current;
    projectedBytes += projected;
    xmlBytes += xml;

    if (toMigrate) {
      receiptsToMigrate++;
    }
  }

  public void merge(BackfillSizeStats other) {
    entityCount += other.entityCount;
    currentBytes += other.currentBytes;
    projectedBytes += other.projectedBytes;
    xmlBytes += other.xmlBytes;
    receiptsToMigrate += other.receiptsToMigrate;
  }

  @JsonIgnore
  public long getSavedBytes() {
    return currentBytes - projectedBytes;
  }

  @JsonIgnore
  public double getReductionPercentage() {
    return currentBytes == 0
        ? 0
        : getSavedBytes() * 100.0 / currentBytes;
  }
}