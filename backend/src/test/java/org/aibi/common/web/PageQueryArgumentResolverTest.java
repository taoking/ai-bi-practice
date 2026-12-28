package org.aibi.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.util.List;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;

/** PRD §2.6 list parameters; openapi.yaml {@code components.parameters} Page, Size, Sort, Q. */
class PageQueryArgumentResolverTest {

    enum Sort implements SortField {
        NAME("name", "name"), CREATED_AT("createdAt", "created_at"), UPDATED_AT("updatedAt", "updated_at");

        private final String apiName;
        private final String column;

        Sort(String apiName, String column) {
            this.apiName = apiName;
            this.column = column;
        }

        @Override
        public String apiName() {
            return apiName;
        }

        @Override
        public String column() {
            return column;
        }
    }

    enum NoUpdatedAt implements SortField {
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

    @SuppressWarnings("unused")
    static class Endpoints {
        void list(@SortWhitelist(Sort.class) PageQuery query) {
        }

        void nameFirst(@SortWhitelist(value = Sort.class, defaultSort = "name,asc") PageQuery query) {
        }

        void fixed(@SortWhitelist(value = Sort.class, defaultSort = "name,asc", fixed = true, defaultSize = 50)
                PageQuery query) {
        }

        void badDefaultSize(@SortWhitelist(value = Sort.class, defaultSize = 101) PageQuery query) {
        }

        void badDefault(@SortWhitelist(NoUpdatedAt.class) PageQuery query) {
        }

        void noWhitelist(PageQuery query) {
        }
    }

    private final PageQueryArgumentResolver resolver = new PageQueryArgumentResolver();

    @Test
    void defaultsWhenNothingIsGiven() throws Exception {
        PageQuery query = resolve("list", new MockHttpServletRequest());

        assertThat(query.page()).isEqualTo(1);
        assertThat(query.size()).isEqualTo(20);
        assertThat(query.sort()).isEqualTo(new PageQuery.Sort(Sort.UPDATED_AT, PageQuery.Direction.DESC));
        assertThat(query.q()).isNull();
        assertThat(query.offset()).isZero();
    }

    @Test
    void emptyParametersCountAsAbsent() throws Exception {
        PageQuery query = resolve("list", request("page", "", "size", " ", "sort", "", "q", "   "));

        assertThat(query).isEqualTo(resolve("list", new MockHttpServletRequest()));
    }

    @Test
    void parsesAllParameters() throws Exception {
        PageQuery query = resolve("list", request("page", "3", "size", "100", "sort", "name,asc", "q", "  销售 50% "));

        assertThat(query.page()).isEqualTo(3);
        assertThat(query.size()).isEqualTo(100);
        assertThat(query.offset()).isEqualTo(200);
        assertThat(query.sort()).isEqualTo(new PageQuery.Sort(Sort.NAME, PageQuery.Direction.ASC));
        assertThat(query.q()).isEqualTo("销售 50%");
    }

    @Test
    void customDefaultSort() throws Exception {
        assertThat(resolve("nameFirst", new MockHttpServletRequest()).sort())
                .isEqualTo(new PageQuery.Sort(Sort.NAME, PageQuery.Direction.ASC));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "name,desc", "createdAt,desc", "owner,asc", "garbage"})
    void fixedOrderIgnoresSort(String sort) throws Exception {
        PageQuery query = resolve("fixed", request("sort", sort));

        assertThat(query.sort()).isEqualTo(new PageQuery.Sort(Sort.NAME, PageQuery.Direction.ASC));
        assertThat(query.size()).isEqualTo(50);
        assertThat(resolve("fixed", request("size", "7")).size()).isEqualTo(7);
    }

    @Test
    void offsetDoesNotOverflow() throws Exception {
        PageQuery query = resolve("list", request("page", Integer.toString(Integer.MAX_VALUE), "size", "100"));

        assertThat(query.offset()).isEqualTo((Integer.MAX_VALUE - 1L) * 100);
    }

    @ParameterizedTest
    @CsvSource({
        "page, 0, RANGE",
        "page, -1, RANGE",
        "page, 2147483648, RANGE",
        "page, abc, INVALID_VALUE",
        "page, 1.5, INVALID_VALUE",
        "size, 0, RANGE",
        "size, 101, RANGE",
        "size, x, INVALID_VALUE",
        "sort, name, PATTERN",
        "sort, 'name,ASC', PATTERN",
        "sort, 'name,up', PATTERN",
        "sort, 'created_at,asc', PATTERN",
        "sort, 'name;drop,asc', PATTERN",
        "sort, 'owner,asc', INVALID_VALUE",
        "sort, 'Name,asc', INVALID_VALUE",
    })
    void invalidParameterIsValidationFailed(String name, String value, String code) {
        assertThat(errors(request(name, value))).containsExactly(name + ":" + code);
    }

    @Test
    void searchTextLongerThan64CharactersIsRejected() throws Exception {
        assertThat(errors(request("q", "a".repeat(65)))).containsExactly("q:SIZE");
        // 64 characters after stripping, counted as code points (emoji are two chars each).
        assertThat(resolve("list", request("q", "  " + "😀".repeat(64) + "  ")).q()).hasSize(128);
    }

    @Test
    void nulCharacterInSearchIsRejected() {
        assertThat(errors(request("q", "a\u0000b"))).containsExactly("q:INVALID_VALUE");
    }

    @Test
    void allProblemsAreReportedTogetherWithChineseMessages() {
        ValidationFailedException failure = failure(request("page", "0", "size", "500", "sort", "owner,desc", "q", "x".repeat(70)));

        assertThat(failure.fieldErrors()).extracting(FieldErrorItem::field).containsExactly("page", "size", "sort", "q");
        assertThat(failure.fieldErrors()).allSatisfy(e -> assertThat(e.message()).containsPattern("\\p{IsHan}"));
        assertThat(failure.fieldErrors().get(2).message()).contains("name", "createdAt", "updatedAt");
    }

    @Test
    void missingWhitelistIsAProgrammingError() {
        assertThatThrownBy(() -> resolve("noWhitelist", new MockHttpServletRequest()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("@SortWhitelist");
    }

    @Test
    void defaultSortOutsideTheWhitelistIsAProgrammingError() {
        assertThatThrownBy(() -> resolve("badDefault", new MockHttpServletRequest()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("updatedAt,desc");
    }

    @Test
    void defaultSizeOutOfRangeIsAProgrammingError() {
        assertThatThrownBy(() -> resolve("badDefaultSize", new MockHttpServletRequest()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("defaultSize 101");
    }

    @Test
    void supportsOnlyPageQueryParameters() throws Exception {
        assertThat(resolver.supportsParameter(parameter("list"))).isTrue();
        Method other = Object.class.getMethod("equals", Object.class);
        assertThat(resolver.supportsParameter(new MethodParameter(other, 0))).isFalse();
    }

    private List<String> errors(MockHttpServletRequest request) {
        return failure(request).fieldErrors().stream().map(e -> e.field() + ":" + e.code()).toList();
    }

    private ValidationFailedException failure(MockHttpServletRequest request) {
        try {
            resolve("list", request);
        } catch (ValidationFailedException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("expected ValidationFailedException");
    }

    private PageQuery resolve(String method, MockHttpServletRequest request) throws Exception {
        return resolver.resolveArgument(parameter(method), null, new ServletWebRequest(request), null);
    }

    private static MethodParameter parameter(String method) throws NoSuchMethodException {
        return new MethodParameter(Endpoints.class.getDeclaredMethod(method, PageQuery.class), 0);
    }

    private static MockHttpServletRequest request(String... nameValues) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        for (int i = 0; i < nameValues.length; i += 2) {
            request.addParameter(nameValues[i], nameValues[i + 1]);
        }
        return request;
    }
}
