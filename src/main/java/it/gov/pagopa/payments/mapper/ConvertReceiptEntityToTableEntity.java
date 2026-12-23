package it.gov.pagopa.payments.mapper;

import static it.gov.pagopa.payments.mapper.ConvertTableEntityToReceiptEntity.*;

import com.azure.data.tables.models.TableEntity;
import it.gov.pagopa.payments.entity.ReceiptEntity;
import java.util.HashMap;
import java.util.Map;

public final class ConvertReceiptEntityToTableEntity {

  private ConvertReceiptEntityToTableEntity() {}

  public static TableEntity convertReceiptToTableEntity(
      ReceiptEntity receiptEntity) {

    Map<String, Object> properties = mapMetadata(receiptEntity);
    properties.put(DOCUMENT_PROPERTY, receiptEntity.getDocument());

    return createTableEntity(receiptEntity, properties);
  }

  public static TableEntity convertReceiptToTableEntity(
      ReceiptEntity receiptEntity, String contentHash) {

    Map<String, Object> properties = mapMetadata(receiptEntity);
    properties.put(CONTENT_HASH_PROPERTY, contentHash);

    return createTableEntity(receiptEntity, properties);
  }

  private static Map<String, Object> mapMetadata(
      ReceiptEntity receiptEntity) {

    Map<String, Object> properties = new HashMap<>();

    properties.put(DEBTOR_PROPERTY, receiptEntity.getDebtor());
    properties.put(STATUS_PROPERTY, receiptEntity.getStatus());
    properties.put(PAYMENT_DATE_PROPERTY, receiptEntity.getPaymentDateTime());

    return properties;
  }

  private static TableEntity createTableEntity(
      ReceiptEntity receiptEntity, Map<String, Object> properties) {

    TableEntity tableEntity =
        new TableEntity(
            receiptEntity.getOrganizationFiscalCode(),
            receiptEntity.getIuv());

    tableEntity.setProperties(properties);

    return tableEntity;
  }
}