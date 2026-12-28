package com.beautica.contract;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.PointcutAdvisor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.security.Principal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Phase 703 — the access probe. A request carrying {@link #PROBE_HEADER} that got through the whole filter chain is
 * stopped before argument binding and the controller body, so nothing runs and no data changes. The probe then runs
 * the Spring Security method interceptors actually installed on the controller bean (and nothing else), so the answer
 * comes from security alone: a controller's or service's own 401/403 can never be produced.
 *
 * <p>The interceptors run twice (D4): with the real ownership check, then with the {@code authz} bean answering true,
 * so a role list behind an ownership check is recorded too.
 *
 * <p>Every {@code authz} check the two runs ask is also reported with what it was given, so a dropped, replaced or
 * re-ordered check shows even when the answers do not change. The list is the one the answering-true run asked, as
 * {@code A(x),B(y)}. When the real run asked a different one it follows as {@code ;real=A(x)}: an {@code and} chain
 * stops at the first false check in the real run, an {@code or} chain at the first true one in the other, so swapping
 * the two operators changes the text. Values are reported as the name of the path variable or body field they were
 * sent as; a value the probe did not send reads {@code ?Type}.
 */
@TestConfiguration(proxyBeanMethods = false)
class AccessProbeConfig {

    static final String PROBE_HEADER = "X-Access-Probe";
    static final String VERDICT_HEADER = "X-Access-Verdict";
    static final String ROUTE_HEADER = "X-Access-Route";
    static final String OWNED_VERDICT_HEADER = "X-Access-Verdict-Owned";
    static final String CHECKS_HEADER = "X-Access-Checks";
    static final String STUB_FAILURE = "stub-failure:";

    /** Set only while the second verdict runs; everywhere else the {@code authz} bean behaves as in production. */
    private static final ThreadLocal<Boolean> OWNERSHIP_GRANTED = new ThreadLocal<>();

    /** Set while a probe runs: what was sent under which name, and the checks asked so far. */
    private static final ThreadLocal<Recording> RECORDING = new ThreadLocal<>();

    private record Recording(Map<Object, String> sent, Set<String> granted, Set<String> real) {
        private String checks() {
            String asked = String.join(",", granted);
            return List.copyOf(granted).equals(List.copyOf(real))
                    ? asked : asked + ";real=" + String.join(",", real);
        }
    }

    @Bean
    static BeanPostProcessor grantableAuthz() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!"authz".equals(beanName)) {
                    return bean;
                }
                ProxyFactory factory = new ProxyFactory(bean);
                factory.setProxyTargetClass(true);
                factory.addAdvice((MethodInterceptor) AccessProbeConfig::answerAuthz);
                return factory.getProxy();
            }
        };
    }

    private static Object answerAuthz(MethodInvocation invocation) throws Throwable {
        Class<?> returned = invocation.getMethod().getReturnType();
        if (returned != boolean.class && returned != Boolean.class) {
            return invocation.proceed();
        }
        record(invocation);
        if (OWNERSHIP_GRANTED.get() == null) {
            return invocation.proceed();
        }
        if (Arrays.stream(invocation.getArguments()).anyMatch(Objects::isNull)) {
            throw new NullAuthzArgument("authz." + invocation.getMethod().getName() + " got a null argument");
        }
        return true;
    }

    private static void record(MethodInvocation invocation) {
        Recording recording = RECORDING.get();
        if (recording == null) {
            return;
        }
        String given = Arrays.stream(invocation.getArguments())
                .filter(argument -> !(argument instanceof Authentication))
                .map(argument -> argument == null ? "null"
                        : recording.sent().getOrDefault(argument, "?" + argument.getClass().getSimpleName()))
                .collect(Collectors.joining(","));
        (OWNERSHIP_GRANTED.get() == null ? recording.real() : recording.granted()).add(invocation.getMethod().getName() + "(" + given + ")");
    }

    /** A security expression handed {@code authz} a null, e.g. a misspelt {@code #salonId}. Never a verdict. */
    private static final class NullAuthzArgument extends IllegalStateException {
        private NullAuthzArgument(String message) {
            super(message);
        }
    }

    @Bean
    WebMvcConfigurer accessProbeConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new Probe()).order(Ordered.HIGHEST_PRECEDENCE);
            }
        };
    }

    private static final class Probe implements HandlerInterceptor {

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                throws Exception {
            if (request.getHeader(PROBE_HEADER) == null || !(handler instanceof HandlerMethod handlerMethod)) {
                return true;
            }
            response.setHeader(ROUTE_HEADER,
                    String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)));
            HandlerMethod resolved = handlerMethod.createWithResolvedBean();
            Map<Object, String> sent = new HashMap<>();
            Object[] arguments = arguments(resolved, request,
                    SecurityContextHolder.getContext().getAuthentication(), sent);
            Recording recording = new Recording(sent, new LinkedHashSet<>(), new LinkedHashSet<>());
            RECORDING.set(recording);
            try {
                OWNERSHIP_GRANTED.set(Boolean.TRUE);
                response.setHeader(OWNED_VERDICT_HEADER, verdict(resolved, arguments));
                OWNERSHIP_GRANTED.remove();
                response.setHeader(VERDICT_HEADER, verdict(resolved, arguments));
            } finally {
                OWNERSHIP_GRANTED.remove();
                RECORDING.remove();
            }
            response.setHeader(CHECKS_HEADER, recording.checks());
            response.setStatus(HttpServletResponse.SC_OK);
            return false;
        }

        private static String verdict(HandlerMethod handler, Object[] arguments) {
            if (!(handler.getBean() instanceof Advised advised)) {
                return "open";
            }
            Class<?> target = AopUtils.getTargetClass(handler.getBean());
            Method method = AopUtils.getMostSpecificMethod(handler.getMethod(), target);
            List<MethodInterceptor> chain = Arrays.stream(advised.getAdvisors())
                    .filter(PointcutAdvisor.class::isInstance).map(PointcutAdvisor.class::cast)
                    .filter(a -> a.getAdvice().getClass().getName().startsWith("org.springframework.security."))
                    .filter(a -> a.getPointcut().getClassFilter().matches(target)
                            && a.getPointcut().getMethodMatcher().matches(method, target))
                    .map(a -> (MethodInterceptor) a.getAdvice())
                    .toList();
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            try {
                new Invocation(handler.getBean(), method, arguments, chain)
                        .proceed();
                return "open";
            } catch (AccessDeniedException denied) {
                boolean signedIn = authentication != null && authentication.getDetails() instanceof UUID;
                return signedIn ? "403@method" : "401@method";
            } catch (NullAuthzArgument lost) {
                return STUB_FAILURE + lost.getMessage();
            } catch (Throwable failure) {
                return "error:" + failure.getClass().getSimpleName();
            }
        }

        /** Stand-ins for the arguments a security expression may read: the sent ids, the caller, nothing else. */
        private static Object[] arguments(HandlerMethod handler, HttpServletRequest request,
                                          Authentication authentication, Map<Object, String> sent) {
            @SuppressWarnings("unchecked")
            Map<String, String> variables =
                    (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            return Arrays.stream(handler.getMethodParameters())
                    .map(parameter -> argument(parameter, variables, authentication, sent))
                    .toArray();
        }

        private static Object argument(MethodParameter parameter, Map<String, String> variables,
                                       Authentication authentication, Map<Object, String> sent) {
            Class<?> type = parameter.getParameterType();
            if (Principal.class.isAssignableFrom(type)) {
                return authentication;
            }
            if (parameter.hasParameterAnnotation(AuthenticationPrincipal.class)) {
                return authentication == null ? null : authentication.getPrincipal();
            }
            if (type.isPrimitive()) {
                return java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(type, 1), 0);
            }
            parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
            String name = parameter.getParameterName();
            PathVariable path = parameter.getParameterAnnotation(PathVariable.class);
            String variable = path == null || path.value().isEmpty() ? name : path.value();
            String value = path == null || variables == null ? null : variables.get(variable);
            if (type == UUID.class) {
                UUID id = value == null ? UUID.randomUUID() : UUID.fromString(value);
                sent.put(id, value == null ? name : variable);
                return id;
            }
            if (type == String.class) {
                if (value != null) {
                    sent.put(value, variable);
                }
                return value;
            }
            return type.isRecord() ? record(type, name, sent) : null;
        }

        private static Object record(Class<?> type, String name, Map<Object, String> sent) {
            try {
                RecordComponent[] components = type.getRecordComponents();
                Class<?>[] types = Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
                Object[] values = new Object[components.length];
                for (int i = 0; i < components.length; i++) {
                    if (types[i] == UUID.class) {
                        values[i] = UUID.randomUUID();
                        sent.put(values[i], name + "." + components[i].getName());
                    } else if (types[i].isPrimitive()) {
                        values[i] = java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(types[i], 1), 0);
                    }
                }
                var constructor = type.getDeclaredConstructor(types);
                constructor.setAccessible(true);
                return constructor.newInstance(values);
            } catch (ReflectiveOperationException refused) {
                return null;
            }
        }
    }

    private static final class Invocation implements MethodInvocation {

        private final Object bean;
        private final Method method;
        private final Object[] arguments;
        private final List<MethodInterceptor> chain;
        private int next;

        private Invocation(Object bean, Method method, Object[] arguments, List<MethodInterceptor> chain) {
            this.bean = bean;
            this.method = method;
            this.arguments = arguments;
            this.chain = chain;
        }

        @Override
        public Object proceed() throws Throwable {
            return next < chain.size() ? chain.get(next++).invoke(this) : null;
        }

        @Override
        public Method getMethod() {
            return method;
        }

        @Override
        public Object[] getArguments() {
            return arguments;
        }

        @Override
        public Object getThis() {
            try {
                return ((Advised) bean).getTargetSource().getTarget();
            } catch (Exception unavailable) {
                throw new IllegalStateException(unavailable);
            }
        }

        @Override
        public AccessibleObject getStaticPart() {
            return method;
        }
    }
}
