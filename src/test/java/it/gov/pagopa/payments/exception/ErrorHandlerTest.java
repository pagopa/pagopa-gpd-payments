package it.gov.pagopa.payments.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import it.gov.pagopa.payments.model.ProblemJson;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.context.request.WebRequest;

class ErrorHandlerTest {

  @Test
  void handleError() {
    HttpInputMessage inputMessage = Mockito.mock(HttpInputMessage.class);
    ErrorHandler eh = new ErrorHandler();
    ResponseEntity<Object> re =
        eh.handleHttpMessageNotReadable(
            new HttpMessageNotReadableException("error", inputMessage), null, null, null);
    assertEquals(HttpStatus.BAD_REQUEST, re.getStatusCode());

    re =
        eh.handleMissingServletRequestParameter(
            new MissingServletRequestParameterException("name", "type"), null, null, null);
    assertEquals(HttpStatus.BAD_REQUEST, re.getStatusCode());

    WebRequest request = Mockito.mock(WebRequest.class);
    AppException e = new AppException(AppError.RECEIPT_NOT_FOUND, "org", "iuv");
    ResponseEntity<ProblemJson> r = eh.handleAppException(e, request);
    assertEquals(HttpStatus.NOT_FOUND, r.getStatusCode());

    r = eh.handleGenericException(new Exception("generic error"), request);
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, r.getStatusCode());
  }

  @Test
  void handleReceiptNotFound() {
    ErrorHandler handler = new ErrorHandler();

    AppException exception =
        new AppException(AppError.RECEIPT_NOT_FOUND, "org", "iuv");

    ResponseEntity<ProblemJson> response =
        handler.handleAppException(exception, null);

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(404, response.getBody().getStatus());
    assertEquals("Not found the receipt", response.getBody().getTitle());
    assertEquals(
        "Not found a receipt for Organization Fiscal Code org and IUV iuv",
        response.getBody().getDetail());
  }

  @Test
  void handleReceiptStorageError() {
    ErrorHandler handler = new ErrorHandler();

    AppException exception = new AppException(AppError.DB_ERROR);

    ResponseEntity<ProblemJson> response =
        handler.handleAppException(exception, null);

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(503, response.getBody().getStatus());
    assertEquals("Internal DB error", response.getBody().getTitle());
    assertEquals(
        "Something went wrong in the DB operation",
        response.getBody().getDetail());
  }

  @Test
  void handleUnexpectedErrorWithoutExposingInternalDetails() {
    ErrorHandler handler = new ErrorHandler();

    RuntimeException exception =
        new RuntimeException("Storage error: cf=org, iuv=123456789");

    ResponseEntity<ProblemJson> response =
        handler.handleGenericException(exception, null);

    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(500, response.getBody().getStatus());
    assertEquals("INTERNAL SERVER ERROR", response.getBody().getTitle());
    assertEquals(
        "An unexpected error occurred.",
        response.getBody().getDetail());
  }
}
