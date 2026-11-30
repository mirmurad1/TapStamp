package az.tapstamp.security.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

class MetricsTokenAuthorizationTest {

    @Test
    void grantsOnlyMatchingBearerToken() {
        AuthorizationManager<RequestAuthorizationContext> manager = MetricsTokenAuthorization.of("s3cret-token");

        assertThat(decide(manager, "Bearer s3cret-token")).isTrue();
        assertThat(decide(manager, "Bearer wrong")).isFalse();
        assertThat(decide(manager, "s3cret-token")).isFalse();
        assertThat(decide(manager, null)).isFalse();
    }

    @Test
    void emptyTokenDeniesEveryone() {
        AuthorizationManager<RequestAuthorizationContext> manager = MetricsTokenAuthorization.of("");

        assertThat(decide(manager, "Bearer ")).isFalse();
        assertThat(decide(manager, null)).isFalse();
    }

    private static boolean decide(AuthorizationManager<RequestAuthorizationContext> manager, String header) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        if (header != null) {
            request.addHeader("Authorization", header);
        }
        AuthorizationResult result = manager.authorize(() -> null, new RequestAuthorizationContext(request));
        return result != null && result.isGranted();
    }
}
