package az.tapstamp.platform.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import az.tapstamp.audit.AuditLogQuery;
import az.tapstamp.audit.AuditLogger;
import az.tapstamp.company.repository.CompanyMapper;
import az.tapstamp.catalog.CatalogService;
import az.tapstamp.company.service.CompanyLogoService;
import az.tapstamp.company.service.CompanySettings;
import az.tapstamp.feedback.ReviewLinkService;
import az.tapstamp.feedback.repository.FeedbackMapper.ReviewCard;
import az.tapstamp.onboarding.SetupService;
import az.tapstamp.plan.Plan;
import az.tapstamp.plan.PlanService;
import az.tapstamp.plan.Subscription;
import az.tapstamp.platform.repository.TenantOverviewMapper;
import az.tapstamp.security.admin.AdminAuthService;
import az.tapstamp.security.admin.AdminPrincipal;
import az.tapstamp.security.admin.AdminRealm;
import az.tapstamp.security.admin.AdminRealms;
import az.tapstamp.shared.error.ApiException;
import az.tapstamp.shared.error.ErrorCode;
import az.tapstamp.shared.i18n.Language;
import az.tapstamp.shared.i18n.LocalizedText;
import az.tapstamp.shared.paging.PageQuery;
import az.tapstamp.shared.paging.PageResult;
import az.tapstamp.shared.pii.EmailMasker;
import az.tapstamp.staff.service.InvitationService;
import az.tapstamp.tenancy.TenancyProperties;
import az.tapstamp.tenancy.TenantContext;
import az.tapstamp.tenancy.TenantStatus;
import az.tapstamp.tenancy.provisioning.ProvisionTenantCommand;
import az.tapstamp.tenancy.provisioning.TenantProvisioner;
import az.tapstamp.tenancy.registry.TenantDirectory;
import az.tapstamp.tenancy.registry.TenantRecord;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Platforma adminlərinin şirkətlər üzərində əməliyyatları. Şirkətin bazasına yalnız konkret əməliyyat üçün
 * ({@link TenantContext#callAs}) qoşulur; müştəri siyahısı yalnız maskalanmış nömrələrlə göstərilir (PlatformCustomerService).
 */
@Service
public class PlatformTenantService {

    private static final Logger log = LoggerFactory.getLogger(PlatformTenantService.class);

    public record TenantSummary(UUID id, String slug, LocalizedText displayName, TenantStatus status,
                                Language defaultLanguage, String timezone, String primaryDomain, List<String> domains,
                                Subscription subscription, boolean planExpired) {
    }

    /**
     * {@code totalCustomers} — silinməmiş bütün müştərilər (aktiv və bloklanmış);
     * {@code issuedRewards} — verilmiş hədiyyə kartları (ləğv olunanlar istisna); {@code redeemedRewards} — istifadə olunmuş
     * (kassada istifadə edilmiş) hədiyyələrin sayı.
     */
    public record TenantStats(int branches, long totalCustomers, long activeCustomers, int activeStaff,
                              long issuedRewards, long redeemedRewards) {
    }

    public record OwnerView(UUID id, String email, String displayName, String status, boolean totpEnabled,
                            Instant lastLoginAt) {
    }

    private final TenantDirectory directory;
    private final TenantProvisioner provisioner;
    private final TenancyProperties tenancy;
    private final InvitationService invitations;
    private final AdminRealms realms;
    private final AdminAuthService auth;
    private final AuditLogger audit;
    private final TenantOverviewMapper overview;
    private final Clock clock;
    private final PlanService plans;
    private final AuditLogQuery auditLog;
    private final CompanyLogoService logos;
    private final ReviewLinkService reviewLinks;
    private final CompanySettings companySettings;
    private final CatalogService catalog;
    private final SetupService setup;

    public PlatformTenantService(TenantDirectory directory, TenantProvisioner provisioner, TenancyProperties tenancy,
                                 InvitationService invitations, AdminRealms realms, AdminAuthService auth, AuditLogger audit,
                                 TenantOverviewMapper overview, Clock clock, PlanService plans,
                                 AuditLogQuery auditLog, CompanyLogoService logos, ReviewLinkService reviewLinks,
                                 CompanySettings companySettings, CatalogService catalog, SetupService setup) {
        this.directory = directory;
        this.provisioner = provisioner;
        this.tenancy = tenancy;
        this.invitations = invitations;
        this.realms = realms;
        this.auth = auth;
        this.audit = audit;
        this.overview = overview;
        this.clock = clock;
        this.plans = plans;
        this.auditLog = auditLog;
        this.logos = logos;
        this.reviewLinks = reviewLinks;
        this.companySettings = companySettings;
        this.catalog = catalog;
        this.setup = setup;
    }

    public List<TenantSummary> list() {
        return directory.findAll().stream().map(this::summary).toList();
    }

    /** Platformanın ana səhifəsi üçün: şirkət sayları, sınağı tezliklə bitənlər və hər şirkətin müştəri sayı. */
    public record PlatformOverview(int tenants, int active, int suspended, int trialEndingSoon, int expired,
                                   long totalCustomers, Map<UUID, Long> customersByTenant) {
    }

    /** Sınağın bitməsinə bu qədər və ya az gün qalıbsa, "tezliklə bitir" sayılır. */
    static final int TRIAL_ENDING_DAYS = 7;

    public PlatformOverview overview() {
        Instant soon = clock.instant().plus(Duration.ofDays(TRIAL_ENDING_DAYS));
        int active = 0;
        int suspended = 0;
        int ending = 0;
        int expired = 0;
        long customers = 0;
        Map<UUID, Long> byTenant = new LinkedHashMap<>();
        List<TenantRecord> records = directory.findAll();
        for (TenantRecord record : records) {
            TenantSummary summary = summary(record);
            if (summary.status() == TenantStatus.ACTIVE) {
                active++;
            } else if (summary.status() == TenantStatus.SUSPENDED) {
                suspended++;
            }
            if (summary.planExpired()) {
                expired++;
            } else if (summary.subscription().trialEndsAt() != null
                    && "TRIAL".equals(summary.subscription().status().name())
                    && summary.subscription().trialEndsAt().isBefore(soon)) {
                ending++;
            }
            if (summary.status() == TenantStatus.ACTIVE || summary.status() == TenantStatus.SUSPENDED) {
                try {
                    long count = TenantContext.callAs(record.toInfo(), overview::stats).totalCustomers();
                    byTenant.put(record.id(), count);
                    customers += count;
                } catch (RuntimeException e) {
                    // Bir şirkətin bazası əlçatmazdırsa, ümumi səhifə yenə açılmalıdır
                    log.warn("Customer count unavailable for tenant {}", record.slug(), e);
                }
            }
        }
        return new PlatformOverview(records.size(), active, suspended, ending, expired, customers, byTenant);
    }

    public TenantSummary get(UUID tenantId) {
        return summary(tenant(tenantId));
    }

    /** Yeni şirkət: ayrıca baza, DB rolları, miqrasiyalar; seçilmiş paketin 30 günlük sınağı. Step-up tələb edir. */
    public TenantSummary provision(AdminPrincipal principal, ProvisionTenantCommand command, Plan plan) {
        auth.requireStepUp(principal);
        if (!tenancy.provisioner().enabled()) {
            throw new ApiException(ErrorCode.PROVISIONING_DISABLED);
        }
        if (directory.findBySlug(command.slug()).isPresent() || directory.findByHost(command.primaryDomain()).isPresent()) {
            throw new ApiException(ErrorCode.ALREADY_EXISTS);
        }
        TenantRecord tenant = provisioner.provision(command);
        plans.startTrial(tenant.id(), plan, principal.userId());
        realms.audit(AdminRealm.PLATFORM, "TENANT_PROVISIONED", principal.userId(), "tenant", tenant.id(),
                Map.of("slug", tenant.slug(), "domain", command.primaryDomain(), "plan", plan.name()));
        return summary(tenant);
    }

    /** Şirkətin dayandırılması və ya bərpası: dayandırılmış şirkətin domeni dərhal 503 qaytarır. */
    public TenantSummary updateStatus(AdminPrincipal principal, UUID tenantId, TenantStatus status) {
        auth.requireStepUp(principal);
        if (status != TenantStatus.ACTIVE && status != TenantStatus.SUSPENDED) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        TenantRecord tenant = tenant(tenantId);
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.SUSPENDED) {
            throw new ApiException(ErrorCode.TENANT_UNAVAILABLE);
        }
        directory.updateStatus(tenantId, status, null);
        realms.audit(AdminRealm.PLATFORM, status == TenantStatus.SUSPENDED ? "TENANT_SUSPENDED" : "TENANT_ACTIVATED",
                principal.userId(), "tenant", tenantId, Map.of("slug", tenant.slug()));
        return get(tenantId);
    }

    public TenantStats stats(UUID tenantId) {
        TenantRecord tenant = activeTenant(tenantId);
        return TenantContext.callAs(tenant.toInfo(), overview::stats);
    }

    /** Şirkətin başlanğıc siyahısı: məcburi addımlar və paketə görə tövsiyələr (şirkət özü gizlətsə də hamısı). */
    public SetupService.SetupView setup(UUID tenantId) {
        TenantRecord tenant = activeTenant(tenantId);
        return TenantContext.callAs(tenant.toInfo(), setup::progress);
    }

    /**
     * Şirkətin loqosu (PNG) — platforma panelində şirkətin ikonu üçün. Loqo şirkətin bazasındadır; şirkət aktiv və ya
     * dayandırılmış deyilsə (yaradılır, bağlanıb və s.) və ya loqo yüklənməyibsə — boş.
     */
    public Optional<byte[]> logo(UUID tenantId) {
        TenantRecord tenant = tenant(tenantId);
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.SUSPENDED) {
            return Optional.empty();
        }
        return TenantContext.callAs(tenant.toInfo(), () -> logos.logo().map(CompanyMapper.Logo::png));
    }

    /** Çap kartı: filial, QR-ın ünvanı (şirkətin domenində) və skanlar. */
    public record ReviewCardView(UUID branchId, LocalizedText name, @Nullable LocalizedText address,
                                 @Nullable String googleReviewUrl, String qrUrl, long recentScans, long totalScans) {
    }

    /**
     * Çap ekranı: kartın rəngi şirkətin brend rəngidir. Menyu açıqdırsa ({@code CATALOG} əlavəsi və bölmə aktivdir)
     * kartda ikinci QR — menyunun linki: {@code menuTitle} bölmənin adıdır (MENU, SERVICES, PRICES).
     */
    public record ReviewCardsView(String brandColor, List<ReviewCardView> cards, @Nullable String menuTitle,
                                  @Nullable String menuUrl) {
    }

    /**
     * Google rəyi üçün çap olunan QR kartlar (stend) — platforma hazırlayır. QR şirkətin əsas domeninə aparır, ona
     * görə domen dəyişsə köhnə domen də işlədikcə kartlar işləyir.
     */
    public ReviewCardsView reviewCards(UUID tenantId) {
        TenantRecord tenant = activeTenant(tenantId);
        return TenantContext.callAs(tenant.toInfo(), () -> {
            String base = realms.baseUrl(AdminRealm.STAFF);
            List<ReviewCardView> cards = reviewLinks.cards().stream()
                    .map((ReviewCard card) -> new ReviewCardView(card.branchId(), card.name(), card.address(),
                            card.googleReviewUrl(), base + "/api/v1/public/review/" + card.branchId(),
                            card.recentScans(), card.totalScans()))
                    .toList();
            String menuTitle = catalog.publicTitle().orElse(null);
            return new ReviewCardsView(companySettings.current().brandColor(), cards, menuTitle,
                    menuTitle == null ? null : base + "/menu");
        });
    }

    /** Şirkətin öz audit jurnalı (şirkətin bazasından), yenidən köhnəyə. Şəxsi məlumat jurnalda saxlanılmır. */
    public PageResult<AuditLogQuery.Entry> auditLog(UUID tenantId, String action, PageQuery page) {
        TenantRecord tenant = activeTenant(tenantId);
        return TenantContext.callAs(tenant.toInfo(), () -> auditLog.list(action, null, null, null, page));
    }

    /** Şirkətin jurnalında rast gəlinən əməliyyat adları (filtr üçün). */
    public List<String> auditActions(UUID tenantId) {
        TenantRecord tenant = activeTenant(tenantId);
        return TenantContext.callAs(tenant.toInfo(), auditLog::actions);
    }

    public List<OwnerView> owners(UUID tenantId) {
        TenantRecord tenant = activeTenant(tenantId);
        return TenantContext.callAs(tenant.toInfo(), overview::owners);
    }

    /** Şirkətin sahibinə dəvət (ilk sahib və ya əlavə sahib). Link şirkətin öz domenində açılır. */
    public InvitationService.InvitationView inviteOwner(AdminPrincipal principal, UUID tenantId, String email,
                                                        Language language) {
        TenantRecord tenant = activeTenant(tenantId);
        var view = TenantContext.callAs(tenant.toInfo(),
                () -> invitations.inviteOwnerByPlatform(principal.userId(), email, language));
        realms.audit(AdminRealm.PLATFORM, "TENANT_OWNER_INVITED", principal.userId(), "tenant", tenantId,
                Map.of("email", EmailMasker.mask(view.email())));
        return view;
    }

    /** Sahib həm telefonunu, həm bərpa kodlarını itirəndə: TOTP sıfırlanır, sessiyaları ləğv olunur. Step-up tələb edir. */
    public void resetOwnerMfa(AdminPrincipal principal, UUID tenantId, UUID userId) {
        auth.requireStepUp(principal);
        TenantRecord tenant = activeTenant(tenantId);
        boolean found = owners(tenantId).stream().anyMatch(owner -> owner.id().equals(userId));
        if (!found) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        Instant now = clock.instant();
        TenantContext.runAs(tenant.toInfo(), () -> {
            realms.tx(AdminRealm.STAFF).executeWithoutResult(tx -> {
                realms.accounts(AdminRealm.STAFF).resetTotp(userId, now);
                realms.sessions(AdminRealm.STAFF).revokeAll(userId, "MFA_RESET", now, null);
            });
            audit.tenant("STAFF_MFA_RESET", AuditLogger.ActorType.PLATFORM, principal.userId(), "account", userId,
                    Map.of());
        });
        realms.audit(AdminRealm.PLATFORM, "TENANT_OWNER_MFA_RESET", principal.userId(), "tenant", tenantId,
                Map.of("userId", userId.toString()));
    }

    /** Bərpa linkinin ömrü: email əvəzinə messencerlə göndərilir, ona görə adi 30 dəqiqədən uzundur. */
    static final java.time.Duration RESET_LINK_TTL = java.time.Duration.ofHours(24);

    public record PasswordResetLink(String link, Instant expiresAt) {
    }

    /** Sahib şifrəni unudub və bərpa emaili çatmır: platforma bir dəfəlik link yaradır (step-up, audit). */
    public PasswordResetLink ownerPasswordResetLink(AdminPrincipal principal, UUID tenantId, UUID userId) {
        auth.requireStepUp(principal);
        TenantRecord tenant = activeTenant(tenantId);
        boolean found = owners(tenantId).stream().anyMatch(owner -> owner.id().equals(userId));
        if (!found) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        Instant expiresAt = clock.instant().plus(RESET_LINK_TTL);
        String link = TenantContext.callAs(tenant.toInfo(), () -> {
            String issued = auth.issuePasswordResetLink(AdminRealm.STAFF, userId, RESET_LINK_TTL);
            audit.tenant("ADMIN_PASSWORD_RESET_LINK_ISSUED", AuditLogger.ActorType.PLATFORM, principal.userId(),
                    "account", userId, Map.of());
            return issued;
        });
        realms.audit(AdminRealm.PLATFORM, "TENANT_OWNER_PASSWORD_RESET_LINK", principal.userId(), "tenant", tenantId,
                Map.of("userId", userId.toString()));
        return new PasswordResetLink(link, expiresAt);
    }

    private TenantRecord tenant(UUID tenantId) {
        return directory.findById(tenantId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }

    private TenantRecord activeTenant(UUID tenantId) {
        TenantRecord tenant = tenant(tenantId);
        if (tenant.status().outOfService()) {
            throw new ApiException(ErrorCode.TENANT_UNAVAILABLE);
        }
        return tenant;
    }

    private TenantSummary summary(TenantRecord tenant) {
        Subscription subscription = plans.subscription(tenant.id());
        return new TenantSummary(tenant.id(), tenant.slug(), tenant.displayName(), tenant.status(),
                tenant.defaultLanguage(), tenant.timezone().getId(), directory.primaryHost(tenant.id()).orElse(null),
                directory.hostnames(tenant.id()), subscription, subscription.expired(clock.instant()));
    }
}
