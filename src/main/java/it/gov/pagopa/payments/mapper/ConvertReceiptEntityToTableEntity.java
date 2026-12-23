package it.gov.pagopa.payments.mapper;

import static it.gov.pagopa.payments.mapper.ConvertTableEntityToReceiptEntity.DEBTOR_PROPERTY;
import static it.gov.pagopa.payments.mapper.ConvertTableEntityToReceiptEntity.PAYMENT_DATE_PROPERTY;
import static it.gov.pagopa.payments.mapper.ConvertTableEntityToReceiptEntity.STATUS_PROPERTY;

import com.azure.data.tables.models.TableEntity;
import it.gov.pagopa.payments.entity.ReceiptEntity;
import java.util.HashMap;
import java.util.Map;

public final class ConvertReceiptEntityToTableEntity {

  private ConvertReceiptEntityToTableEntity() {}

  public static TableEntity convertReceiptToTableEntity(
      ReceiptEntity receiptEntity) {

    Map<String, Object> properties = new HashMap<>();

    properties.put(DEBTOR_PROPERTY, receiptEntity.getDebtor());
    properties.put(STATUS_PROPERTY, receiptEntity.getStatus());
    properties.put(PAYMENT_DATE_PROPERTY, receiptEntity.getPaymentDateTime());

    TableEntity tableEntity =
        new TableEntity(
            receiptEntity.getOrganizationFiscalCode(),
            receiptEntity.getIuv());

    tableEntity.setProperties(properties);

    return tableEntity;
  }
}