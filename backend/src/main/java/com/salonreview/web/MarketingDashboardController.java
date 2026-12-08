package com.salonreview.web;

import com.salonreview.marketing.MarketingDashboardRepository.LandingPageSummary;
import com.salonreview.marketing.MarketingConversionsService;
import com.salonreview.marketing.MarketingDashboardService;
import com.salonreview.web.dto.GooglePpcDto;
import com.salonreview.web.dto.MarketingConversionsDto;
import com.salonreview.marketing.TrafficSourceParam;
import com.salonreview.web.dto.MarketingDashboardDto;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/owner")
public class MarketingDashboardController {

    private final MarketingDashboardService service;
    private final MarketingConversionsService conversionsService;

    private final com.salonreview.marketing.DivisionReportService divisionReport;

    public MarketingDashboardController(MarketingDashboardService service, MarketingConversionsService conversionsService,
                                        com.salonreview.marketing.DivisionReportService divisionReport) {
        this.divisionReport = divisionReport;
        this.service = service;
        this.conversionsService = conversionsService;
    }

    /** Conversions by traffic source (text/call taps, consultations, deposits, full payments) and Square
     * revenue for one landing page and the shared period filter. */
    @GetMapping("/marketing/conversions")
    public MarketingConversionsDto conversions(@RequestParam(required = false) String slug,
                                               @RequestParam(required = false) String from,
                                               @RequestParam(required = false) String to) {
        return conversionsService.conversions(slug,
                from == null ? null : LocalDate.parse(from), to == null ? null : LocalDate.parse(to));
    }

    /** Google Ads spend and results for the whole business (every landing page) and the period. */
    @GetMapping("/marketing/google-ppc")
    public GooglePpcDto googlePpc(@RequestParam(required = false) String from,
                                  @RequestParam(required = false) String to,
                                  @RequestParam(required = false) String division) {
        return conversionsService.googlePpc(from == null ? null : LocalDate.parse(from), to == null ? null : LocalDate.parse(to),
                divisionReport.scope(divisionReport.normalize(division)));
    }

    /** sources is a comma-separated list of traffic-source buckets (meta_ads, google_ads,
     * instagram_organic, google_organic, direct), or "all" — see TrafficSourceParam. Defaults to
     * "Ads only" (meta_ads + google_ads) when omitted, same default as the Contacts/Analytics tabs,
     * since mani runs ads. from/to (yyyy-MM-dd, both optional, both inclusive) are the shared
     * marketing period filter — omitted means "All" (no additional bound beyond the page's
     * permanent stats-since cutoff). Resolved against the salon's own business timezone (not UTC)
     * inside the service — see MarketingDashboardService#resolveZone. slug omitted resolves to the
     * caller's own business's first landing page (see MarketingDashboardRepository#
     * findDefaultSlugForBusiness) — previously hardcoded to "mani", which showed business 1's page
     * to every business regardless of who was actually asking. */
    @GetMapping("/marketing")
    public MarketingDashboardDto marketing(@RequestParam(required = false) String slug,
                                            @RequestParam(required = false) String sources,
                                            @RequestParam(required = false) String from,
                                            @RequestParam(required = false) String to) {
        LocalDate periodFrom = from == null ? null : LocalDate.parse(from);
        LocalDate periodTo = to == null ? null : LocalDate.parse(to);
        return service.dashboard(slug, TrafficSourceParam.parse(sources), periodFrom, periodTo);
    }

    /** Feeds the dashboard's page selector (Overview tab) — every landing page currently in the
     * marketing schema, so a newly-added one (see akluxnails-home) shows up with no frontend change.
     */
    @GetMapping("/marketing/pages")
    public List<LandingPageSummary> pages() {
        return service.listLandingPages();
    }

    @PatchMapping("/marketing/variants/{variantId}")
    @Transactional
    public void updateVariant(@PathVariable UUID variantId, @RequestBody UpdateVariantRequest req) {
        if (req.name() != null) service.renameVariant(variantId, req.name());
        // "" clears the description; a genuinely absent field (null) leaves it untouched.
        if (req.description() != null) service.updateVariantDescription(variantId, req.description());
    }

    @DeleteMapping("/marketing/variants/{variantId}")
    @Transactional
    public void deleteVariant(@PathVariable UUID variantId) {
        service.deleteVariant(variantId);
    }

    @PostMapping("/marketing/variants/{variantId}/duplicate")
    @Transactional
    public DuplicateVariantResponse duplicateVariant(@PathVariable UUID variantId, @RequestBody DuplicateVariantRequest req) {
        UUID newId = service.duplicateVariant(variantId, req.name());
        return new DuplicateVariantResponse(newId.toString());
    }

    @PutMapping("/marketing/stats-since")
    public void updateStatsSince(@RequestParam(required = false) String slug, @RequestBody StatsSinceRequest req) {
        Instant statsSince = parseInstantOrNull(req.value());
        service.updateStatsSince(slug, statsSince);
    }

    private static Instant parseInstantOrNull(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid timestamp — expected ISO-8601, e.g. 2026-07-10T09:00:00Z");
        }
    }

    public record UpdateVariantRequest(String name, String description) {}
    public record DuplicateVariantRequest(String name) {}
    public record DuplicateVariantResponse(String variantId) {}
    public record StatsSinceRequest(String value) {}
}
