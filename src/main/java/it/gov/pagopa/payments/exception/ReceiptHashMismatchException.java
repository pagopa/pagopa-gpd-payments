package it.gov.pagopa.payments.exception;

public class ReceiptHashMismatchException extends RuntimeException {
  public ReceiptHashMismatchException(String cf, String iuv) {
    super(
        "Receipt integrity check failed: SHA-256 hash of the Blob document "
        + "does not match the contentHash stored in the Table entity. "
        + "cf=" + cf + ", iuv=" + iuv);
  }
}