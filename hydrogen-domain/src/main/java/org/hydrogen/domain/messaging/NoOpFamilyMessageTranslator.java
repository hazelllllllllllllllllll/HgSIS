package org.hydrogen.domain.messaging;

import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;

/**
 * Default fail-closed {@link FamilyMessageTranslator} implementation used when automatic ZDR translation
 * is not configured or not enabled. Never calls an external service and always preserves the original
 * message untouched.
 */
public final class NoOpFamilyMessageTranslator implements FamilyMessageTranslator {

    @Override
    public boolean isZdrVerified() {
        return false;
    }

    @Override
    public TranslationProvider provider() {
        return TranslationProvider.NONE;
    }

    @Override
    public TranslationResult translate(TranslationRequest request) {
        return TranslationResult.notTranslated();
    }
}
