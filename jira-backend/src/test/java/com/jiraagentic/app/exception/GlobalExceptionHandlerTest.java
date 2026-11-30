package com.jiraagentic.app.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void unknownPathIs404Not500() {
        ResponseEntity<ErrorResponse> response =
                handler.handleGeneric(new NoResourceFoundException(HttpMethod.GET, "wp-login.php"));
        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void wrongMethodIs405Not500() {
        ResponseEntity<ErrorResponse> response =
                handler.handleGeneric(new HttpRequestMethodNotSupportedException("PUT"));
        assertThat(response.getStatusCode().value()).isEqualTo(405);
    }

    @Test
    void tooLargeUploadIs413WithTheLimit() {
        ResponseEntity<ErrorResponse> response =
                handler.handleUploadTooLarge(new MaxUploadSizeExceededException(-1));
        assertThat(response.getStatusCode().value()).isEqualTo(413);
        assertThat(response.getBody().message()).isEqualTo("File is larger than the 20 MB limit");
    }

    @Test
    void realFailuresStay500() {
        ResponseEntity<ErrorResponse> response = handler.handleGeneric(new Exception("disk full"));
        assertThat(response.getStatusCode().value()).isEqualTo(500);
    }
}
