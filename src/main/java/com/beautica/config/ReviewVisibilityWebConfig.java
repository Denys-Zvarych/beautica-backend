package com.beautica.config;

import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.common.security.ReviewViewerSide;
import com.beautica.common.security.ReviewVisibilityInterceptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * B590 — registers {@link ReviewVisibilityInterceptor} on the public read / link routes. The registry and the viewer-side
 * resolver are looked up through {@link ObjectProvider}s: {@code @WebMvcTest} slices (which load every
 * {@code WebMvcConfigurer} but none of the registry's beans) simply register nothing, so no existing controller slice
 * needs a new mock.
 */
@Configuration
public class ReviewVisibilityWebConfig implements WebMvcConfigurer {

    private final ObjectProvider<ReviewAccountRegistry> registry;
    private final ObjectProvider<ReviewViewerSide> viewerSide;

    public ReviewVisibilityWebConfig(ObjectProvider<ReviewAccountRegistry> registry,
                                     ObjectProvider<ReviewViewerSide> viewerSide) {
        this.registry = registry;
        this.viewerSide = viewerSide;
    }

    @Override
    public void addInterceptors(InterceptorRegistry interceptors) {
        ReviewAccountRegistry accounts = registry.getIfAvailable();
        ReviewViewerSide side = viewerSide.getIfAvailable();
        if (accounts != null && side != null) {
            interceptors.addInterceptor(new ReviewVisibilityInterceptor(accounts, side))
                    .addPathPatterns("/api/v1/masters/**", "/api/v1/salons/**", "/api/v1/book/**");
        }
    }
}
