package it.gov.pagopa.payments.modelmapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.azure.data.tables.models.TableEntity;
import it.gov.pagopa.payments.entity.ReceiptEntity;
import it.gov.pagopa.payments.mapper.ConvertReceiptEntityToTableEntity;
import org.junit.jupiter.api.Test;

class ConvertReceiptEntityToTableEntityTest {

  private static final String CF = "00112233445";
  private static final String IUV = "123456789012345";
  private static final String DEBTOR = "DEBTOR";
  private static final String PAYMENT_DATE = "2026-12-23T10:00:00";
  private static final String STATUS = "PAID";
  private static final String DOCUMENT = "<receipt/>";
  private static final String CONTENT_HASH = "abc123";

  @Test
  void convertLegacyReceiptToTableEntity() {
    ReceiptEntity receipt = createReceipt();

    TableEntity result =
        ConvertReceiptEntityToTableEntity.convertReceiptToTableEntity(receipt);

    assertMetadata(result);

    assertThat(result.getProperties())
        .containsEntry("document", DOCUMENT)
        .doesNotContainKey("contentHash");
  }

  @Test
  void convertBlobReceiptToTableEntity() {
    ReceiptEntity receipt = createReceipt();

    TableEntity result =
        ConvertReceiptEntityToTableEntity.convertReceiptToTableEntity(
            receipt, CONTENT_HASH);

    assertMetadata(result);

    assertThat(result.getProperties())
        .containsEntry("contentHash", CONTENT_HASH)
        .doesNotContainKey("document");
  }

  private ReceiptEntity createReceipt() {
    return new ReceiptEntity(
        CF,
        IUV,
        DEBTOR,
        PAYMENT_DATE,
        STATUS,
        DOCUMENT,
        null);
  }

  private void assertMetadata(TableEntity result) {
    assertThat(result.getPartitionKey()).isEqualTo(CF);
    assertThat(result.getRowKey()).isEqualTo(IUV);

    assertThat(result.getProperties())
        .containsEntry("debtor", DEBTOR)
        .containsEntry("status", STATUS)
        .containsEntry("paymentDate", PAYMENT_DATE);
  }
}