package org.hydrogen.domain.messaging;

import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring Two-Way Teacher–Family Messaging and Weekly Digest domain services ({@code V089}).
 */
@Configuration(proxyBeanMethods = false)
public class MessagingDomainConfig {

    public static final String TRANSLATION_ENABLED_PROPERTY = "hydrogen.messaging.translation.enabled";

    @Bean
    @ConditionalOnMissingBean(FamilyMessageTranslator.class)
    public FamilyMessageTranslator familyMessageTranslator() {
        return new NoOpFamilyMessageTranslator();
    }

    @Bean
    public MessagingAccessService messagingAccessService(
            StudentScopeService studentScopeService,
            OutreachComplianceGuard complianceGuard,
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        return new MessagingAccessService(
                studentScopeService,
                complianceGuard,
                portalAccessProvider.getIfAvailable(PortalAccessService::new));
    }

    @Bean
    public FamilyDigestPreferenceService familyDigestPreferenceService(MessagingAccessService accessService) {
        return new FamilyDigestPreferenceService(accessService);
    }

    @Bean
    public FamilyMessagingService familyMessagingService(
            MessagingAccessService accessService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard,
            FamilyMessageTranslator translator,
            @Value("${hydrogen.messaging.translation.enabled:false}") boolean translationEnabled) {
        return new FamilyMessagingService(
                accessService, preferenceService, complianceGuard, translator, translationEnabled);
    }

    @Bean
    public WeeklyDigestTemplateRenderer weeklyDigestTemplateRenderer() {
        return new WeeklyDigestTemplateRenderer();
    }

    @Bean
    public WeeklyFamilyDigestService weeklyFamilyDigestService(
            MessagingAccessService accessService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard,
            WeeklyDigestTemplateRenderer templateRenderer) {
        return new WeeklyFamilyDigestService(accessService, preferenceService, complianceGuard, templateRenderer);
    }
}
