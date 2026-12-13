package org.hydrogen.web.audit;

import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Puts {@link AccessLogInterceptor} on every web request. It goes first, so a request that a later
 * interceptor refuses (not signed in, not allowed) is still logged.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class AccessLogWebConfig implements WebMvcConfigurer {

    private final AccessLogRepository repository;
    private final TenantPoolManager pools;

    public AccessLogWebConfig(AccessLogRepository repository, TenantPoolManager pools) {
        this.repository = repository;
        this.pools = pools;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AccessLogInterceptor(repository, pools)).order(Ordered.HIGHEST_PRECEDENCE);
    }
}
