package org.hydrogen.payments;

import java.net.URI;
import java.time.Clock;
import org.hydrogen.payments.stripe.StripeCheckoutGatewayProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Production assembly wiring in {@code hydrogen-app} exposing {@link StripeCheckoutGatewayProvider}
 * as a {@link org.hydrogen.spi.payments.PaymentGatewayProvider} Spring bean so both
 * {@code FeeGatewayConfigService} and {@code CafeteriaAccountAndShiftService} auto-discover it
 * without introducing any direct dependency on {@code hydrogen-payments-stripe} inside
 * {@code hydrogen-domain} or {@code hydrogen-web}.
 */
@Configuration(proxyBeanMethods = false)
public class StripePaymentAppConfig {

    @Bean
    @ConditionalOnMissingBean(name = "stripeCheckoutGatewayProvider")
    public StripeCheckoutGatewayProvider stripeCheckoutGatewayProvider(
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            @Value("${hydrogen.payments.stripe.api-base-url:https://api.stripe.com}") String apiBaseUrl,
            @Value("${hydrogen.payments.stripe.allow-loopback-api-base:false}") boolean allowLoopbackApiBase) {
        URI baseUri = (apiBaseUrl == null || apiBaseUrl.isBlank())
                ? StripeCheckoutGatewayProvider.DEFAULT_API_BASE
                : URI.create(apiBaseUrl.trim());
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        ObjectMapper mapper = objectMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        return new StripeCheckoutGatewayProvider(baseUri, clock, mapper, allowLoopbackApiBase);
    }
}
