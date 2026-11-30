package archfixture.common;

import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Allowed: the error controller is exempt from the role annotation rule. */
@RestController
public class FixtureErrorController implements ErrorController {
    @RequestMapping("/error")
    void error() {
    }
}
