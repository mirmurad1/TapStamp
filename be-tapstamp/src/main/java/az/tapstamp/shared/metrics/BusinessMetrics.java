package az.tapstamp.shared.metrics;

import io.micrometer.core.instrument.Metrics;
import org.jspecify.annotations.Nullable;

/**
 * Biznes sayğacları (Prometheus-a {@code /actuator/prometheus} ilə çıxır, Grafana-nın "Biznes" panelində görünür).
 * <p>
 * Sayğaclar Micrometer-in qlobal reyestrinə yazılır: Spring Boot öz reyestrini ona qoşur, testlərdə isə yazı
 * heç yerə getmir — ona görə servislərin konstruktoruna asılılıq əlavə etmək lazım olmur.
 * {@code tenant} etiketi şirkətin slug-ıdır (şirkət sayı az olduğu üçün etiket dəyərləri məhduddur).
 */
public final class BusinessMetrics {

    private static final String UNKNOWN = "unknown";

    private BusinessMetrics() {
    }

    /** NFC möhür cəhdi: {@code result} — {@code OK} və ya rədd səbəbinin xəta kodu (məs. STAMP_COOLDOWN_ACTIVE). */
    public static void stampClaim(@Nullable String tenant, String result) {
        Metrics.counter("tapstamp.stamp.claims", "tenant", orUnknown(tenant), "result", result).increment();
    }

    /** Hədiyyə kartı işçi tərəfindən istifadə olundu. */
    public static void giftCardRedeemed(@Nullable String tenant) {
        Metrics.counter("tapstamp.giftcard.redemptions", "tenant", orUnknown(tenant)).increment();
    }

    /** SMS göndərişi: {@code purpose} — OTP/CAMPAIGN, {@code status} — SENT/FAILED. */
    public static void sms(String purpose, String status) {
        Metrics.counter("tapstamp.sms.messages", "purpose", purpose, "status", status).increment();
    }

    private static String orUnknown(@Nullable String value) {
        return value == null || value.isBlank() ? UNKNOWN : value;
    }
}
