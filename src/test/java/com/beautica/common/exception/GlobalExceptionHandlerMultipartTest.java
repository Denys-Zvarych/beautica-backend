package com.beautica.common.exception;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("GlobalExceptionHandler — multipart failures (phase 615, MED-43)")
class GlobalExceptionHandlerMultipartTest {

    @RestController
    static class ThrowingController {
        @GetMapping("/malformed")
        void malformed() { throw new MultipartException("Failed to parse multipart servlet request"); }

        @GetMapping("/too-big")
        void tooBig() { throw new MaxUploadSizeExceededException(5L * 1024 * 1024); }

        @GetMapping("/missing")
        void missing() throws MissingServletRequestPartException { throw new MissingServletRequestPartException("file"); }
    }

    private MockMvc mvc;
    private ListAppender<ILoggingEvent> logs;
    private Logger handlerLog;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ThrowingController())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        handlerLog = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        logs = new ListAppender<>();
        logs.start();
        handlerLog.addAppender(logs);
        handlerLog.setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        handlerLog.detachAppender(logs);
    }

    @Test
    void should_return400MalformedMultipart_when_multipartExceptionThrown() throws Exception {
        mvc.perform(get("/malformed"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data.code").value("MALFORMED_MULTIPART"))
                .andExpect(jsonPath("$.message").value("Malformed multipart request"));

        assertThat(logs.list).hasSize(1);
        assertThat(logs.list.get(0).getLevel()).isEqualTo(Level.DEBUG);
        assertThat(logs.list.get(0).getThrowableProxy()).isNull();
    }

    @Test
    void should_return413_when_maxUploadSizeExceeded_notTheMultipartHandler() throws Exception {
        mvc.perform(get("/too-big"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.message").value("Upload exceeds the maximum allowed size"));
    }

    @Test
    void should_return400RequiredPart_when_filePartMissing() throws Exception {
        mvc.perform(get("/missing"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Required file part is missing"));
    }
}
