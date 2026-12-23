package it.gov.pagopa.payments.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.azure.data.tables.TableClient;
import com.azure.data.tables.TableClientBuilder;
import com.azure.storage.queue.QueueClient;
import com.azure.storage.queue.QueueClientBuilder;
import com.microsoft.azure.storage.CloudStorageAccount;
import com.microsoft.azure.storage.RetryNoRetry;
import com.microsoft.azure.storage.StorageException;
import com.microsoft.azure.storage.queue.CloudQueue;
import com.microsoft.azure.storage.queue.CloudQueueClient;
import com.microsoft.azure.storage.table.CloudTable;
import com.microsoft.azure.storage.table.CloudTableClient;
import com.microsoft.azure.storage.table.TableRequestOptions;
import feign.FeignException;
import feign.RetryableException;
import it.gov.pagopa.payments.endpoints.validation.exceptions.PartnerValidationException;
import it.gov.pagopa.payments.mock.MockUtil;
import it.gov.pagopa.payments.mock.PaDemandNoticePaymentReqMock;
import it.gov.pagopa.payments.mock.PaGetPaymentReqMock;
import it.gov.pagopa.payments.mock.PaSendRTReqMock;
import it.gov.pagopa.payments.mock.PaVerifyPaymentNoticeReqMock;
import it.gov.pagopa.payments.model.*;
import it.gov.pagopa.payments.model.partner.CtMapEntry;
import it.gov.pagopa.payments.model.partner.CtMetadata;
import it.gov.pagopa.payments.model.partner.CtPaymentOptionDescriptionPA;
import it.gov.pagopa.payments.model.partner.CtPaymentOptionsDescriptionListPA;
import it.gov.pagopa.payments.model.partner.CtTransferPA;
import it.gov.pagopa.payments.model.partner.CtTransferPAV2;
import it.gov.pagopa.payments.model.partner.ObjectFactory;
import it.gov.pagopa.payments.model.partner.PaDemandPaymentNoticeResponse;
import it.gov.pagopa.payments.model.partner.PaGetPaymentReq;
import it.gov.pagopa.payments.model.partner.PaGetPaymentRes;
import it.gov.pagopa.payments.model.partner.PaGetPaymentV2Request;
import it.gov.pagopa.payments.model.partner.PaGetPaymentV2Response;
import it.gov.pagopa.payments.model.partner.PaSendRTReq;
import it.gov.pagopa.payments.model.partner.PaSendRTRes;
import it.gov.pagopa.payments.model.partner.PaSendRTV2Request;
import it.gov.pagopa.payments.model.partner.PaSendRTV2Response;
import it.gov.pagopa.payments.model.partner.PaVerifyPaymentNoticeReq;
import it.gov.pagopa.payments.model.partner.PaVerifyPaymentNoticeRes;
import it.gov.pagopa.payments.model.partner.StAmountOption;
import it.gov.pagopa.payments.model.partner.StOutcome;
import it.gov.pagopa.payments.model.spontaneous.PaymentPositionModel;
import it.gov.pagopa.payments.client.GpdClient;
import it.gov.pagopa.payments.config.VerticalServicesConfig;
import it.gov.pagopa.payments.utils.AzuriteStorageUtil;
import it.gov.pagopa.payments.utils.CustomizedMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.security.InvalidKeyException;
import java.util.List;
import javax.xml.bind.JAXBElement;
import javax.xml.datatype.DatatypeConfigurationException;
import javax.xml.datatype.DatatypeConstants;
import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.stream.XMLStreamException;
import lombok.extern.slf4j.Slf4j;
import org.junit.ClassRule;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.xml.sax.SAXException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.azure.core.util.Context;
import com.azure.data.tables.models.TableEntity;
import com.azure.data.tables.models.TableServiceException;
import com.azure.storage.blob.models.BlobStorageException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

@Testcontainers
@ExtendWith(MockitoExtension.class)
@Slf4j
@SpringBootTest
class PartnerServiceTest {

  // NOTE: PartnerService's constructor has too many parameters (Resource, primitives, Lists, ...)
  // for Mockito's @InjectMocks to reliably resolve by type: it silently creates brand-new mocks
  // instead of reusing the ones declared/stubbed below, so stubs are never actually hit. Built
  // explicitly here (same pattern used elsewhere in this class via "new PartnerService(...)")
  private PartnerService partnerService;

  @Mock private ObjectFactory factory;

  @Mock private GpdClient gpdClient;

  @Mock private VerticalServicesConfig verticalServicesConfig;

  @Mock private RestTemplate restTemplate;

  @Mock private ReceiptBlobStore receiptBlobStore;

  @Mock private TableClient tableClient;

  @Mock private QueueClient queueClient;

  private String genericService = "/xsd/general-service.xsd";
  ResourceLoader resourceLoader = new DefaultResourceLoader();
  Resource resource = resourceLoader.getResource(genericService);

  @Value(value = "${azure.queue.send.invisibilityTime}")
  private Long queueSendInvisibilityTime;

  private final ObjectFactory factoryUtil = new ObjectFactory();

  @Autowired private CustomizedMapper customizedModelMapper;

  @ClassRule @Container
  public static GenericContainer<?> azurite =
      new GenericContainer<>(
              DockerImageName.parse("mcr.microsoft.com/azure-storage/azurite:latest"))
          .withCommand("azurite --skipApiVersionCheck --blobHost 0.0.0.0 --queueHost 0.0.0.0 --tableHost 0.0.0.0")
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

  @BeforeEach
  void setUpPartnerService() {
    partnerService =
        new PartnerService(
            queueSendInvisibilityTime,
            List.of(),
            List.of(),
            factory,
            gpdClient,
            tableClient,
            queueClient,
            customizedModelMapper,
            verticalServicesConfig,
            restTemplate,
            receiptBlobStore);
  }

  @Test
  void paVerifyPaymentNoticeTest() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaVerifyPaymentNoticeReq requestBody = PaVerifyPaymentNoticeReqMock.getMock();

    when(factory.createPaVerifyPaymentNoticeRes())
        .thenReturn(factoryUtil.createPaVerifyPaymentNoticeRes());
    when(factory.createCtPaymentOptionDescriptionPA())
        .thenReturn(factoryUtil.createCtPaymentOptionDescriptionPA());
    when(factory.createCtPaymentOptionsDescriptionListPA())
        .thenReturn(factoryUtil.createCtPaymentOptionsDescriptionListPA());

    PaymentsModelResponse paymentModel =
        MockUtil.readModelFromFile(
            "gpd/getPaymentOption_PO_UNPAID.json", PaymentsModelResponse.class);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenReturn(paymentModel);

    // Test execution
    PaVerifyPaymentNoticeRes responseBody = partnerService.paVerifyPaymentNotice(requestBody, "GPD");

    // Test post condition
    assertThat(responseBody.getOutcome()).isEqualTo(StOutcome.OK);
    assertThat(responseBody.getPaymentList().getPaymentOptionDescription().isAllCCP()).isFalse();
    assertThat(responseBody.getPaymentList().getPaymentOptionDescription().getAmount())
        .isEqualTo(new BigDecimal(1055));
    assertThat(responseBody.getPaymentList().getPaymentOptionDescription().getOptions())
        .isEqualTo(StAmountOption.EQ); // de-scoping
    assertThat(responseBody.getFiscalCodePA()).isEqualTo("77777777777");
    assertThat(responseBody.getPaymentDescription()).isEqualTo("string");
  }

  @Test
  void paVerifyPaymentTestKONotFound() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaVerifyPaymentNoticeReq requestBody = PaVerifyPaymentNoticeReqMock.getMock();

    var e = Mockito.mock(FeignException.NotFound.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenThrow(e);

    try {
      // Test execution
      partnerService.paVerifyPaymentNotice(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
    }
  }

  @Test
  void paVerifyPaymentTestKOGeneric() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaVerifyPaymentNoticeReq requestBody = PaVerifyPaymentNoticeReqMock.getMock();

    var e = Mockito.mock(FeignException.FeignClientException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenThrow(e);

    try {
      // Test execution
      partnerService.paVerifyPaymentNotice(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"INVALID", "EXPIRED"})
  void paVerifyPaymentNoticeStatusKOTest(String status)
      throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaVerifyPaymentNoticeReq requestBody = PaVerifyPaymentNoticeReqMock.getMock();

    PaymentsModelResponse paymentModel =
        MockUtil.readModelFromFile("gpd/getPaymentOption.json", PaymentsModelResponse.class);
    paymentModel.setDebtPositionStatus(DebtPositionStatus.valueOf(status));
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenReturn(paymentModel);

    // Test post condition
    try {
      // Test execution
      partnerService.paVerifyPaymentNotice(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      if (DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.EXPIRED)) {
        assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCADUTO, ex.getError());
      } else if (DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.INVALID)) {
        assertEquals(PaaErrorEnum.PAA_PAGAMENTO_ANNULLATO, ex.getError());
      } else {
        fail();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"DRAFT", "PUBLISHED"})
  void paVerifyPaymentNoticeStatusKOTest2(String status)
      throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaVerifyPaymentNoticeReq requestBody = PaVerifyPaymentNoticeReqMock.getMock();

    PaymentsModelResponse paymentModel =
        MockUtil.readModelFromFile("gpd/getPaymentOption.json", PaymentsModelResponse.class);
    paymentModel.setDebtPositionStatus(DebtPositionStatus.valueOf(status));
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenReturn(paymentModel);

    // Test post condition
    try {
      // Test execution
      partnerService.paVerifyPaymentNotice(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      if (DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.DRAFT)
          || DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.PUBLISHED)) {
        assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
      } else {
        fail();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"PARTIALLY_PAID", "PAID", "REPORTED"})
  void paVerifyPaymentNoticeStatusKOTest3(String status)
      throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaVerifyPaymentNoticeReq requestBody = PaVerifyPaymentNoticeReqMock.getMock();

    PaymentsModelResponse paymentModel =
        MockUtil.readModelFromFile("gpd/getPaymentOption.json", PaymentsModelResponse.class);
    paymentModel.setDebtPositionStatus(DebtPositionStatus.valueOf(status));
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenReturn(paymentModel);

    // Test post condition
    try {
      // Test execution
      partnerService.paVerifyPaymentNotice(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      if (DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.PARTIALLY_PAID)
          || DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.PAID)
          || DebtPositionStatus.valueOf(status).equals(DebtPositionStatus.REPORTED)) {
        assertEquals(PaaErrorEnum.PAA_PAGAMENTO_DUPLICATO, ex.getError());
      } else {
        fail();
      }
    }
  }

  @Test
  void paGetPaymentTest()
      throws PartnerValidationException, DatatypeConfigurationException, IOException {

    // Test preconditions
    PaGetPaymentReq requestBody = PaGetPaymentReqMock.getMock();

    when(factory.createPaGetPaymentRes()).thenReturn(factoryUtil.createPaGetPaymentRes());
    when(factory.createCtPaymentPA()).thenReturn(factoryUtil.createCtPaymentPA());
    when(factory.createCtSubject()).thenReturn(factoryUtil.createCtSubject());
    when(factory.createCtMetadata()).thenReturn(factoryUtil.createCtMetadata());
    when(factory.createCtEntityUniqueIdentifier())
        .thenReturn(factoryUtil.createCtEntityUniqueIdentifier());
    when(factory.createCtTransferListPA()).thenReturn(factoryUtil.createCtTransferListPA());

    when(gpdClient.getPaymentOption(anyString(), anyString()))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/getPaymentOption_PO_UNPAID.json", PaymentsModelResponse.class));

    // Test execution
    PaGetPaymentRes responseBody = partnerService.paGetPayment(requestBody, "GPD");

    // Test post condition
    assertThat(responseBody.getData().getCreditorReferenceId()).isEqualTo("11111111112222222");
    assertThat(responseBody.getData().getDescription()).isEqualTo("string");
    XMLGregorianCalendar dueDate = responseBody.getData().getDueDate();
    dueDate.setTimezone(DatatypeConstants.FIELD_UNDEFINED);
    assertThat(dueDate)
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2122-02-24T17:03:59.408"));
    assertThat(responseBody.getData().getRetentionDate())
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2022-02-25T17:03:59.408"));
    assertEquals("77777777777", requestBody.getQrCode().getFiscalCode());
    assertEquals(2, responseBody.getData().getTransferList().getTransfer().size());

    // in paGetPayment v1 the 'richiestaMarcaDaBollo' does not exist
    org.hamcrest.MatcherAssert.assertThat(
        responseBody.getData().getTransferList().getTransfer(),
        org.hamcrest.Matchers.contains(
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPA>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("string"))),
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPA>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("ABC")))));
  }

  @Test
  void paGetPaymentIncompleteAddressTest()
      throws PartnerValidationException, DatatypeConfigurationException, IOException {

    // Test preconditions
    PaGetPaymentReq requestBody = PaGetPaymentReqMock.getMock();

    when(factory.createPaGetPaymentRes()).thenReturn(factoryUtil.createPaGetPaymentRes());
    when(factory.createCtPaymentPA()).thenReturn(factoryUtil.createCtPaymentPA());
    when(factory.createCtSubject()).thenReturn(factoryUtil.createCtSubject());
    when(factory.createCtMetadata()).thenReturn(factoryUtil.createCtMetadata());
    when(factory.createCtEntityUniqueIdentifier())
        .thenReturn(factoryUtil.createCtEntityUniqueIdentifier());
    when(factory.createCtTransferListPA()).thenReturn(factoryUtil.createCtTransferListPA());

    when(gpdClient.getPaymentOption(anyString(), anyString()))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/getPaymentOptionWithIncompleteAddress.json", PaymentsModelResponse.class));

    // Test execution
    PaGetPaymentRes responseBody = partnerService.paGetPayment(requestBody, "GPD");

    // Test post condition
    assertThat(responseBody.getData().getCreditorReferenceId()).isEqualTo("63155551414999718");
    assertThat(responseBody.getData().getDescription())
        .isEqualTo("Canone Unico Patrimoniale - CORPORATE");
    XMLGregorianCalendar dueDate = responseBody.getData().getDueDate();
    dueDate.setTimezone(DatatypeConstants.FIELD_UNDEFINED);
    assertThat(dueDate)
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2125-04-20T12:15:38.927"));
    assertThat(responseBody.getData().getRetentionDate())
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2125-06-19T12:15:38.927"));
    assertEquals("77777777777", requestBody.getQrCode().getFiscalCode());

    assertEquals("city", responseBody.getData().getDebtor().getCity());
    assertEquals("RM", responseBody.getData().getDebtor().getStateProvinceRegion());
    assertEquals("00100", responseBody.getData().getDebtor().getPostalCode());
    assertNull(responseBody.getData().getDebtor().getStreetName());
    assertNull(responseBody.getData().getDebtor().getCivicNumber());
    assertNull(responseBody.getData().getDebtor().getCountry());
    assertNull(responseBody.getData().getDebtor().getEMail());
    assertEquals(2, responseBody.getData().getTransferList().getTransfer().size());

    // in paGetPayment v1 the 'richiestaMarcaDaBollo' does not exist
    org.hamcrest.MatcherAssert.assertThat(
        responseBody.getData().getTransferList().getTransfer(),
        org.hamcrest.Matchers.contains(
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPA>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("IT0000000000000000000000000"))),
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPA>hasProperty(
                    "IBAN", org.hamcrest.Matchers.nullValue()))));
  }

  @Test
  void paGetPaymentTestKONotFound() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaGetPaymentReq requestBody = PaGetPaymentReqMock.getMock();

    var e = Mockito.mock(FeignException.NotFound.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenThrow(e);

    try {
      // Test execution
      partnerService.paGetPayment(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
    }
  }

  @Test
  void paGetPaymentTestKOGeneric() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaGetPaymentReq requestBody = PaGetPaymentReqMock.getMock();

    var e = Mockito.mock(FeignException.FeignClientException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenThrow(e);

    try {
      // Test execution
      partnerService.paGetPayment(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @Test
  void paSendRTTest() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("34");

    when(factory.createPaSendRTRes()).thenReturn(factoryUtil.createPaSendRTRes());

    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/receiptPaymentOption.json", PaymentOptionModelResponse.class));

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception e) {
      log.info("Error during table creation", e);
    }

    // Test execution
    PaSendRTRes responseBody = pService.paSendRT(requestBody);

    // Test post condition
    assertThat(responseBody.getOutcome()).isEqualTo(StOutcome.OK);
    assertThat(responseBody.getFault()).isNull();
  }

  @Test
  void paSendRTTestKOConflict() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222222");

    var e = Mockito.mock(FeignException.Conflict.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_RECEIPT_DUPLICATA, ex.getError());
    }
  }

  @Test
  void paSendRTTestKOUnknown() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222222");

    var e = Mockito.mock(FeignException.NotFound.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "PO_UNPAID,11111111112222223",
    "PO_PARTIALLY_REPORTED,11111111112222227",
    "PO_REPORTED,11111111112222228"
  })
  void paSendRTTestKOStatus(String status, String iuv)
      throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock(iuv);

    PaymentOptionModelResponse paymentOption =
        MockUtil.readModelFromFile(
            "gpd/receiptPaymentOption.json", PaymentOptionModelResponse.class);
    paymentOption.setStatus(PaymentOptionStatus.valueOf(status));
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(paymentOption);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    try {
      // Test execution
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SEMANTICA, ex.getError());
    }
  }

  @Test
  void paSendRTTestKORetryableException() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222224");

    var e = Mockito.mock(RetryableException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @Test
  void paSendRTTestKOFeignException() throws DatatypeConfigurationException, IOException {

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
    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222225");

    var e = Mockito.mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SEMANTICA, ex.getError());
    }
  }

  @Test
  void paSendRTTestKO() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222226");

    var e = Mockito.mock(NullPointerException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @Test
  void shouldQueueReceiptWhenTablePersistenceFails()
      throws DatatypeConfigurationException, IOException {

    PaSendRTReq request = PaSendRTReqMock.getMock("11111111112222290");

    PaymentOptionModelResponse paymentOption =
        MockUtil.readModelFromFile(
            "gpd/receiptPaymentOption.json",
            PaymentOptionModelResponse.class);

    when(gpdClient.sendPaymentOptionReceipt(
        anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(paymentOption);

    var exception = mock(TableServiceException.class);
    when(exception.getSuppressed()).thenReturn(new Throwable[0]);

    doThrow(exception)
        .when(tableClient)
        .createEntity(any(TableEntity.class));

    assertThatThrownBy(() -> partnerService.paSendRT(request))
        .isInstanceOfSatisfying(
            PartnerValidationException.class,
            e -> assertThat(e.getError())
                .isEqualTo(PaaErrorEnum.PAA_SYSTEM_ERROR));

    ArgumentCaptor<byte[]> blobContent =
        ArgumentCaptor.forClass(byte[].class);

    ArgumentCaptor<String> queuedContent =
        ArgumentCaptor.forClass(String.class);

    InOrder order = inOrder(receiptBlobStore, tableClient, queueClient);

    order.verify(receiptBlobStore)
        .upload(anyString(), anyString(), blobContent.capture());

    order.verify(tableClient)
        .createEntity(any(TableEntity.class));

    order.verify(queueClient)
        .sendMessageWithResponse(
            queuedContent.capture(),
            eq(Duration.ofSeconds(queueSendInvisibilityTime)),
            isNull(),
            isNull(),
            eq(Context.NONE));

    assertThat(queuedContent.getValue()).isNotBlank();

    assertThat(queuedContent.getValue())
        .isEqualTo(
            new String(blobContent.getValue(), StandardCharsets.UTF_8));
  }

  @Test
  void shouldQueueReceiptWhenTableLookupFailsDuringGpdConflict()
      throws DatatypeConfigurationException, IOException {

    PaSendRTReq request = PaSendRTReqMock.getMock("11111111112222291");

    var conflictException = mock(FeignException.Conflict.class);
    lenient().when(conflictException.getSuppressed())
        .thenReturn(new Throwable[0]);

    var tableException = mock(TableServiceException.class);
    when(tableException.getSuppressed())
        .thenReturn(new Throwable[0]);

    when(gpdClient.sendPaymentOptionReceipt(
        anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(conflictException);

    when(tableClient.getEntity(anyString(), anyString()))
        .thenThrow(tableException);

    assertThatThrownBy(() -> partnerService.paSendRT(request))
        .isInstanceOfSatisfying(
            PartnerValidationException.class,
            e -> assertThat(e.getError())
                .isEqualTo(PaaErrorEnum.PAA_SYSTEM_ERROR));

    verify(queueClient)
        .sendMessageWithResponse(
            anyString(),
            eq(Duration.ofSeconds(queueSendInvisibilityTime)),
            isNull(),
            isNull(),
            eq(Context.NONE));

    verifyNoInteractions(receiptBlobStore);

    verify(tableClient, never())
        .createEntity(any(TableEntity.class));
  }

  @Test
  void shouldQueueReceiptWhenBlobUploadFails()
      throws DatatypeConfigurationException, IOException {

    PaSendRTReq request = PaSendRTReqMock.getMock("11111111112222292");

    PaymentOptionModelResponse paymentOption =
        MockUtil.readModelFromFile(
            "gpd/receiptPaymentOption.json",
            PaymentOptionModelResponse.class);

    when(gpdClient.sendPaymentOptionReceipt(
        anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(paymentOption);

    var exception = mock(BlobStorageException.class);
    when(exception.getSuppressed()).thenReturn(new Throwable[0]);

    doThrow(exception)
        .when(receiptBlobStore)
        .upload(anyString(), anyString(), any(byte[].class));

    assertThatThrownBy(() -> partnerService.paSendRT(request))
        .isInstanceOfSatisfying(
            PartnerValidationException.class,
            e -> assertThat(e.getError())
                .isEqualTo(PaaErrorEnum.PAA_SYSTEM_ERROR));

    verify(queueClient)
        .sendMessageWithResponse(
            anyString(),
            eq(Duration.ofSeconds(queueSendInvisibilityTime)),
            isNull(),
            isNull(),
            eq(Context.NONE));

    verifyNoInteractions(tableClient);
  }

  @Test
  void azureStorageTest() throws InvalidKeyException, URISyntaxException, StorageException {
    AzuriteStorageUtil azuriteStorageUtil = new AzuriteStorageUtil(storageConnectionString, true);
    azuriteStorageUtil.createTable("testTable");
    // se arrivo a questa riga la tabella è stata creata
    assertTrue(true);
  }

  @Test
  void paDemandPaymentNoticeTest() {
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

    // Test preconditions
    var requestBody = PaDemandNoticePaymentReqMock.getMock();

    when(verticalServicesConfig.getUrlByServiceId(requestBody.getIdServizio()))
        .thenReturn("http://vertical-service.example/demand-payment-notice");
    when(verticalServicesConfig.getSubscriptionKeyByServiceId(requestBody.getIdServizio()))
        .thenReturn("subscription-key");
    when(factory.createPaDemandPaymentNoticeRequest(requestBody))
        .thenReturn(factoryUtil.createPaDemandPaymentNoticeRequest(requestBody));

    CtPaymentOptionDescriptionPA paymentOptionDescription =
        factoryUtil.createCtPaymentOptionDescriptionPA();
    paymentOptionDescription.setAllCCP(false);
    paymentOptionDescription.setAmount(new BigDecimal(1055));
    paymentOptionDescription.setOptions(StAmountOption.EQ);
    CtPaymentOptionsDescriptionListPA paymentList =
        factoryUtil.createCtPaymentOptionsDescriptionListPA();
    paymentList.setPaymentOptionDescription(paymentOptionDescription);

    PaDemandPaymentNoticeResponse verticalServiceResponse =
        factoryUtil.createPaDemandPaymentNoticeResponse();
    verticalServiceResponse.setOutcome(StOutcome.OK);
    verticalServiceResponse.setPaymentList(paymentList);
    verticalServiceResponse.setFiscalCodePA("77777777777");
    verticalServiceResponse.setPaymentDescription("string");

    when(restTemplate.exchange(
            anyString(), eq(HttpMethod.POST), any(), eq(JAXBElement.class)))
        .thenReturn(
            new ResponseEntity<>(
                factoryUtil.createPaDemandPaymentNoticeResponse(verticalServiceResponse),
                HttpStatus.OK));

    // Test execution
    var responseBody = pService.paDemandPaymentNotice(requestBody);

    // Test post condition
    assertThat(responseBody.getOutcome()).isEqualTo(StOutcome.OK);
    assertThat(responseBody.getPaymentList().getPaymentOptionDescription().isAllCCP()).isFalse();
    assertThat(responseBody.getPaymentList().getPaymentOptionDescription().getAmount())
        .isEqualTo(new BigDecimal(1055));
    assertThat(responseBody.getPaymentList().getPaymentOptionDescription().getOptions())
        .isEqualTo(StAmountOption.EQ); // de-scoping
    assertThat(responseBody.getFiscalCodePA()).isEqualTo("77777777777");
    assertThat(responseBody.getPaymentDescription()).isEqualTo("string");
  }

  @Test
  void paDemandPaymentNoticeNotFoundTest() {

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

    // Test preconditions
    var requestBody = PaDemandNoticePaymentReqMock.getMock();

    var e = Mockito.mock(FeignException.NotFound.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);

    when(verticalServicesConfig.getUrlByServiceId(requestBody.getIdServizio()))
        .thenReturn("http://vertical-service.example/demand-payment-notice");
    when(factory.createPaDemandPaymentNoticeRequest(requestBody))
        .thenReturn(factoryUtil.createPaDemandPaymentNoticeRequest(requestBody));
    when(restTemplate.exchange(
            anyString(), eq(HttpMethod.POST), any(), eq(JAXBElement.class)))
        .thenThrow(e);

    // Test execution
    try {
      pService.paDemandPaymentNotice(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
    }
  }

  @Test
  void paGetPaymentV2Test()
      throws PartnerValidationException, DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaGetPaymentV2Request requestBody = PaGetPaymentReqMock.getMockV2();

    when(factory.createPaGetPaymentV2Response())
        .thenReturn(factoryUtil.createPaGetPaymentV2Response());
    when(factory.createCtPaymentPAV2()).thenReturn(factoryUtil.createCtPaymentPAV2());
    when(factory.createCtSubject()).thenReturn(factoryUtil.createCtSubject());
    when(factory.createCtEntityUniqueIdentifier())
        .thenReturn(factoryUtil.createCtEntityUniqueIdentifier());
    when(factory.createCtTransferListPAV2()).thenReturn(factoryUtil.createCtTransferListPAV2());
    when(factory.createCtMetadata()).thenReturn(factoryUtil.createCtMetadata());

    when(gpdClient.getPaymentOption(anyString(), anyString()))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/getPaymentOption_PO_UNPAID.json", PaymentsModelResponse.class));

    // Test execution
    PaGetPaymentV2Response responseBody = pService.paGetPaymentV2(requestBody, "GPD");

    // Test post condition
    assertThat(responseBody.getData().getCreditorReferenceId()).isEqualTo("11111111112222222");
    assertThat(responseBody.getData().getDescription()).isEqualTo("string");
    XMLGregorianCalendar dueDate = responseBody.getData().getDueDate();
    dueDate.setTimezone(DatatypeConstants.FIELD_UNDEFINED);
    assertThat(dueDate)
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2122-02-24T17:03:59.408"));
    assertThat(responseBody.getData().getRetentionDate())
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2022-02-25T17:03:59.408"));
    assertEquals("77777777777", requestBody.getQrCode().getFiscalCode());
    assertEquals(2, responseBody.getData().getTransferList().getTransfer().size());

    // in paGetPayment v2 there is the new 'richiestaMarcaDaBollo' field and it can be valued
    org.hamcrest.MatcherAssert.assertThat(
        responseBody.getData().getTransferList().getTransfer(),
        org.hamcrest.Matchers.contains(
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.nullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("string"))),
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.nullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("ABC")))));
  }

  @Test
  void paGetPaymentV2StampTest()
      throws PartnerValidationException, DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaGetPaymentV2Request requestBody = PaGetPaymentReqMock.getMockV2();

    when(factory.createPaGetPaymentV2Response())
        .thenReturn(factoryUtil.createPaGetPaymentV2Response());
    when(factory.createCtPaymentPAV2()).thenReturn(factoryUtil.createCtPaymentPAV2());
    when(factory.createCtSubject()).thenReturn(factoryUtil.createCtSubject());
    when(factory.createCtEntityUniqueIdentifier())
        .thenReturn(factoryUtil.createCtEntityUniqueIdentifier());
    when(factory.createCtTransferListPAV2()).thenReturn(factoryUtil.createCtTransferListPAV2());
    when(factory.createCtMetadata()).thenReturn(factoryUtil.createCtMetadata());
    PaymentsModelResponse paymentsModelResponse =
        MockUtil.readModelFromFile("gpd/getPaymentOption_STAMP.json", PaymentsModelResponse.class);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenReturn(paymentsModelResponse);

    // Test execution
    PaGetPaymentV2Response responseBody = pService.paGetPaymentV2(requestBody, "GPD");

    // Test post condition
    assertEquals(1, responseBody.getData().getTransferList().getTransfer().size());

    // in paGetPayment v2 there is the new 'richiestaMarcaDaBollo' field and it can be valued
    org.hamcrest.MatcherAssert.assertThat(
        responseBody.getData().getTransferList().getTransfer(),
        org.hamcrest.Matchers.contains(
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.notNullValue()))));
  }

  @Test
  void paGetPaymentV2_TransferTypePAGOPA_Test()
      throws PartnerValidationException, DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaGetPaymentV2Request requestBody = PaGetPaymentReqMock.getMockTransferTypePAGOPA();

    when(factory.createPaGetPaymentV2Response())
        .thenReturn(factoryUtil.createPaGetPaymentV2Response());
    when(factory.createCtPaymentPAV2()).thenReturn(factoryUtil.createCtPaymentPAV2());
    when(factory.createCtSubject()).thenReturn(factoryUtil.createCtSubject());
    when(factory.createCtEntityUniqueIdentifier())
        .thenReturn(factoryUtil.createCtEntityUniqueIdentifier());
    when(factory.createCtTransferListPAV2()).thenReturn(factoryUtil.createCtTransferListPAV2());
    when(factory.createCtMetadata()).thenReturn(factoryUtil.createCtMetadata());

    when(gpdClient.getPaymentOption(anyString(), anyString()))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/getPaymentOption_PO_UNPAID.json", PaymentsModelResponse.class));

    // Test execution
    PaGetPaymentV2Response responseBody = pService.paGetPaymentV2(requestBody, "GPD");

    // Test post condition
    assertThat(responseBody.getData().getCreditorReferenceId()).isEqualTo("11111111112222222");
    assertThat(responseBody.getData().getDescription()).isEqualTo("string");
    XMLGregorianCalendar dueDate = responseBody.getData().getDueDate();
    dueDate.setTimezone(DatatypeConstants.FIELD_UNDEFINED);
    assertThat(dueDate)
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2122-02-24T17:03:59.408"));
    assertThat(responseBody.getData().getRetentionDate())
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2022-02-25T17:03:59.408"));
    assertEquals("77777777777", requestBody.getQrCode().getFiscalCode());
    assertEquals(2, responseBody.getData().getTransferList().getTransfer().size());

    // in paGetPayment v2 there is the new 'richiestaMarcaDaBollo' field and it can be valued
    org.hamcrest.MatcherAssert.assertThat(
        responseBody.getData().getTransferList().getTransfer(),
        org.hamcrest.Matchers.contains(
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "fiscalCodePA", org.hamcrest.Matchers.is("string")),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.nullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("string")),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "metadata", org.hamcrest.Matchers.notNullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "metadata",
                    org.hamcrest.Matchers.<CtMetadata>hasProperty(
                        "mapEntry", org.hamcrest.Matchers.hasSize(2))),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "metadata",
                    org.hamcrest.Matchers.<CtMetadata>hasProperty(
                        "mapEntry",
                        org.hamcrest.Matchers.hasItem(
                            org.hamcrest.Matchers.<CtMapEntry>hasProperty(
                                "key", org.hamcrest.Matchers.is("IBANAPPOGGIO")))))),
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "fiscalCodePA", org.hamcrest.Matchers.is("77777777777")),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.nullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("ABC")),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "metadata", org.hamcrest.Matchers.notNullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "metadata",
                    org.hamcrest.Matchers.<CtMetadata>hasProperty(
                        "mapEntry", org.hamcrest.Matchers.hasSize(1))))));
  }

  @Test
  void paGetPaymentIncompleteAddressV2Test()
      throws PartnerValidationException, DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaGetPaymentV2Request requestBody = PaGetPaymentReqMock.getMockV2();

    when(factory.createPaGetPaymentV2Response())
        .thenReturn(factoryUtil.createPaGetPaymentV2Response());
    when(factory.createCtPaymentPAV2()).thenReturn(factoryUtil.createCtPaymentPAV2());
    when(factory.createCtSubject()).thenReturn(factoryUtil.createCtSubject());
    when(factory.createCtEntityUniqueIdentifier())
        .thenReturn(factoryUtil.createCtEntityUniqueIdentifier());
    when(factory.createCtTransferListPAV2()).thenReturn(factoryUtil.createCtTransferListPAV2());
    when(factory.createCtMetadata()).thenReturn(factoryUtil.createCtMetadata());

    when(gpdClient.getPaymentOption(anyString(), anyString()))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/getPaymentOptionWithIncompleteAddress.json", PaymentsModelResponse.class));

    // Test execution
    PaGetPaymentV2Response responseBody = pService.paGetPaymentV2(requestBody, "GPD");
    System.out.println(responseBody.getData().getDueDate());
    // Test post condition
    assertThat(responseBody.getData().getCreditorReferenceId()).isEqualTo("63155551414999718");
    assertThat(responseBody.getData().getDescription())
        .isEqualTo("Canone Unico Patrimoniale - CORPORATE");
    XMLGregorianCalendar dueDate = responseBody.getData().getDueDate();
    dueDate.setTimezone(DatatypeConstants.FIELD_UNDEFINED);
    assertThat(dueDate)
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2125-04-20T12:15:38.927"));
    assertThat(responseBody.getData().getRetentionDate())
        .isEqualTo(
            DatatypeFactory.newInstance().newXMLGregorianCalendar("2125-06-19T12:15:38.927"));
    assertEquals("77777777777", requestBody.getQrCode().getFiscalCode());

    assertEquals("city", responseBody.getData().getDebtor().getCity());
    assertEquals("RM", responseBody.getData().getDebtor().getStateProvinceRegion());
    assertEquals("00100", responseBody.getData().getDebtor().getPostalCode());
    assertNull(responseBody.getData().getDebtor().getStreetName());
    assertNull(responseBody.getData().getDebtor().getCivicNumber());
    assertNull(responseBody.getData().getDebtor().getCountry());
    assertNull(responseBody.getData().getDebtor().getEMail());
    assertEquals(2, responseBody.getData().getTransferList().getTransfer().size());

    // in paGetPayment v2 there is the new 'richiestaMarcaDaBollo' field and it can be valued
    org.hamcrest.MatcherAssert.assertThat(
        responseBody.getData().getTransferList().getTransfer(),
        org.hamcrest.Matchers.contains(
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.nullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "IBAN", org.hamcrest.Matchers.is("IT0000000000000000000000000"))),
            org.hamcrest.Matchers.allOf(
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "richiestaMarcaDaBollo", org.hamcrest.Matchers.notNullValue()),
                org.hamcrest.Matchers.<CtTransferPAV2>hasProperty(
                    "IBAN", org.hamcrest.Matchers.nullValue()))));
  }

  @Test
  void paGetPaymentV2TestKONotFound() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaGetPaymentV2Request requestBody = PaGetPaymentReqMock.getMockV2();

    var e = Mockito.mock(FeignException.NotFound.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenThrow(e);

    try {
      // Test execution
      partnerService.paGetPaymentV2(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
    }
  }

  @Test
  void paGetPaymentV2TestKOGeneric() throws DatatypeConfigurationException, IOException {

    // Test preconditions
    PaGetPaymentV2Request requestBody = PaGetPaymentReqMock.getMockV2();

    var e = Mockito.mock(FeignException.FeignClientException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.getPaymentOption(anyString(), anyString())).thenThrow(e);

    try {
      // Test execution
      partnerService.paGetPaymentV2(requestBody, "GPD");
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @Test
  void paSendRTV2Test() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222231");

    when(factory.createPaSendRTV2Response()).thenReturn(factoryUtil.createPaSendRTV2Response());

    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/receiptPaymentOption.json", PaymentOptionModelResponse.class));

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception e) {
      log.info("Error during table creation", e);
    }

    // Test execution
    PaSendRTV2Response responseBody = pService.paSendRTV2(requestBody);

    // Test post condition
    assertThat(responseBody.getOutcome()).isEqualTo(StOutcome.OK);
    assertThat(responseBody.getFault()).isNull();
  }

  @Test
  void paSendRTV2TestKOConflict() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222232");

    var e = Mockito.mock(FeignException.Conflict.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRTV2(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_RECEIPT_DUPLICATA, ex.getError());
    }
  }

  @Test
  void paSendRTV2TestKOUnknown() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222232");

    var e = Mockito.mock(FeignException.NotFound.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRTV2(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_PAGAMENTO_SCONOSCIUTO, ex.getError());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "PO_UNPAID,11111111112222233",
    "PO_PARTIALLY_REPORTED,11111111112222237",
    "PO_REPORTED,11111111112222238"
  })
  void paSendRTV2TestKOStatus(String status, String iuv)
      throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2(iuv);

    PaymentOptionModelResponse paymentOption =
        MockUtil.readModelFromFile(
            "gpd/receiptPaymentOption.json", PaymentOptionModelResponse.class);
    paymentOption.setStatus(PaymentOptionStatus.valueOf(status));
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(paymentOption);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    try {
      // Test execution
      pService.paSendRTV2(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SEMANTICA, ex.getError());
    }
  }

  @Test
  void paSendRTV2TestKORetryableException() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222234");

    var e = Mockito.mock(RetryableException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRTV2(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @Test
  void paSendRTV2TestKOFeignException() throws DatatypeConfigurationException, IOException {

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
    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222235");

    var e = Mockito.mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRTV2(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SEMANTICA, ex.getError());
    }
  }

  @Test
  void paSendRTV2TestKO() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222236");

    var e = Mockito.mock(NullPointerException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", e);
    }

    try {
      // Test execution
      pService.paSendRTV2(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SYSTEM_ERROR, ex.getError());
    }
  }

  @Test
  void paSendRTV2ReceiptConflict() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTV2Request requestBody = PaSendRTReqMock.getMockV2("11111111112222239");

    when(factory.createPaSendRTV2Response()).thenReturn(factoryUtil.createPaSendRTV2Response());

    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/receiptPaymentOption.json", PaymentOptionModelResponse.class));

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception e) {
      log.info("Error during table creation", e);
    }

    // Test execution
    pService.paSendRTV2(requestBody);
    PartnerValidationException e =
        Assertions.assertThrows(
            PartnerValidationException.class, () -> pService.paSendRTV2(requestBody));

    // Test post condition
    assertEquals(
        "PAA_RECEIPT_DUPLICATA, L'id del pagamento ricevuto  e' duplicato", e.getMessage());
  }

  @Test
  void paSendRTReceiptConflict() throws DatatypeConfigurationException, IOException {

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

    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222240");

    when(factory.createPaSendRTRes()).thenReturn(factoryUtil.createPaSendRTRes());

    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenReturn(
            MockUtil.readModelFromFile(
                "gpd/receiptPaymentOption.json", PaymentOptionModelResponse.class));

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception e) {
      log.info("Error during table creation", e);
    }

    // Test execution
    pService.paSendRT(requestBody);
    PartnerValidationException e =
        Assertions.assertThrows(
            PartnerValidationException.class, () -> pService.paSendRT(requestBody));

    // Test post condition
    assertEquals(
        "PAA_RECEIPT_DUPLICATA, L'id del pagamento ricevuto  e' duplicato", e.getMessage());
  }

  @Test
  void paSendRTQueueInsertTest() throws DatatypeConfigurationException, IOException {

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
    // Test preconditions
    PaSendRTReq requestBody = PaSendRTReqMock.getMock("11111111112222225");

    var e = Mockito.mock(FeignException.class);
    lenient().when(e.getSuppressed()).thenReturn(new Throwable[0]);
    when(gpdClient.sendPaymentOptionReceipt(anyString(), anyString(), any(PaymentOptionModel.class)))
        .thenThrow(e);

    try {
      CloudStorageAccount cloudStorageAccount = CloudStorageAccount.parse(storageConnectionString);
      CloudTableClient cloudTableClient = cloudStorageAccount.createCloudTableClient();
      TableRequestOptions tableRequestOptions = new TableRequestOptions();
      tableRequestOptions.setRetryPolicyFactory(RetryNoRetry.getInstance());
      cloudTableClient.setDefaultRequestOptions(tableRequestOptions);
      CloudTable table = cloudTableClient.getTableReference("receiptsTable");
      table.createIfNotExists();
      CloudQueueClient cloudQueueClient = cloudStorageAccount.createCloudQueueClient();
      CloudQueue queue = cloudQueueClient.getQueueReference("testqueue");
      queue.createIfNotExists();
    } catch (Exception ex) {
      log.info("Error during table creation", ex);
    }

    try {
      // Test execution
      assertEquals(0, queueClientConfiguration().receiveMessages(10).stream().toList().size());
      pService.paSendRT(requestBody);
      fail();
    } catch (PartnerValidationException ex) {
      // Test post condition
      assertEquals(PaaErrorEnum.PAA_SEMANTICA, ex.getError());
      assertEquals(1, queueClientConfiguration().receiveMessages(10).stream().toList().size());
    }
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
