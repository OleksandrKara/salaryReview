package com.salonreview.web;

import com.salonreview.marketing.AdLeadsService;
import com.salonreview.marketing.LeadFollowUpService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * What the Ads Manager role sees about leads. Every endpoint is a GET under {@code /api/owner/marketing/**},
 * so SecurityConfig's OWNER + ADS_MANAGER read gate applies and nothing here can change a lead.
 */
@RestController
@RequestMapping("/api/owner/marketing")
public class MarketingAdLeadsController {

    private final AdLeadsService ads;
    private final LeadFollowUpService leads;

    private final com.salonreview.marketing.MarketingCacService cac;

    private final com.salonreview.marketing.DivisionReportService report;
    private final com.salonreview.marketing.DivisionService divisions;

    public MarketingAdLeadsController(AdLeadsService ads, LeadFollowUpService leads, com.salonreview.marketing.MarketingCacService cac,
                                      com.salonreview.marketing.DivisionReportService report,
                                      com.salonreview.marketing.DivisionService divisions) {
        this.report = report;
        this.divisions = divisions;
        this.ads = ads;
        this.leads = leads;
        this.cac = cac;
    }

    /** Customer acquisition cost by paid channel for the Marketing Overview (owner only: not in the ads manager's allow list). */
    @GetMapping("/cac")
    public com.salonreview.marketing.MarketingCacService.Cac cac(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return cac.cac(from, to);
    }

    /** Google Ads leads created in the period, for the Google PPC tab. */
    @GetMapping("/google-ppc/leads")
    public List<AdLeadsService.LeadRow> googleLeads(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String division) {
        return ads.googleLeads(from, to, report.normalize(division));
    }

    /** Left to collect for Google Ads leads with a procedure booked ahead, and collected / left per campaign. */
    @GetMapping("/google-ppc/money")
    public AdLeadsService.Money money(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String division) {
        return ads.money(from, to, report.normalize(division));
    }

    /** The "By division" table and which campaign belongs where. */
    @GetMapping("/google-ppc/divisions")
    public com.salonreview.marketing.DivisionReportService.Report divisions(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false, defaultValue = "true") boolean compare) {
        return report.report(from, to, compare);
    }

    public record CampaignDivision(long campaignId, String division) {}

    /** Owner only (not in the ads manager's allow list). A null division returns the campaign to the automatic rule. */
    @org.springframework.web.bind.annotation.PutMapping("/google-ppc/campaign-division")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void assignCampaign(@org.springframework.web.bind.annotation.RequestBody CampaignDivision body,
                               org.springframework.security.core.Authentication auth) {
        divisions.assign(body.campaignId(), body.division(), auth == null ? null : auth.getName());
    }

    @GetMapping("/leads/{id}")
    public AdLeadsService.Card lead(@PathVariable long id) {
        return ads.card(id);
    }

    /** Same report the CRM shows (contact details limited to the last four phone digits). */
    @GetMapping("/lost-report")
    public LeadFollowUpService.LostReport lostReport(
            @RequestParam(defaultValue = "90") int days,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<Long> campaigns) {
        return campaigns == null || campaigns.isEmpty()
                ? leads.lostReport(days, from, to)
                : ads.lostReport(days, from, to, new java.util.HashSet<>(campaigns));
    }

    /** Google Ads campaigns the lost-leads report can be filtered by. */
    @GetMapping("/lost-report/campaigns")
    public List<AdLeadsService.CampaignOption> lostReportCampaigns() {
        return ads.lostCampaignOptions();
    }
}
