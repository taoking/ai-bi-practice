package archfixture.report;

import org.springframework.expression.ExpressionParser;

/** Violates: report evaluates a formula with SpEL, which can call any method. */
public class SpelFormula {
    ExpressionParser parser;
}
