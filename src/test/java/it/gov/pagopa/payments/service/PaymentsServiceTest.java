package it.gov.pagopa.payments.service;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import com.azure.data.tables.TableClient;
import com.azure.data.tables.TableClientBuilder;
import com.azure.data.tables.models.TableEntity;
import com.microsoft.azure.storage.CloudStorageAccount;
import com.microsoft.azure.storage.RetryNoRetry;
import com.microsoft.azure.storage.StorageException;
import com.microsoft.azure.storage.table.CloudTable;
import com.microsoft.azure.storage.table.CloudTableClient;
import com.microsoft.azure.storage.table.TableRequestOptions;
import it.gov.pagopa.payments.entity.Status;
import it.gov.pagopa.payments.exception.AppError;
import it.gov.pagopa.payments.exception.AppException;
import it.gov.pagopa.payments.model.PaymentsResult;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import it.gov.pagopa.payments.model.ReceiptModelResponse;
import org.junit.ClassRule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.azure.data.tables.models.ListEntitiesOptions;
import com.azure.data.tables.models.TableServiceException;

@Testcontainers
class PaymentsServiceTest {

  public static final String DEBTOR_PROPERTY = "debtor";

  public static final String STATUS_PROPERTY = "status";

  public static final String PAYMENT_DATE_PROPERTY = "paymentDate";

  @ClassRule @Container
  public static GenericContainer<?> azurite =
      new GenericContainer<>(
              DockerImageName.parse("mcr.microsoft.com/azure-storage/azurite:latest"))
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

  CloudTable table = null;

  @BeforeEach
  void setUp() throws StorageException {
    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
    } catch (Exception e) {
      e.printStackTrace();
    }
    for (int i = 0; i < 10; i++) {
      TableEntity tableEntity = new TableEntity("org123456", "0" + i + "1234567891011");
      Map<String, Object> properties = new HashMap<>();
      properties.put(DEBTOR_PROPERTY, "debtor" + i);
      properties.put(STATUS_PROPERTY, Status.PAID.name());
      properties.put(PAYMENT_DATE_PROPERTY, LocalDateTime.now().minusDays(10).toString());
      tableEntity.setProperties(properties);
      tableClientConfiguration().createEntity(tableEntity);
    }
    for (int i = 10; i < 15; i++) {
      TableEntity tableEntity = new TableEntity("org123456", i + "1234567891011");
      Map<String, Object> properties = new HashMap<>();
      properties.put(DEBTOR_PROPERTY, "debtor" + i);
      properties.put(STATUS_PROPERTY, Status.CREATED.name());
      properties.put(PAYMENT_DATE_PROPERTY, LocalDateTime.now().minusDays(10).toString());
      tableEntity.setProperties(properties);
      tableClientConfiguration().createEntity(tableEntity);
    }
  }

  @AfterEach
  void teardown() {
    TableClient tableClient = tableClientConfiguration();
    tableClient.deleteTable();
  }

  /** GET RECEIPT BY IUV */
  @Test
  void validateSegregationCodes() {

    PaymentsService paymentsService =
        buildPaymentsService();

    ArrayList<String> validSegregationCodes =
        new ArrayList<>(Arrays.asList("00", "89", "90"));

    assertDoesNotThrow(
        () -> paymentsService.validateSegregationCodes(
            "org123456", "001234567891011", validSegregationCodes));
  }

  @Test
  void validateSegregationCodesForbidden() {

    PaymentsService paymentsService =
        buildPaymentsService();

    ArrayList<String> validSegregationCodes =
        new ArrayList<>(Arrays.asList("47", "89", "90"));

    AppException e = assertThrows(
        AppException.class,
        () -> paymentsService.validateSegregationCodes(
            "org123456", "0012345678910", validSegregationCodes));

    assertEquals(HttpStatus.FORBIDDEN, e.getHttpStatus());
    assertEquals(AppError.FORBIDDEN_SEGREGATION_CODE, e.getAppError());
  }

  /** GET RECEIPTS */

  @ParameterizedTest
  @CsvSource({
      "NULL, 100, 15",
      "NULL, 4,   4",
      "debtor15, 100, 0"
  })
  void getOrganizationReceipts_parameterized(
      String debtor,
      int pageSize,
      int expectedSize) {

    PaymentsService paymentsService = buildPaymentsService();

    String resolvedDebtor = "NULL".equals(debtor) ? null : debtor;

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            resolvedDebtor,
            null,
            null,
            null,
            0,
            pageSize,
            null,
            null);

    assertNotNull(res);
    assertEquals(expectedSize, res.getResults().size());
  }

  @Test
  void getOrganizationReceipts_segregationCodesFilter() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ArrayList<String> validSegregationCodes = new ArrayList<>(Arrays.asList("02"));
    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", null, null, null, null, 0, 100, validSegregationCodes, null);
    assertNotNull(res);
    assertEquals(1, res.getResults().size());
  }

  @Test
  void getOrganizationReceipts_segregationCodesFilter2() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ArrayList<String> validSegregationCodes = new ArrayList<>(Arrays.asList("02", "03"));
    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", null, null, null, null, 0, 100, validSegregationCodes, null);
    assertNotNull(res);
    assertEquals(2, res.getResults().size());
  }

  @Test
  void getOrganizationReceipts_segregationCodesFilterEmpty() {
    PaymentsService paymentsService =
            buildPaymentsService();

    ArrayList<String> validSegregationCodes = new ArrayList<>();
    PaymentsResult<ReceiptModelResponse> res =
            paymentsService.getOrganizationReceipts(
                    "org123456", null, null, null, null, 0, 100, validSegregationCodes, null);
    assertNotNull(res);
    assertEquals(15, res.getResults().size());
  }

  @Test
  void getOrganizationReceipts_debtor_filter()  {
    PaymentsService paymentsService =
        buildPaymentsService();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", "debtor5", null, null, null, 0, 100, null, null);
    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_PAID_service_filter()  {
    PaymentsService paymentsService =
        buildPaymentsService();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
                "org123456", null, "05", null, null, 0, 100, null, null);
    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_CREATED_service_filter() {
    PaymentsService paymentsService = buildPaymentsService();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", null, "11", null, null, 0, 100, null, null);

    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_debtorOrIuv_Iuv_filter()  {
    PaymentsService paymentsService =
            buildPaymentsService();

    PaymentsResult<ReceiptModelResponse> res =
            paymentsService.getOrganizationReceipts(
                    "org123456", null, null, null, null, 0, 100, null, "03");
    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_CREATED_PO_PAID_debtorOrIuv_debtor_filter() {
    PaymentsService paymentsService =
            buildPaymentsService();

    PaymentsResult<ReceiptModelResponse> res =
            paymentsService.getOrganizationReceipts(
                    "org123456", null, null, null, null, 0, 100, null, "de");
    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }


  @Test
  void getOrganizationReceipts_all_filters() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    String from = LocalDate.now().minusMonths(1).toString();
    String to = LocalDate.now().toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", "debtor5", "05", from, to, 0, 100, null, null);

    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceiptsByPaymentDate() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    String from = LocalDate.now().minusMonths(1).toString();
    String to = LocalDate.now().toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", "debtor5", "05", from, to, 0, 100, null, null);

    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());

    res =
        paymentsService.getOrganizationReceipts(
            "org123456", "debtor5", "05", from, null, 0, 100, null, null);

    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());

    res =
        paymentsService.getOrganizationReceipts(
            "org123456", "debtor5", "05", null, to, 0, 100, null, null);

    assertNotNull(res);
    assertEquals(1, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_dbError() {
    TableClient tableClient = mock(TableClient.class);

    TableServiceException exception = mock(TableServiceException.class);
    when(exception.getSuppressed()).thenReturn(new Throwable[0]);

    when(tableClient.listEntities(
        any(ListEntitiesOptions.class), isNull(), isNull()))
        .thenThrow(exception);

    PaymentsService paymentsService = buildPaymentsService(tableClient);

    AppException e = assertThrows(
        AppException.class,
        () -> paymentsService.getOrganizationReceipts(
            "org123456", null, null, null, null,
            0, 100, null, null));

    assertEquals(AppError.DB_ERROR, e.getAppError());
  }

  @Test
  void getOrganizationReceipts_defaultLastMonthsWindow_fromAndToAreNull() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456", null, null, null, null, 0, 100, null, null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  private TableClient tableClientConfiguration() {
    return new TableClientBuilder()
        .connectionString(storageConnectionString)
        .tableName("receiptsTable")
        .buildClient();
  }

  @Test
  void getOrganizationReceipts_withExplicitValidRangeWithinConfiguredWindow(){
    PaymentsService paymentsService =
        buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    String from = LocalDate.now().minusMonths(1).toString();
    String to = LocalDate.now().toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            from,
            to,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_explicitRangeLongerThanConfiguredWindow_isOk() {
    PaymentsService paymentsService = buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            "2022-01-01",
            "2022-10-01",
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(0, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_fromAfterTo_badRequest() {
    PaymentsService paymentsService = buildPaymentsService();

    AppException e = assertThrows(
        AppException.class,
        () -> paymentsService.getOrganizationReceipts(
            "org123456", null, null,
            "2022-12-01", "2022-10-01",
            0, 100, null, null));

    assertEquals(HttpStatus.BAD_REQUEST, e.getHttpStatus());
    assertEquals(AppError.INVALID_DATE_RANGE, e.getAppError());
  }

  @Test
  void getOrganizationReceipts_onlyFromProvided_resolvesCorrectly() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    String from = LocalDate.now().minusMonths(1).toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            from,
            null,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_onlyToProvided_resolvesCorrectly() {
    PaymentsService paymentsService =
        buildPaymentsService();

    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);

    String to = LocalDate.now().toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            null,
            to,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_withExplicitDateTimeRange() {
    PaymentsService paymentsService = buildPaymentsService();

    String from = LocalDateTime.now().minusDays(11).withHour(8).withMinute(20).withSecond(0).withNano(0).toString();
    String to = LocalDateTime.now().minusDays(9).withHour(18).withMinute(45).withSecond(10).withNano(0).toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            from,
            to,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_withMixedDateFormats() {
    PaymentsService paymentsService = buildPaymentsService();

    String from = LocalDate.now().minusDays(11).toString();
    String to = LocalDateTime.now().minusDays(9).withHour(18).withMinute(45).withSecond(10).withNano(0).toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            from,
            to,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_onlyFromDateTimeProvided() {
    PaymentsService paymentsService = buildPaymentsService();

    String from = LocalDateTime.now().minusDays(10).withHour(8).withMinute(20).withSecond(0).withNano(0).toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            from,
            null,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_onlyToDateTimeProvided() {
    PaymentsService paymentsService = buildPaymentsService();

    String to = LocalDateTime.now().minusDays(9).withHour(18).withMinute(45).withSecond(10).withNano(0).toString();

    PaymentsResult<ReceiptModelResponse> res =
        paymentsService.getOrganizationReceipts(
            "org123456",
            null,
            null,
            null,
            to,
            0,
            100,
            null,
            null);

    assertNotNull(res);
    assertEquals(15, res.getResults().size());
    assertEquals(0, res.getCurrentPageNumber());
  }

  @Test
  void getOrganizationReceipts_invalidDateTimeFormat_badRequest() {
    PaymentsService paymentsService = buildPaymentsService();

    AppException e = assertThrows(
        AppException.class,
        () -> paymentsService.getOrganizationReceipts(
            "org123456", null, null,
            "2026/03/30 08:20:00", null,
            0, 100, null, null));

    assertEquals(HttpStatus.BAD_REQUEST, e.getHttpStatus());
    assertEquals(AppError.INVALID_DATE_RANGE, e.getAppError());
    assertEquals("Invalid date range", e.getTitle());
  }

  @Test
  void validateSegregationCodesWithNullCodes() {
    PaymentsService paymentsService = buildPaymentsService();

    assertDoesNotThrow(
        () -> paymentsService.validateSegregationCodes(
            "org123456", "001234567891011", null));
  }

  @Test
  void validateSegregationCodesWithEmptyCodes() {
    PaymentsService paymentsService = buildPaymentsService();

    assertDoesNotThrow(
        () -> paymentsService.validateSegregationCodes(
            "org123456", "001234567891011", Collections.emptyList()));
  }

  // HELPER METHODS
  private PaymentsService buildPaymentsService() {
    PaymentsService paymentsService =
        new PaymentsService(tableClientConfiguration());
    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);
    return paymentsService;
  }

  private PaymentsService buildPaymentsService(TableClient tableClient) {
    PaymentsService paymentsService =
        new PaymentsService(tableClient);
    ReflectionTestUtils.setField(paymentsService, "receiptsMonthsWindow", 3);
    return paymentsService;
  }
}
