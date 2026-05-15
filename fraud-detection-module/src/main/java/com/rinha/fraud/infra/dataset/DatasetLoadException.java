package com.rinha.fraud.infra.dataset;

/**
 * Thrown when the dataset file is missing, corrupt, or has unexpected structure.
 * Propagates to Spring Boot startup causing container exit.
 */
public class DatasetLoadException extends RuntimeException {

    public DatasetLoadException(String message) {
        super(message);
    }

    public DatasetLoadException(String message, Throwable cause) {
        super(message, cause);
    }
}
