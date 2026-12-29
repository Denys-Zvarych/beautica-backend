package com.beautica.search.service;

import com.beautica.common.security.ReviewViewerSide;
import com.beautica.search.dto.LocationFilter;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.SalonSearchRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.context.expression.BeanFactoryResolver;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;

import java.lang.reflect.Method;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B590 (SRCH-34/35) — evaluates the REAL {@code @Cacheable} key SpEL of {@code searchMasters} / {@code searchSalons}
 * (browse and free-text share one expression; the split cache name only changes the cache, not the key) for the same
 * request under a real and a review viewer: the keys must differ, and two real viewers must share one key.
 */
@DisplayName("B590 — search cache keys carry the viewer side")
class SearchCacheKeyReviewSideTest {

    private static final Pageable PAGE = PageRequest.of(0, 20);

    private static Object key(String methodName, Class<?> requestType, Object request, boolean reviewViewer)
            throws Exception {
        Method method = SearchService.class.getMethod(methodName, requestType, Pageable.class);
        Cacheable cacheable = AnnotationUtils.findAnnotation(method, Cacheable.class);
        ReviewViewerSide side = mock(ReviewViewerSide.class);
        when(side.reviewViewer()).thenReturn(reviewViewer);
        BeanFactory beans = mock(BeanFactory.class);
        when(beans.getBean("reviewViewerSide")).thenReturn(side);
        StandardEvaluationContext ctx = new StandardEvaluationContext();
        ctx.setBeanResolver(new BeanFactoryResolver(beans));
        ctx.setVariable("request", request);
        ctx.setVariable("pageable", PAGE);
        Expression expression = new SpelExpressionParser().parseExpression(cacheable.key());
        return expression.getValue(ctx);
    }

    private static MasterSearchRequest masterRequest(String q) {
        return new MasterSearchRequest(new LocationFilter(UUID.fromString("11111111-1111-1111-1111-111111111111"), null),
                q, null, null, null, null, null, 0, 20, null, null, null);
    }

    private static SalonSearchRequest salonRequest(String q) {
        return new SalonSearchRequest(new LocationFilter(UUID.fromString("11111111-1111-1111-1111-111111111111"), null),
                q, null, null, null, null, null, 0, 20, null, null, null);
    }

    @Test
    @DisplayName("masters: browse and free-text keys differ between a real and a review viewer, equal between two real viewers")
    void should_splitMasterKeyBySide_when_sameRequest() throws Exception {
        for (String q : new String[] {null, "манікюр"}) {
            Object real = key("searchMasters", MasterSearchRequest.class, masterRequest(q), false);
            Object review = key("searchMasters", MasterSearchRequest.class, masterRequest(q), true);
            Object realAgain = key("searchMasters", MasterSearchRequest.class, masterRequest(q), false);

            assertThat(review).isNotEqualTo(real);
            assertThat(realAgain).isEqualTo(real);
        }
    }

    @Test
    @DisplayName("salons: browse and free-text keys differ between a real and a review viewer, equal between two real viewers")
    void should_splitSalonKeyBySide_when_sameRequest() throws Exception {
        for (String q : new String[] {null, "манікюр"}) {
            Object real = key("searchSalons", SalonSearchRequest.class, salonRequest(q), false);
            Object review = key("searchSalons", SalonSearchRequest.class, salonRequest(q), true);
            Object realAgain = key("searchSalons", SalonSearchRequest.class, salonRequest(q), false);

            assertThat(review).isNotEqualTo(real);
            assertThat(realAgain).isEqualTo(real);
        }
    }
}
