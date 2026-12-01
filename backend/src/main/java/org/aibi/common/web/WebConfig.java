package org.aibi.common.web;

import java.util.List;

import jakarta.servlet.DispatcherType;

import org.aibi.common.error.ErrorResponseWriter;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Servlet filters of the common web layer, in the order of 架构 §2.5.1, and the list parameter resolver. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RequestSizeProperties.class)
public class WebConfig implements WebMvcConfigurer {

    @Bean
    FilterRegistrationBean<RequestIdFilter> requestIdFilter() {
        FilterRegistrationBean<RequestIdFilter> registration = new FilterRegistrationBean<>(new RequestIdFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
        return registration;
    }

    /** ② after the request ID (so the 413 body carries it), before Spring Security (order -100). */
    @Bean
    FilterRegistrationBean<RequestSizeLimitFilter> requestSizeLimitFilter(RequestSizeProperties properties,
            ErrorResponseWriter errors) {
        FilterRegistrationBean<RequestSizeLimitFilter> registration = new FilterRegistrationBean<>(
                new RequestSizeLimitFilter(properties.maxRequestBytes(), errors));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setDispatcherTypes(DispatcherType.REQUEST);
        return registration;
    }

    /** Fails the start when a list endpoint's {@code @SortWhitelist} is missing or its default sort is wrong. */
    @Bean
    static SortWhitelistVerifier sortWhitelistVerifier(ListableBeanFactory beans) {
        return new SortWhitelistVerifier(beans);
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new PageQueryArgumentResolver());
    }
}
