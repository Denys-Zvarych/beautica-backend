package com.beautica.config;

import org.springframework.boot.autoconfigure.web.servlet.WebMvcRegistrations;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.accept.ContentNegotiationManager;
import org.springframework.web.accept.FixedContentNegotiationStrategy;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;

/**
 * Phase 750 D4 — every {@code @ExceptionHandler} body is negotiated as JSON, whatever {@code Accept} says.
 *
 * <p>Without this a caller accepting only {@code text/html} makes the write of the error body fail: the original
 * exception escapes, is logged with a stack trace, and turns a 404 or 400 into a 500. Successful answers keep the
 * normal negotiation (a wrong {@code Accept} is still a 406), and handlers that render a view are not affected.
 */
@Configuration(proxyBeanMethods = false)
public class JsonErrorResponseConfig implements WebMvcRegistrations {

    @Override
    public ExceptionHandlerExceptionResolver getExceptionHandlerExceptionResolver() {
        return new JsonExceptionHandlerResolver();
    }

    private static final class JsonExceptionHandlerResolver extends ExceptionHandlerExceptionResolver {

        /** Spring MVC calls this setter itself with the shared manager, so the argument is deliberately ignored. */
        @Override
        public void setContentNegotiationManager(ContentNegotiationManager ignored) {
            super.setContentNegotiationManager(new ContentNegotiationManager(
                    new FixedContentNegotiationStrategy(MediaType.APPLICATION_JSON)));
        }
    }
}
