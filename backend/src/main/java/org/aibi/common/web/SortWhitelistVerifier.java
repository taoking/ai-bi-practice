package org.aibi.common.web;

import java.util.Collection;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.MethodParameter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Checks every {@link PageQuery} parameter of every controller method once all beans exist, before the server
 * accepts requests (PR #59 review): a missing {@link SortWhitelist} or a {@code defaultSort} outside it stops
 * the start with an {@link IllegalStateException}, instead of a 500 on the first request without {@code sort}.
 */
public class SortWhitelistVerifier implements SmartInitializingSingleton {

    private final ListableBeanFactory beans;

    public SortWhitelistVerifier(ListableBeanFactory beans) {
        this.beans = beans;
    }

    @Override
    public void afterSingletonsInstantiated() {
        for (RequestMappingHandlerMapping mapping : beans.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
            verify(mapping.getHandlerMethods().values());
        }
    }

    static void verify(Collection<HandlerMethod> handlerMethods) {
        for (HandlerMethod handler : handlerMethods) {
            for (MethodParameter parameter : handler.getMethodParameters()) {
                if (PageQuery.class.equals(parameter.getParameterType())) {
                    PageQueryArgumentResolver.verify(parameter);
                }
            }
        }
    }
}
