package az.tapstamp.platform.api;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import az.tapstamp.audit.AuditLogQuery;
import az.tapstamp.onboarding.SetupService;
import az.tapstamp.plan.Plan;
import az.tapstamp.platform.service.PlatformTenantService;
import az.tapstamp.security.admin.AdminPrincipal;
import az.tapstamp.shared.error.ApiException;
import az.tapstamp.shared.error.ErrorCode;
import az.tapstamp.shared.i18n.Language;
import az.tapstamp.shared.i18n.LocalizedText;
import az.tapstamp.shared.paging.PageQuery;
import az.tapstamp.shared.paging.PageResult;
import az.tapstamp.tenancy.TenantStatus;
import az.tapstamp.tenancy.provisioning.ProvisionTenantCommand;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Platforma paneli: şirkətlərin (tenant-ların) idarə olunması. Yalnız platforma domenində, SUPER_ADMIN üçün. */
@RestController
@RequestMapping("/api/v1/platform/tenants")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@Tag(name = "Platforma: şirkətlər")
public class PlatformTenantController {

    private final PlatformTenantService tenants;

    public PlatformTenantController(PlatformTenantService tenants) {
        this.tenants = tenants;
    }

    public record TenantResponse(UUID id, String slug, LocalizedText displayName, String status, String defaultLanguage,
                                 String timezone, String primaryDomain, List<String> domains,
                                 @Schema(description = "Paket: BASIC, STANDARD, PREMIUM") String plan,
                                 @Schema(description = "TRIAL (sınaq) və ya ACTIVE (ödənişli)") String planStatus,
                                 Instant trialEndsAt,
                                 @Schema(description = "Sınaq bitib — xidmət dayandırılıb") boolean planExpired) {

        static TenantResponse from(PlatformTenantService.TenantSummary summary) {
            return new TenantResponse(summary.id(), summary.slug(), summary.displayName(), summary.status().name(),
                    summary.defaultLanguage().tag(), summary.timezone(), summary.primaryDomain(), summary.domains(),
                    summary.subscription().plan().name(), summary.subscription().status().name(),
                    summary.subscription().trialEndsAt(), summary.planExpired());
        }
    }

    public record ProvisionRequest(
            @Schema(description = "Texniki ad (baza adında istifadə olunur): kiçik latın hərfləri, rəqəm, alt xətt")
            @NotBlank @Pattern(regexp = "^[a-z][a-z0-9_]{1,30}$") String slug,
            @NotNull @Valid LocalizedText displayName,
            @Schema(description = "Şirkətin öz domeni, məs. bonus.mockcoffee.az")
            @NotBlank @Size(max = 253) @Pattern(regexp = "^[a-z0-9-]+(\\.[a-z0-9-]+)+$") String primaryDomain,
            @NotBlank @Pattern(regexp = "az|en|ru") String defaultLanguage,
            @NotBlank @Size(max = 64) String timezone,
            @Schema(description = "Paket — şirkət onun 30 günlük sınağı ilə başlayır (standart PREMIUM)") Plan plan) {
    }

    public record TenantStatusRequest(@NotNull @Pattern(regexp = "ACTIVE|SUSPENDED") String status) {
    }

    public record OwnerInvitationRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "az|en|ru") String language) {
    }

    public record OwnerInvitationResponse(UUID id, String email, Instant expiresAt) {
    }

    public record OwnerResponse(UUID id, String email, String displayName, String status, boolean totpEnabled,
                                Instant lastLoginAt) {
    }

    public record StatsResponse(int branches,
                                @Schema(description = "Silinməmiş bütün müştərilər (aktiv və bloklanmış)") long totalCustomers,
                                long activeCustomers, int activeStaff,
                                @Schema(description = "Ən azı bir hədiyyəsini götürmüş müştərilər") long rewardedCustomers,
                                @Schema(description = "Təqdim olunmuş (kassada istifadə edilmiş) hədiyyələr") long redeemedRewards) {
    }

    public record OverviewResponse(int tenants, int active, int suspended,
                                   @Schema(description = "Sınağın bitməsinə 7 gün və ya az qalıb") int trialEndingSoon,
                                   @Schema(description = "Sınaq bitib, ödəniş qeyd olunmayıb") int expired,
                                   long totalCustomers,
                                   @Schema(description = "Şirkətin id-si → müştəri sayı (bazası əlçatan olanlar)") Map<UUID, Long> customersByTenant) {
    }

    @GetMapping
    @Operation(summary = "Bütün şirkətlər", description = "`q` — ad, texniki ad və ya domen üzrə axtarış; `status` — ACTIVE, SUSPENDED və s.; səhifə `page` (0-dan), `size` (5, 10, 20, 50).")
    PageResult<TenantResponse> list(@RequestParam(required = false) String q,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = PageQuery.DEFAULT_SIZE_PARAM) int size) {
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        List<PlatformTenantService.TenantSummary> matches = tenants.list().stream()
                .filter(t -> status == null || status.isBlank() || t.status().name().equals(status))
                .filter(t -> needle.isEmpty() || matches(t, needle))
                .toList();
        return PageQuery.of(page, size).slice(matches).map(TenantResponse::from);
    }

    private static boolean matches(PlatformTenantService.TenantSummary tenant, String needle) {
        LocalizedText name = tenant.displayName();
        return Stream.concat(Stream.of(tenant.slug(), name.az(), name.en(), name.ru()), tenant.domains().stream())
                .anyMatch(value -> value != null && value.toLowerCase(Locale.ROOT).contains(needle));
    }

    @GetMapping("/overview")
    @Operation(summary = "Platformanın ümumi göstəriciləri", description = "Şirkət sayları və hər şirkətin müştəri sayı.")
    OverviewResponse overview() {
        var o = tenants.overview();
        return new OverviewResponse(o.tenants(), o.active(), o.suspended(), o.trialEndingSoon(), o.expired(),
                o.totalCustomers(), o.customersByTenant());
    }

    @GetMapping("/{tenantId}")
    @Operation(summary = "Şirkət haqqında məlumat")
    TenantResponse get(@PathVariable UUID tenantId) {
        return TenantResponse.from(tenants.get(tenantId));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Yeni şirkət yaratmaq", description = """
            Ayrıca baza və DB rolları yaradılır, miqrasiyalar işə salınır. Step-up tələb edir. \
            Prod-da standart olaraq söndürülüb (`APP_PROVISIONING_ENABLED`) — onda `PROVISIONING_DISABLED`.""")
    TenantResponse provision(@Valid @RequestBody ProvisionRequest request, @AuthenticationPrincipal AdminPrincipal principal) {
        ProvisionTenantCommand command = new ProvisionTenantCommand(request.slug(), request.displayName(),
                request.primaryDomain(), Language.fromTag(request.defaultLanguage()).orElse(Language.DEFAULT),
                request.timezone());
        return TenantResponse.from(tenants.provision(principal, command,
                request.plan() == null ? Plan.PREMIUM : request.plan()));
    }

    @PatchMapping("/{tenantId}/status")
    @Operation(summary = "Şirkəti dayandırmaq və ya bərpa etmək", description = "Step-up tələb edir.")
    TenantResponse updateStatus(@PathVariable UUID tenantId, @Valid @RequestBody TenantStatusRequest request,
                                @AuthenticationPrincipal AdminPrincipal principal) {
        return TenantResponse.from(tenants.updateStatus(principal, tenantId, TenantStatus.valueOf(request.status())));
    }

    @GetMapping("/{tenantId}/stats")
    @Operation(summary = "Şirkətin ümumi göstəriciləri", description = "Saylar; müştəri siyahısı ayrıca endpoint-dədir (/customers, telefonlar maskalanmış).")
    StatsResponse stats(@PathVariable UUID tenantId) {
        var stats = tenants.stats(tenantId);
        return new StatsResponse(stats.branches(), stats.totalCustomers(), stats.activeCustomers(), stats.activeStaff(),
                stats.rewardedCustomers(), stats.redeemedRewards());
    }

    @GetMapping("/{tenantId}/setup")
    @Operation(summary = "Şirkətin başlanğıc siyahısı", description = """
            Məcburi addımlar (loqo, hədiyyə qaydası, filial və iş saatları, işçi, NFC çipi) və paketə görə açılmış müştəri cəlbi \
            imkanları.""")
    SetupService.SetupView setup(@PathVariable UUID tenantId) {
        return tenants.setup(tenantId);
    }

    @GetMapping("/{tenantId}/review-cards")
    @Operation(summary = "Google rəyi üçün çap kartları (QR)", description = """
            Aktiv filiallar: Google rəy linki (varsa), QR-ın ünvanı (şirkətin domenində, skan sayılır və Google-a \
            yönləndirir) və skanlar — son 30 gün və cəmi. Menyu açıqdırsa `menuTitle` və `menuUrl` — kartda ikinci QR.""")
    PlatformTenantService.ReviewCardsView reviewCards(@PathVariable UUID tenantId) {
        return tenants.reviewCards(tenantId);
    }

    @GetMapping("/{tenantId}/logo")
    @Operation(summary = "Şirkətin loqosu (PNG)",
            description = "Platforma panelində şirkətin ikonu üçün. Loqo yoxdursa 404 — onda panel şirkət adının ilk hərfini göstərir.")
    ResponseEntity<byte[]> tenantLogo(@PathVariable UUID tenantId) {
        return tenants.logo(tenantId)
                .map(png -> ResponseEntity.ok()
                        .contentType(MediaType.IMAGE_PNG)
                        // Ünvan versiyasızdır: loqo dəyişəndə panel 5 dəqiqə ərzində yenisini görür
                        .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                        .body(png))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }

    @GetMapping("/{tenantId}/audit-logs")
    @Operation(summary = "Şirkətin audit jurnalı",
            description = "Şirkətin öz jurnalı (işçilərin, sistemin və platformanın əməliyyatları). Yenidən köhnəyə; səhifə `page` (0-dan), `size` (5, 10, 20, 50).")
    PageResult<AuditLogQuery.Entry> auditLog(@PathVariable UUID tenantId,
                                             @RequestParam(required = false) @Pattern(regexp = "^[A-Z_]{1,64}$") String action,
                                             @RequestParam(defaultValue = "0") int page,
                                             @RequestParam(defaultValue = PageQuery.DEFAULT_SIZE_PARAM) int size) {
        return tenants.auditLog(tenantId, action, PageQuery.of(page, size));
    }

    @GetMapping("/{tenantId}/audit-logs/actions")
    @Operation(summary = "Şirkətin jurnalında olan əməliyyat adları (filtr üçün)")
    List<String> auditActions(@PathVariable UUID tenantId) {
        return tenants.auditActions(tenantId);
    }

    @GetMapping("/{tenantId}/owners")
    @Operation(summary = "Şirkətin sahibləri")
    List<OwnerResponse> owners(@PathVariable UUID tenantId) {
        return tenants.owners(tenantId).stream()
                .map(owner -> new OwnerResponse(owner.id(), owner.email(), owner.displayName(), owner.status(),
                        owner.totpEnabled(), owner.lastLoginAt()))
                .toList();
    }

    @PostMapping("/{tenantId}/owner-invitations")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Şirkət sahibinə dəvət", description = "Dəvət linki şirkətin öz domenində açılır, 72 saat etibarlıdır.")
    OwnerInvitationResponse inviteOwner(@PathVariable UUID tenantId, @Valid @RequestBody OwnerInvitationRequest request,
                                        @AuthenticationPrincipal AdminPrincipal principal) {
        var view = tenants.inviteOwner(principal, tenantId, request.email(),
                Language.fromTag(request.language()).orElse(Language.DEFAULT));
        return new OwnerInvitationResponse(view.id(), view.email(), view.expiresAt());
    }

    @PostMapping("/{tenantId}/owners/{userId}/mfa-reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Sahibin TOTP-sinin sıfırlanması",
            description = "Sahib həm telefonunu, həm bərpa kodlarını itirəndə. Step-up tələb edir; audit jurnalına yazılır.")
    void resetOwnerMfa(@PathVariable UUID tenantId, @PathVariable UUID userId,
                       @AuthenticationPrincipal AdminPrincipal principal) {
        tenants.resetOwnerMfa(principal, tenantId, userId);
    }

    @PostMapping("/{tenantId}/owners/{userId}/password-reset-link")
    @Operation(summary = "Sahib üçün şifrə bərpa linki", description = """
            Sahib şifrəni unudub və bərpa emaili çatmayanda: bir dəfəlik link (24 saat) paneldə göstərilir, platforma onu \
            sahibə özü göndərir. Email göndərilmir. Step-up tələb edir; audit jurnalına yazılır.""")
    ResponseEntity<az.tapstamp.platform.service.PlatformTenantService.PasswordResetLink> ownerPasswordResetLink(
            @PathVariable UUID tenantId, @PathVariable UUID userId, @AuthenticationPrincipal AdminPrincipal principal) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(tenants.ownerPasswordResetLink(principal, tenantId, userId));
    }
}
