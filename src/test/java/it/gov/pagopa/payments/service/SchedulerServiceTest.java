package it.gov.pagopa.payments.service;

import com.azure.core.util.Context;
import com.azure.data.tables.TableClient;
import com.azure.data.tables.TableClientBuilder;
import com.azure.storage.queue.QueueClient;
import com.azure.storage.queue.QueueClientBuilder;
import com.azure.storage.queue.models.QueueMessageItem;
import com.microsoft.azure.storage.CloudStorageAccount;
import com.microsoft.azure.storage.RetryNoRetry;
import com.microsoft.azure.storage.StorageException;
import com.microsoft.azure.storage.queue.CloudQueue;
import com.microsoft.azure.storage.queue.CloudQueueClient;
import com.microsoft.azure.storage.table.CloudTable;
import com.microsoft.azure.storage.table.CloudTableClient;
import com.microsoft.azure.storage.table.TableRequestOptions;
import feign.FeignException;
import it.gov.pagopa.payments.endpoints.validation.exceptions.PartnerValidationException;
import it.gov.pagopa.payments.entity.ReceiptEntity;
import it.gov.pagopa.payments.mock.*;
import it.gov.pagopa.payments.model.*;
import it.gov.pagopa.payments.model.enumeration.DeadLetterReason;
import it.gov.pagopa.payments.model.partner.*;
import it.gov.pagopa.payments.client.GpdClient;
import it.gov.pagopa.payments.config.VerticalServicesConfig;
import it.gov.pagopa.payments.utils.CustomizedMapper;
import it.gov.pagopa.payments.exception.AppException;
import it.gov.pagopa.payments.exception.AppError;
import lombok.extern.slf4j.Slf4j;
import org.junit.ClassRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.xml.datatype.*;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.time.Duration;
import java.util.List;
import javax.xml.xpath.XPathFactory;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.testcontainers.shaded.org.awaitility.Awaitility.await;

@Testcontainers
@ExtendWith(MockitoExtension.class)
@Slf4j
@SpringBootTest
class SchedulerServiceTest {

  @Mock private ObjectFactory factory;

  @Mock private GpdClient gpdClient;

  @Mock private VerticalServicesConfig verticalServicesConfig;

  @Mock private RestTemplate restTemplate;

  @Mock private DeadLetterService deadLetterService;

  @Mock private ReceiptBlobStore receiptBlobStore;

  @Value(value = "${azure.queue.send.invisibilityTime}")
  private Long queueSendInvisibilityTime;

  @Autowired private CustomizedMapper customizedModelMapper;

  @ClassRule
  @Container
  public static GenericContainer<?> azurite =
      new GenericContainer<>(
              DockerImageName.parse("mcr.microsoft.com/azure-storage/azurite:latest"))
          .withCommand(
              "azurite --skipApiVersionCheck --blobHost 0.0.0.0 --queueHost 0.0.0.0 --tableHost 0.0.0.0")
          .withExposedPorts(10001, 10002, 10000);

  String storageConnectionString =
      String.format(
          "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;TableEndpoint=http://%s:%s/devstoreaccount1;QueueEndpoint=http://%s:%s/devstoreaccount1;BlobEndpoint=http://%s:%s/devstoreaccount1",
          azurite.getContainerIpAddress(),
          azurite.getMappedPort(10002),
          azurite.getContainerIpAddress(),
          azurite.getMappedPort(10001),
          azurite.getContainerIpAddress(),
          azurite.getMappedPort(10000));

  @Test
  void paSendRTQueueReceiveTestOk()
      throws DatatypeConfigurationException,
          IOException,
          URISyntaxException,
          InvalidKeyException,
          StorageException {

    var pService =
        spy(
            new PartnerService(
                queueSendInvisibilityTime,
                List.of(),
                            List.of(),
                            factory,
                            gpdClient,
                            tableClientConfiguration(),
                            queueClientConfiguration(),
                            customizedModelMapper,
                            verticalServicesConfig,
                            restTemplate,
                            receiptBlobStore));

    var schedService =
    		spy(new SchedulerService(
    				5,
    				1L,
    				1L,
    				8L,
    				2.0,
    				queueClientConfiguration(),
    				pService,
    				deadLetterService));

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMockDebtor("11111111112222225");

    var e = mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);

    when(
            gpdClient.sendPaymentOptionReceipt(
                anyString(), anyString(), nullable(PaymentOptionModel.class)))
        .thenThrow(e);

    doNothing()
        .when(pService)
        .getReceiptPaymentOptionScheduler(
            anyString(),
            anyString(),
            anyString(),
            anyBoolean(),
            any(PaymentOptionModel.class),
            any(ReceiptEntity.class),
            anyString());

    try {
      CloudStorageAccount cloudStorageAccount =
          CloudStorageAccount.parse(storageConnectionString);

      CloudTableClient cloudTableClient =
          cloudStorageAccount.createCloudTableClient();

      TableRequestOptions tableRequestOptions =
          new TableRequestOptions();

      tableRequestOptions.setRetryPolicyFactory(
          RetryNoRetry.getInstance());

      cloudTableClient.setDefaultRequestOptions(
          tableRequestOptions);

      CloudTable table =
          cloudTableClient.getTableReference("receiptsTable");

      table.createIfNotExists();

      CloudQueueClient cloudQueueClient =
          cloudStorageAccount.createCloudQueueClient();

      CloudQueue queue =
          cloudQueueClient.getQueueReference("testqueue");

      queue.create();

    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    // Test execution
    queueClientConfiguration().clearMessages();

    assertEquals(
        0,
        queueClientConfiguration()
            .receiveMessages(10)
            .stream()
            .toList()
            .size());

    PartnerValidationException ex =
        assertThrows(
            PartnerValidationException.class,
            () -> pService.paSendRT(requestBody));

    // Test post condition
    assertEquals(
        1,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());

    assertEquals(
        PaaErrorEnum.PAA_SEMANTICA,
        ex.getError());

    schedService.retryFailedPaSendRT();

    await()
        .pollDelay(Duration.ofSeconds(2L))
        .until(() -> true);

    assertEquals(
        0,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());
  }

  @Test
  void paSendRTQueueReceiveTestKo()
      throws DatatypeConfigurationException,
          IOException,
          URISyntaxException,
          InvalidKeyException,
          StorageException {

    var pService =
        spy(
            new PartnerService(
                queueSendInvisibilityTime,
                List.of(),
                            List.of(),
                            factory,
                            gpdClient,
                            tableClientConfiguration(),
                            queueClientConfiguration(),
                            customizedModelMapper,
                            verticalServicesConfig,
                            restTemplate,
                            receiptBlobStore));

    var schedService =
    		spy(new SchedulerService(
    				5,
    				1L,
    				1L,
    				8L,
    				2.0,
    				queueClientConfiguration(),
    				pService,
    				deadLetterService));

    // Test preconditions
    PaSendRTReq requestBody =
        PaSendRTReqMock.getMockDebtor("11111111112222225");

    var e = mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);

    when(
            gpdClient.sendPaymentOptionReceipt(
                anyString(), anyString(), nullable(PaymentOptionModel.class)))
        .thenThrow(e);

    doThrow(FeignException.class)
        .when(pService)
        .getReceiptPaymentOptionScheduler(
            anyString(),
            anyString(),
            anyString(),
            anyBoolean(),
            any(PaymentOptionModel.class),
            any(ReceiptEntity.class),
            anyString());

    try {
      CloudStorageAccount cloudStorageAccount =
          CloudStorageAccount.parse(storageConnectionString);

      CloudTableClient cloudTableClient =
          cloudStorageAccount.createCloudTableClient();

      TableRequestOptions tableRequestOptions =
          new TableRequestOptions();

      tableRequestOptions.setRetryPolicyFactory(
          RetryNoRetry.getInstance());

      cloudTableClient.setDefaultRequestOptions(
          tableRequestOptions);

      CloudTable table =
          cloudTableClient.getTableReference("receiptsTable");

      table.createIfNotExists();

      CloudQueueClient cloudQueueClient =
          cloudStorageAccount.createCloudQueueClient();

      CloudQueue queue =
          cloudQueueClient.getQueueReference("testqueue");

      queue.create();

    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    // Test execution
    queueClientConfiguration().clearMessages();

    assertEquals(
        0,
        queueClientConfiguration()
            .receiveMessages(10)
            .stream()
            .toList()
            .size());

    PartnerValidationException ex =
        assertThrows(
            PartnerValidationException.class,
            () -> pService.paSendRT(requestBody));

    // Test post condition
    assertEquals(
        1,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());

    assertEquals(
        PaaErrorEnum.PAA_SEMANTICA,
        ex.getError());

    schedService.retryFailedPaSendRT();

    await()
        .pollDelay(Duration.ofSeconds(2L))
        .until(() -> true);

    assertEquals(
        1,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());
  }

  @Test
  void paSendRTQueueReceiveTestShouldMoveMessageToDeadLetterWhenDequeueLimitExceeded()
      throws DatatypeConfigurationException,
          IOException,
          URISyntaxException,
          InvalidKeyException,
          StorageException {

    var pService =
        spy(
            new PartnerService(
                queueSendInvisibilityTime,
                List.of(),
                            List.of(),
                            factory,
                            gpdClient,
                            tableClientConfiguration(),
                            queueClientConfiguration(),
                            customizedModelMapper,
                            verticalServicesConfig,
                            restTemplate,
                            receiptBlobStore));

    var schedService =
    		spy(new SchedulerService(
    				10,
    				1L,
    				1L,
    				8L,
    				2.0,
    				queueClientConfiguration(),
    				pService,
    				deadLetterService));

    // Test preconditions
    PaSendRTReq requestBody =
        PaSendRTReqMock.getMockDebtor("11111111112222225");

    var e = mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);

    when(
            gpdClient.sendPaymentOptionReceipt(
                anyString(), anyString(), nullable(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount =
          CloudStorageAccount.parse(storageConnectionString);

      CloudTableClient cloudTableClient =
          cloudStorageAccount.createCloudTableClient();

      TableRequestOptions tableRequestOptions =
          new TableRequestOptions();

      tableRequestOptions.setRetryPolicyFactory(
          RetryNoRetry.getInstance());

      cloudTableClient.setDefaultRequestOptions(
          tableRequestOptions);

      CloudTable table =
          cloudTableClient.getTableReference("receiptsTable");

      table.createIfNotExists();

      CloudQueueClient cloudQueueClient =
          cloudStorageAccount.createCloudQueueClient();

      CloudQueue queue =
          cloudQueueClient.getQueueReference("testqueue");

      queue.create();

    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    // Test execution
    queueClientConfiguration().clearMessages();

    assertEquals(
        0,
        queueClientConfiguration()
            .receiveMessages(10)
            .stream()
            .toList()
            .size());

    PartnerValidationException ex =
        assertThrows(
            PartnerValidationException.class,
            () -> pService.paSendRT(requestBody));

    // Test post condition
    assertEquals(
        1,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());

    assertEquals(
        PaaErrorEnum.PAA_SEMANTICA,
        ex.getError());

    ArgumentCaptor<DeadLetterMessage> deadLetterCaptor =
        ArgumentCaptor.forClass(DeadLetterMessage.class);

    for (int i = 0; i <= 9; i++) {

      QueueMessageItem receptionMessage =
          queueClientConfiguration().receiveMessage();

      String originalContent =
          new String(
              receptionMessage.getBody().toBytes(),
              StandardCharsets.UTF_8);

      queueClientConfiguration()
          .updateMessage(
              receptionMessage.getMessageId(),
              receptionMessage.getPopReceipt(),
              originalContent,
              null);
    }

    schedService.retryFailedPaSendRT();

    verify(deadLetterService)
        .sendToDeadLetter(deadLetterCaptor.capture());

    DeadLetterMessage deadLetterMessage =
        deadLetterCaptor.getValue();

    assertNotNull(deadLetterMessage.getMessageId());

    assertEquals(
        11L,
        deadLetterMessage.getDequeueCount());

    assertEquals(
        DeadLetterReason.MAX_RETRY_ATTEMPTS_REACHED,
        deadLetterMessage.getReason());

    assertNotNull(deadLetterMessage.getDeadLetteredAt());

    assertFalse(
        deadLetterMessage.getOriginalMessage().isBlank());

    assertEquals(
        0,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());
  }

  @Test
  void paSendRTQueueReceiveTestShouldKeepMessageWhenDeadLetterPersistenceFails()
      throws DatatypeConfigurationException,
          IOException,
          URISyntaxException,
          InvalidKeyException,
          StorageException {

    var pService =
        spy(
            new PartnerService(
                queueSendInvisibilityTime,
                List.of(),
                List.of(),
                factory,
                gpdClient,
                tableClientConfiguration(),
                queueClientConfiguration(),
                customizedModelMapper,
                verticalServicesConfig,
                restTemplate,
                receiptBlobStore));

    var schedService =
    		spy(new SchedulerService(
    				10,
    				1L,
    				1L,
    				8L,
    				2.0,
    				queueClientConfiguration(),
    				pService,
    				deadLetterService));

    // Test preconditions
    PaSendRTReq requestBody =
        PaSendRTReqMock.getMockDebtor("11111111112222225");

    var e = mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);

    when(
            gpdClient.sendPaymentOptionReceipt(
                anyString(),
                anyString(),
                nullable(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount =
          CloudStorageAccount.parse(storageConnectionString);

      CloudTableClient cloudTableClient =
          cloudStorageAccount.createCloudTableClient();

      TableRequestOptions tableRequestOptions =
          new TableRequestOptions();

      tableRequestOptions.setRetryPolicyFactory(
          RetryNoRetry.getInstance());

      cloudTableClient.setDefaultRequestOptions(
          tableRequestOptions);

      CloudTable table =
          cloudTableClient.getTableReference("receiptsTable");

      table.createIfNotExists();

      CloudQueueClient cloudQueueClient =
          cloudStorageAccount.createCloudQueueClient();

      CloudQueue queue =
          cloudQueueClient.getQueueReference("testqueue");

      queue.create();

    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    // Test execution
    queueClientConfiguration().clearMessages();

    assertEquals(
        0,
        queueClientConfiguration()
            .receiveMessages(10)
            .stream()
            .toList()
            .size());

    PartnerValidationException ex =
        assertThrows(
            PartnerValidationException.class,
            () -> pService.paSendRT(requestBody));

    // The failed paSendRT must have been stored in the retry queue.
    assertEquals(
        1,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());

    assertEquals(
        PaaErrorEnum.PAA_SEMANTICA,
        ex.getError());

    /*
     * Increase the dequeue count up to the retry limit while preserving
     * the original receipt payload.
     */
    for (int i = 0; i <= 9; i++) {

      QueueMessageItem receptionMessage =
          queueClientConfiguration().receiveMessage();

      String originalContent =
          new String(
              receptionMessage.getBody().toBytes(),
              StandardCharsets.UTF_8);

      queueClientConfiguration()
          .updateMessage(
              receptionMessage.getMessageId(),
              receptionMessage.getPopReceipt(),
              originalContent,
              null);
    }

    /*
     * Simulate Blob Storage unavailability. The scheduler must not delete
     * the original queue message when dead-letter persistence fails.
     */
    doThrow(new IllegalStateException("Blob Storage unavailable"))
        .when(deadLetterService)
        .sendToDeadLetter(any(DeadLetterMessage.class));

    schedService.retryFailedPaSendRT();

    verify(deadLetterService)
        .sendToDeadLetter(any(DeadLetterMessage.class));

    /*
     * retryFailedPaSendRT() receives the message with a one-second
     * visibility timeout. Since dead-letter persistence failed, the
     * message was not deleted and must become visible again.
     */
    await()
        .pollDelay(Duration.ofSeconds(2L))
        .until(() -> true);

    assertEquals(
        1,
        queueClientConfiguration()
            .peekMessages(10, null, Context.NONE)
            .stream()
            .toList()
            .size());
  }

  @Test
  void calculateRetryVisibilityTimeoutShouldIncreaseExponentiallyAndRespectMaxDelay() {

      SchedulerService schedService =
              new SchedulerService(
                      10,
                      1L,
                      2L,
                      10L,
                      2.0,
                      mock(QueueClient.class),
                      mock(PartnerService.class),
                      deadLetterService);

      assertEquals(
              2L,
              schedService.calculateRetryVisibilityTimeout(1));

      assertEquals(
              4L,
              schedService.calculateRetryVisibilityTimeout(2));

      assertEquals(
              8L,
              schedService.calculateRetryVisibilityTimeout(3));

      assertEquals(
              10L,
              schedService.calculateRetryVisibilityTimeout(4));

      assertEquals(
              10L,
              schedService.calculateRetryVisibilityTimeout(5));
  }

  @Test
  void checkQueueCountValidityShouldAcceptMessagesUpToConfiguredLimit() {

      SchedulerService schedService =
              new SchedulerService(
                      10,
                      1L,
                      1L,
                      8L,
                      2.0,
                      mock(QueueClient.class),
                      mock(PartnerService.class),
                      deadLetterService);

      QueueMessageItem messageAtLimit =
              mock(QueueMessageItem.class);

      QueueMessageItem messageOverLimit =
              mock(QueueMessageItem.class);

      when(messageAtLimit.getDequeueCount())
              .thenReturn(10L);

      when(messageOverLimit.getDequeueCount())
              .thenReturn(11L);

      assertTrue(
              schedService.checkQueueCountValidity(messageAtLimit));

      assertFalse(
              schedService.checkQueueCountValidity(messageOverLimit));
  }

  @Test
  void shouldRetryWhenAppExceptionIsDbError() throws Exception {

    QueueClient queueClient = mock(QueueClient.class);
    PartnerService pService = mock(PartnerService.class);
    QueueMessageItem message = mock(QueueMessageItem.class);

    SchedulerService schedService =
        new SchedulerService(
            10, 1L, 2L, 10L, 2.0,
            queueClient, pService, deadLetterService);

    String document = createRetryReceiptXml();

    when(message.getMessageId()).thenReturn("message-id");
    when(message.getPopReceipt()).thenReturn("pop-receipt");
    when(message.getDequeueCount()).thenReturn(2L);

    doThrow(new AppException(AppError.DB_ERROR))
        .when(pService)
        .getReceiptPaymentOptionScheduler(
            anyString(),
            anyString(),
            anyString(),
            anyBoolean(),
            any(PaymentOptionModel.class),
            any(ReceiptEntity.class),
            eq(document));

    schedService.handlingXml(
        document,
        XPathFactory.newInstance().newXPath(),
        message);

    verify(queueClient)
        .updateMessageWithResponse(
            eq("message-id"),
            eq("pop-receipt"),
            eq(document),
            eq(Duration.ofSeconds(4L)),
            isNull(),
            eq(Context.NONE));

    verify(queueClient, never())
        .deleteMessage(anyString(), anyString());

    verifyNoInteractions(deadLetterService);
  }

  @Test
  void shouldNotRetryWhenAppExceptionIsNotDbError() throws Exception {

    QueueClient queueClient = mock(QueueClient.class);
    PartnerService pService = mock(PartnerService.class);
    QueueMessageItem message = mock(QueueMessageItem.class);

    SchedulerService schedService =
        new SchedulerService(
            10, 1L, 2L, 10L, 2.0,
            queueClient, pService, deadLetterService);

    String document = createRetryReceiptXml();

    AppException exception =
        new AppException(
            AppError.RECEIPT_NOT_FOUND,
            "12345678901",
            "123456789012345");

    doThrow(exception)
        .when(pService)
        .getReceiptPaymentOptionScheduler(
            anyString(),
            anyString(),
            anyString(),
            anyBoolean(),
            any(PaymentOptionModel.class),
            any(ReceiptEntity.class),
            eq(document));

    var xpath = XPathFactory.newInstance().newXPath();

    AppException result =
        assertThrows(
            AppException.class,
            () -> schedService.handlingXml(document, xpath, message));

    assertSame(exception, result);
    assertEquals(AppError.RECEIPT_NOT_FOUND, result.getAppError());

    verifyNoInteractions(queueClient, deadLetterService);
  }

  @Test
  void shouldDeleteMessageWhenReceiptIsDuplicated() throws Exception {

    QueueClient queueClient = mock(QueueClient.class);
    PartnerService pService = mock(PartnerService.class);
    QueueMessageItem message = mock(QueueMessageItem.class);

    SchedulerService schedService =
        new SchedulerService(
            10, 1L, 2L, 10L, 2.0,
            queueClient, pService, deadLetterService);

    String document = createRetryReceiptXml();

    when(message.getMessageId()).thenReturn("message-id");
    when(message.getPopReceipt()).thenReturn("pop-receipt");

    doThrow(
        new PartnerValidationException(
            PaaErrorEnum.PAA_RECEIPT_DUPLICATA))
        .when(pService)
        .getReceiptPaymentOptionScheduler(
            anyString(),
            anyString(),
            anyString(),
            anyBoolean(),
            any(PaymentOptionModel.class),
            any(ReceiptEntity.class),
            eq(document));

    schedService.handlingXml(
        document,
        XPathFactory.newInstance().newXPath(),
        message);

    verify(queueClient)
        .deleteMessage("message-id", "pop-receipt");

    verify(queueClient, never())
        .updateMessageWithResponse(
            anyString(),
            anyString(),
            anyString(),
            any(Duration.class),
            isNull(),
            any(Context.class));

    verifyNoInteractions(deadLetterService);
  }

  private String createRetryReceiptXml() {
    return """
      <receipt>
        <fiscalCode>12345678901</fiscalCode>
        <creditorReferenceId>123456789012345</creditorReferenceId>
        <noticeNumber>311111111122222225</noticeNumber>
        <paymentDateTime>2026-12-23T10:00:00</paymentDateTime>
        <receiptId>receipt-id</receiptId>
        <PSPCompanyName>Test PSP</PSPCompanyName>
        <paymentMethod>CP</paymentMethod>
        <fee>1.00</fee>
        <entityUniqueIdentifierValue>RSSMRA80A01H501U</entityUniqueIdentifierValue>
        <standIn>false</standIn>
      </receipt>
      """;
  }

  private TableClient tableClientConfiguration() {
    return new TableClientBuilder()
        .connectionString(storageConnectionString)
        .tableName("receiptsTable")
        .buildClient();
  }

  private QueueClient queueClientConfiguration() {
    return new QueueClientBuilder()
        .connectionString(storageConnectionString)
        .queueName("testqueue")
        .buildClient();
  }
}