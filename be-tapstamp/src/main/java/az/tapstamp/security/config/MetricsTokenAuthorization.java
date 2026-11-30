package az.tapstamp.security.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.http.HttpHeaders;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

/**
 * {@code /actuator/prometheus} üçün giriş qaydası: sorğuda {@code Authorization: Bearer <APP_METRICS_TOKEN>} olmalıdır.
 * Token boşdursa endpoint heç kimə açılmır. Müqayisə sabit vaxtda aparılır (timing hücumuna qarşı).
 */
final class MetricsTokenAuthorization {

    private static final String PREFIX = "Bearer ";

    private MetricsTokenAuthorization() {
    }

    static AuthorizationManager<RequestAuthorizationContext> of(String token) {
        byte[] expected = token == null ? new byte[0] : token.strip().getBytes(StandardCharsets.UTF_8);
        return (authentication, context) -> {
            String header = context.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
            boolean granted = expected.length > 0 && header != null && header.startsWith(PREFIX)
                    && MessageDigest.isEqual(expected, header.substring(PREFIX.length()).strip()
                            .getBytes(StandardCharsets.UTF_8));
            return new AuthorizationDecision(granted);
        };
    }
}
