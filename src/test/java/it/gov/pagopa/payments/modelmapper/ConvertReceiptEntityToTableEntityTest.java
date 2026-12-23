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

  @Test
  void convertReceiptToTableEntityWithMetadataOnly() {
    ReceiptEntity receipt =
        new ReceiptEntity(CF, IUV, DEBTOR, PAYMENT_DATE, STATUS);

    TableEntity result =
        ConvertReceiptEntityToTableEntity.convertReceiptToTableEntity(receipt);

    assertThat(result.getPartitionKey()).isEqualTo(CF);
    assertThat(result.getRowKey()).isEqualTo(IUV);

    assertThat(result.getProperties())
        .containsEntry("debtor", DEBTOR)
        .containsEntry("status", STATUS)
        .containsEntry("paymentDate", PAYMENT_DATE)
        .doesNotContainKeys("document", "contentHash");
  }
}