package org.aibi.report.formula;

/** A formula that cannot be read. The message is for the user: where and what, without a word of the formula itself. */
public class FormulaSyntaxException extends RuntimeException {

    FormulaSyntaxException(String message) {
        super(message);
    }
}
