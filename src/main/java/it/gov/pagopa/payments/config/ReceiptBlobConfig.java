package it.gov.pagopa.payments.config;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import it.gov.pagopa.payments.config.logging.AzureLoggingPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ReceiptBlobConfig {

  @Bean("receiptsContainer")
  public BlobContainerClient receiptsContainer(
      @Value("${receipts.blob.connection-string}") String connectionStr,
      @Value("${receipts.blob.container}") String containerName,
      AzureLoggingPolicy.Factory loggingPolicyFactory) {
    BlobServiceClient service =
        new BlobServiceClientBuilder()
            .connectionString(connectionStr)
            .addPolicy(AzureLoggingPolicy.correlationPolicy())
            .addPolicy(loggingPolicyFactory.create(AzureLoggingPolicy.BLOB))
            .buildClient();
    return service.getBlobContainerClient(containerName);
  }
}
