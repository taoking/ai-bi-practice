package org.aibi.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** PR #59 review: a wrong {@code @SortWhitelist} fails the start, not the first request. */
class SortWhitelistVerifierTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withUserConfiguration(MvcConfig.class);

    @Test
    void validWhitelistsStart() {
        runner.withUserConfiguration(GoodController.class).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void defaultSortOutsideTheWhitelistFailsTheStart() {
        runner.withUserConfiguration(BadDefaultController.class).run(context -> assertThat(context).hasFailed()
                .getFailure().isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("updatedAt,desc").hasMessageContaining("BadDefaultController"));
    }

    @Test
    void missingWhitelistFailsTheStart() {
        runner.withUserConfiguration(NoWhitelistController.class).run(context -> assertThat(context).hasFailed()
                .getFailure().isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("@SortWhitelist"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class MvcConfig {

        @Bean
        static SortWhitelistVerifier sortWhitelistVerifier(org.springframework.beans.factory.ListableBeanFactory beans) {
            return new SortWhitelistVerifier(beans);
        }
    }

    enum NameOnly implements SortField {
        NAME;

        @Override
        public String apiName() {
            return "name";
        }

        @Override
        public String column() {
            return "name";
        }
    }

    @RestController
    static class GoodController {

        @GetMapping("/good")
        String list(@SortWhitelist(value = NameOnly.class, defaultSort = "name,asc") PageQuery query) {
            return "";
        }
    }

    @RestController
    static class BadDefaultController {

        @GetMapping("/bad")
        String list(@SortWhitelist(NameOnly.class) PageQuery query) {
            return "";
        }
    }

    @RestController
    static class NoWhitelistController {

        @GetMapping("/none")
        String list(PageQuery query) {
            return "";
        }
    }
}
