package archfixture.chart;

import archfixture.common.security.AnyRole;
import archfixture.query.QueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Violates rule 7: a controller using a repository. Using QueryService is allowed. */
@RestController
public class ChartController {
    ChartRepository charts;
    QueryService queries;

    @AnyRole
    @GetMapping("/charts")
    void list() {
    }
}
