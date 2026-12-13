package org.hydrogen.ai.bedrock.budget;

/**
 * Thrown when a district's daily AI token or cost-cents cap would be exceeded.
 */
public final class BudgetExceededException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BudgetExceededException(String message) {
        super(message);
    }
}
