package dev.hooksmith.api.web;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errors are {@code {"error":"..."}} per SPEC.md §3.5, including validation failures. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Dtos.ErrorResponse> onValidation(MethodArgumentNotValidException e) {
        Map<String, String> fields = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors()
                .forEach(err -> fields.putIfAbsent(err.getField(), err.getDefaultMessage()));
        String message = fields.isEmpty()
                ? "invalid request"
                : fields.entrySet().stream()
                        .map(entry -> entry.getKey() + ": " + entry.getValue())
                        .reduce((a, b) -> a + "; " + b)
                        .orElse("invalid request");
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse(message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Dtos.ErrorResponse> onUnreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse("malformed JSON body"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Dtos.ErrorResponse> onIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse(e.getMessage()));
    }

    @ExceptionHandler(ApiErrors.NotFoundException.class)
    public ResponseEntity<Dtos.ErrorResponse> onNotFound(ApiErrors.NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new Dtos.ErrorResponse(e.getMessage()));
    }

    @ExceptionHandler(ApiErrors.BadRequestException.class)
    public ResponseEntity<Dtos.ErrorResponse> onBadRequest(ApiErrors.BadRequestException e) {
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse(e.getMessage()));
    }
}
