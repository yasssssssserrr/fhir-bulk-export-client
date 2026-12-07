package de.ibourk.fhir.bulk;

/** Any failure talking to the authorization server or the bulk data server. */
public class BulkException extends RuntimeException {
    public BulkException(String message) {
        super(message);
    }

    public BulkException(String message, Throwable cause) {
        super(message, cause);
    }
}
