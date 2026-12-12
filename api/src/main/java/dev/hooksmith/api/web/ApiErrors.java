package dev.hooksmith.api.web;

/** Typed errors the api returns deliberately. Mapped to status codes by {@link ApiExceptionHandler}. */
public final class ApiErrors {

    private ApiErrors() {
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public static final class BadRequestException extends RuntimeException {
        public BadRequestException(String message) {
            super(message);
        }
    }
}
