package org.hydrogen.domain.messaging;

import java.util.Objects;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.spi.AiProvider;

/**
 * Pluggable translation port for two-way teacher–family messages ({@code V089}).
 *
 * <p><b>Zero Data Retention (ZDR) fail-closed contract:</b> Automatic translation runs ONLY when the district
 * property {@code hydrogen.messaging.translation.enabled=true} AND this translator reports
 * {@link #isZdrVerified()} {@code == true}. Whenever either condition is false, or source and target
 * languages match, callers store {@code original_body} verbatim with {@code translated_body = null} and
 * {@code translation_provider = 'none'}.
 */
public interface FamilyMessageTranslator {

    /** Input to {@link #translate(TranslationRequest)}. */
    record TranslationRequest(
            String text,
            MessagingLanguage sourceLanguage,
            MessagingLanguage targetLanguage) {

        public TranslationRequest {
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(sourceLanguage, "sourceLanguage");
            Objects.requireNonNull(targetLanguage, "targetLanguage");
        }
    }

    /** Output of {@link #translate(TranslationRequest)}. */
    record TranslationResult(
            boolean translated,
            MessagingLanguage targetLanguage,
            String translatedText,
            TranslationProvider provider) {

        public TranslationResult {
            Objects.requireNonNull(provider, "provider");
            if (translated) {
                Objects.requireNonNull(targetLanguage, "targetLanguage");
                if (translatedText == null || translatedText.isBlank()) {
                    throw new IllegalArgumentException("translatedText must be non-blank when translated is true");
                }
            }
        }

        public static TranslationResult notTranslated() {
            return new TranslationResult(false, null, null, TranslationProvider.NONE);
        }

        public static TranslationResult of(
                MessagingLanguage targetLanguage,
                String translatedText,
                TranslationProvider provider) {
            Objects.requireNonNull(targetLanguage, "targetLanguage");
            if (translatedText == null || translatedText.isBlank()) {
                return notTranslated();
            }
            TranslationProvider effectiveProvider =
                    (provider == null || provider == TranslationProvider.NONE)
                            ? TranslationProvider.PLUGGABLE
                            : provider;
            return new TranslationResult(true, targetLanguage, translatedText.trim(), effectiveProvider);
        }
    }

    /** True ONLY when this translator runs under a verified Zero Data Retention agreement. */
    boolean isZdrVerified();

    /** Provider tag persisted in {@code dbo.family_messages.translation_provider}. */
    TranslationProvider provider();

    /**
     * Translates {@code request.text()} from {@code sourceLanguage} to {@code targetLanguage}.
     * Must fail closed and return {@link TranslationResult#notTranslated()} when ZDR is not verified
     * or when source and target languages are identical.
     */
    TranslationResult translate(TranslationRequest request);

    /**
     * Evaluates the mandatory ZDR gate combining district enablement and {@link AiProvider.ZdrStatus#VERIFIED}.
     */
    static boolean isAiProviderZdrVerified(AiProvider aiProvider) {
        return aiProvider != null
                && aiProvider.zdrStatus() == AiProvider.ZdrStatus.VERIFIED
                && aiProvider.mayReceiveStudentData();
    }

    /**
     * Optional {@link AiProvider}-backed translator that enforces {@link AiProvider.ZdrStatus#VERIFIED}
     * fail-closed before ever invoking {@link AiProvider#complete(AiProvider.AiRequest)}.
     */
    final class AiProviderTranslator implements FamilyMessageTranslator {

        private static final int MAX_TRANSLATED_LENGTH = 4000;
        private final AiProvider aiProvider;
        private final TranslationProvider providerTag;

        public AiProviderTranslator(AiProvider aiProvider) {
            this(aiProvider, TranslationProvider.BEDROCK_ZDR);
        }

        public AiProviderTranslator(AiProvider aiProvider, TranslationProvider providerTag) {
            this.aiProvider = aiProvider;
            this.providerTag = providerTag == null || providerTag == TranslationProvider.NONE
                    ? TranslationProvider.BEDROCK_ZDR
                    : providerTag;
        }

        @Override
        public boolean isZdrVerified() {
            return FamilyMessageTranslator.isAiProviderZdrVerified(aiProvider);
        }

        @Override
        public TranslationProvider provider() {
            return isZdrVerified() ? providerTag : TranslationProvider.NONE;
        }

        @Override
        public TranslationResult translate(TranslationRequest request) {
            Objects.requireNonNull(request, "request");
            if (!isZdrVerified()
                    || request.sourceLanguage() == request.targetLanguage()
                    || request.text().isBlank()) {
                return TranslationResult.notTranslated();
            }
            String systemPrompt = "You are a precise K-12 school-to-family translator. "
                    + "Translate the user message faithfully from "
                    + request.sourceLanguage().displayName() + " (" + request.sourceLanguage().code() + ") "
                    + "to " + request.targetLanguage().displayName() + " (" + request.targetLanguage().code() + "). "
                    + "Preserve meaning, tone, dates, and numbers verbatim. Output only the translated text.";
            AiProvider.AiResponse response = aiProvider.complete(
                    new AiProvider.AiRequest(systemPrompt, request.text(), true));
            if (response == null || response.text() == null || response.text().isBlank()) {
                return TranslationResult.notTranslated();
            }
            String trimmed = response.text().trim();
            if (trimmed.length() > MAX_TRANSLATED_LENGTH) {
                trimmed = trimmed.substring(0, MAX_TRANSLATED_LENGTH);
            }
            return TranslationResult.of(request.targetLanguage(), trimmed, providerTag);
        }
    }
}
