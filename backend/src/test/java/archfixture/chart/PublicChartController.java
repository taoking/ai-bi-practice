package archfixture.chart;

import archfixture.common.security.PublicEndpoint;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Violates rule 6: @PublicEndpoint outside auth. */
@RestController
public class PublicChartController {
    @PublicEndpoint
    @GetMapping("/public-charts")
    void list() {
    }
}
