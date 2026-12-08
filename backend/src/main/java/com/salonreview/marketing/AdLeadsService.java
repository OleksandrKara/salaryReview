package com.salonreview.marketing;

import com.salonreview.config.CurrentBusinessContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only lead views for the Ads Manager role: the Google Ads lead list and a trimmed lead card.
 * The card carries what an advertiser needs to judge a lead (where it came from, the search query,
 * the consultation and the procedure booked after it, what was paid) and none of the conversation
 * (texts, emails, call recordings, staff notes) or any write action.
 */
@Service
public class AdLeadsService {

    static final String GOOGLE_SOURCE = "Google Ads";
    static final int LIST_LIMIT = 300;

    public record LeadRow(long id, String name, String status, String createdAt, String campaign, String searchQuery,
                          String consultation, String procedure, String lostReason, String customerId,
                          java.math.BigDecimal collected, java.math.BigDecimal remaining, String nextProcedureAt,
                          String consultationAt) {}

    public record Appointment(String status, String startAt, String services, String technician,
                              java.math.BigDecimal paid, boolean consultation) {}

    public record Visit(String at, String landing, String trafficSource, String utm, String adClick, String device) {}

    public record StatusStep(String at, String text) {}

    public record Card(long id, String name, String phone, String email, String status, String createdAt, String source,
                       String campaign, String searchQuery, String landing, String lostReason, String lostComment,
                       Visit firstVisit, List<Appointment> appointments, List<LeadFollowUpService.Payment> payments,
                       java.math.BigDecimal totalPaid, List<StatusStep> steps, LeadFollowUpService.Outlook outlook,
                       Map<String, String> firstTouch) {}

    /** One campaign's leads (created in the period): money collected so far and still to collect for procedures booked ahead. */
    public record CampaignMoney(String campaign, int leads, java.math.BigDecimal collected, int withUpcoming,
                                java.math.BigDecimal remaining, Long campaignId, int siteDeposits, int payers) {}

    /**
     * {@code left*} covers every Google Ads lead with a procedure booked ahead, whenever the lead was created;
     * {@code collected} and {@code campaigns} cover the leads created in the selected period.
     */
    public record Money(java.math.BigDecimal leftToCollect, int leftLeads, java.math.BigDecimal leftEstimate,
                        java.math.BigDecimal leftPrepaid, boolean partial, java.math.BigDecimal collected,
                        java.math.BigDecimal periodLeft, int periodLeftLeads, List<CampaignMoney> campaigns,
                        java.math.BigDecimal periodEstimate, java.math.BigDecimal periodPrepaid,
                        int siteDeposits, Map<String, Integer> siteDepositsByPage, int payers,
                        java.math.BigDecimal returningCollected, int returningClients, int returningPayers) {}

    /** Clients who were already known before the period and came back through a Google ad inside it. */
    public record Returning(java.math.BigDecimal collected, int clients, int payers) {}

    /**
     * People whose very first lead is older than {@code from} but who have a Google Ads lead inside the period (an old client
     * who clicked an ad again). They are not new customers, so they stay out of Collected and CAC, but what they paid since that
     * Google lead came in is revenue the ads brought, and it is reported on its own line.
     */
    public Returning returning(LocalDate from, LocalDate to) {
        return returning(from, to, null, context());
    }

    private Returning returning(LocalDate from, LocalDate to, String division, Context ctx) {
        java.math.BigDecimal total = java.math.BigDecimal.ZERO;
        int clients = 0, payers = 0;
        for (Back back : returningClients(from, to, ctx)) {
            if (division != null && !division.equals(back.division())) continue;
            clients++;
            java.math.BigDecimal paid = back.square().add(back.stripe());
            total = total.add(paid);
            if (paid.signum() > 0) payers++;
        }
        return new Returning(total, clients, payers);
    }

    private record Back(String division, java.math.BigDecimal square, java.math.BigDecimal stripe, int stripePayments) {}

    private List<Back> returningClients(LocalDate from, LocalDate to, Context ctx) {
        if (from == null) return List.of();
        LocalDate until = to == null ? LocalDate.now(LA) : to;
        record Row(long id, String customerId, String phone, String email, java.time.Instant at) {}
        List<Row> rows = jdbc.query("""
                WITH r AS (
                  SELECT id, created_at, square_customer_id, phone_number, email, source,
                         COALESCE(NULLIF(right(regexp_replace(COALESCE(phone_number, ''), '\\D', '', 'g'), 10), ''),
                                  NULLIF(lower(COALESCE(email, '')), ''), square_customer_id, 'id:' || id) AS pkey
                  FROM lead_intake WHERE business_id = ? AND outcome <> 'DUPLICATE'
                ), f AS (SELECT pkey, min(created_at) AS first_at FROM r GROUP BY pkey)
                SELECT DISTINCT ON (r.pkey) r.id, r.square_customer_id, r.phone_number, r.email, r.created_at
                FROM r JOIN f ON f.pkey = r.pkey
                WHERE r.source = ? AND (r.created_at AT TIME ZONE 'America/Los_Angeles')::date BETWEEN ? AND ?
                  AND (f.first_at AT TIME ZONE 'America/Los_Angeles')::date < ?
                ORDER BY r.pkey, r.created_at
                """, (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant()),
                business.id(), GOOGLE_SOURCE, java.sql.Date.valueOf(from), java.sql.Date.valueOf(until), java.sql.Date.valueOf(from));
        Map<Long, Long> campaignOf = ctx.split() ? campaignIdOfLeads(rows.stream().map(Row::id).toList(), ctx) : Map.of();
        return rows.stream().map(row -> {
            List<String> customers = leads.customerIdsOf(row.customerId(), row.phone(), row.email());
            java.time.Instant day = row.at().atZone(LA).toLocalDate().atStartOfDay(LA).toInstant();
            var person = ctx.stripe().of(row.id());
            var view = StripeLeadMoney.view(person, day, false);
            String division = ctx.split()
                    ? ctx.divisionOf(leads.isAcademy(row.id()), person, campaignOf.get(row.id())) : ctx.fallback();
            return new Back(division, leads.collectedSince(customers, day), view.collected(), view.payments());
        }).toList();
    }

    private static final java.time.ZoneId LA = java.time.ZoneId.of("America/Los_Angeles");

    /** What every lead of one request is judged against. */
    private record Context(List<DivisionService.Division> divisions, Map<Long, DivisionService.Assignment> campaigns,
                           StripeLeadMoney.Book stripe) {
        boolean split() {
            return divisions.size() > 1;
        }

        String fallback() {
            return DivisionService.fallback(divisions);
        }

        /**
         * An Academy lead (the CRM's own rule, or a live Stripe payment unless the owner said "not Academy") is Academy.
         * Anyone else is the default division, except when their campaign belongs to another, non-Academy division.
         */
        String divisionOf(boolean academy, StripeLeadMoney.Person person, Long campaignId) {
            if (!split()) return fallback();
            boolean hasAcademy = divisions.stream().anyMatch(d -> DivisionService.ACADEMY.equals(d.key()));
            if (hasAcademy && (academy || person != null && person.paidAsStudent())) return DivisionService.ACADEMY;
            var a = campaignId == null ? null : campaigns.get(campaignId);
            return a == null || DivisionService.ACADEMY.equals(a.division()) ? fallback() : a.division();
        }
    }

    private Context context() {
        var list = divisions.list();
        return new Context(list, list.size() > 1 ? divisions.assignments() : Map.of(), stripe.load());
    }

    private Map<Long, Long> campaignIdOfLeads(List<Long> leadIds, Context ctx) {
        Map<Long, String[]> attribution = attributionOf(leadIds);
        Map<String, Long> ids = campaignIds(attribution.values().stream().map(a -> a[0]).filter(java.util.Objects::nonNull).distinct().toList());
        Map<Long, Long> out = new HashMap<>();
        attribution.forEach((lead, a) -> {
            if (a[0] != null && ids.get(a[0]) != null) out.put(lead, ids.get(a[0]));
        });
        return out;
    }

    /**
     * One lead's money from Square and Stripe together. Square's part is exactly {@code outlookOf}; Stripe adds what the
     * person paid there since the lead's first day. Null when the lead has neither.
     */
    private record LeadMoney(java.math.BigDecimal collected, boolean ahead, java.math.BigDecimal estimate, java.math.BigDecimal prepaid,
                             java.math.BigDecimal remaining, boolean partial, String nextAt, java.math.BigDecimal stripe, int stripePayments) {}

    private LeadMoney moneyOf(LeadFollowUpService.LeadView l, Context ctx) {
        var o = l.squareCustomerId() == null ? null : leads.outlookOf(l);
        var person = ctx.stripe().of(l.id());
        if (o == null && person == null) return null;
        java.math.BigDecimal zero = java.math.BigDecimal.ZERO;
        var s = StripeLeadMoney.view(person, java.time.Instant.parse(l.createdAt()).atZone(LA).toLocalDate().atStartOfDay(LA).toInstant(), true);
        if (o == null && s.collected().signum() == 0 && !s.ahead()) return null;
        boolean squareAhead = o != null && !o.upcoming().isEmpty();
        String next = squareAhead ? o.upcoming().get(0).startAt() : s.nextAt() == null ? null : s.nextAt().toString();
        return new LeadMoney((o == null ? zero : o.collected()).add(s.collected()), squareAhead || s.ahead(),
                (squareAhead ? o.estimate() : zero).add(s.ahead() ? s.estimate() : zero),
                (squareAhead ? o.prepaid() : zero).add(s.prepaid()),
                (squareAhead ? o.remaining() : zero).add(s.remaining()), o != null && o.partial(), next, s.collected(), s.payments());
    }

    /** The Google Ads leads of a period and the money of one division, for the summary table. */
    public record DivisionMoney(int leads, int payers, java.math.BigDecimal collected, java.math.BigDecimal stripeCollected,
                                int stripePayments, java.math.BigDecimal left, int leftLeads, java.math.BigDecimal returningCollected,
                                int returningPayers, int campaignMismatch) {}

    /** New leads of the period (and returning clients) split by division; every lead lands in exactly one. */
    public Map<String, DivisionMoney> byDivision(LocalDate from, LocalDate to) {
        Context ctx = context();
        var cohort = leads.search(new LeadFollowUpService.LeadFilter(List.of(GOOGLE_SOURCE), null, from, to, null, null,
                "created", false, false), 0, 1000).items().stream().map(i -> i.lead()).toList();
        Map<Long, Long> campaignOf = campaignIdOfLeads(cohort.stream().map(LeadFollowUpService.LeadView::id).toList(), ctx);
        Map<String, DivisionMoney> out = new java.util.LinkedHashMap<>();
        java.math.BigDecimal zero = java.math.BigDecimal.ZERO;
        ctx.divisions().forEach(d -> out.put(d.key(), new DivisionMoney(0, 0, zero, zero, 0, zero, 0, zero, 0, 0)));
        for (var l : cohort) {
            Long campaign = campaignOf.get(l.id());
            String division = ctx.divisionOf(l.academy(), ctx.stripe().of(l.id()), campaign);
            var m = moneyOf(l, ctx);
            var a = campaign == null ? null : ctx.campaigns().get(campaign);
            int mismatch = a != null && !a.division().equals(division) ? 1 : 0;
            boolean paid = m != null && m.collected().signum() > 0;
            boolean owes = m != null && m.ahead() && m.remaining().signum() > 0;
            out.merge(division, new DivisionMoney(1, paid ? 1 : 0, m == null ? zero : m.collected(), m == null ? zero : m.stripe(),
                    m == null ? 0 : m.stripePayments(), m != null && m.ahead() ? m.remaining() : zero, owes ? 1 : 0, zero, 0, mismatch),
                    AdLeadsService::add);
        }
        for (Back b : returningClients(from, to, ctx)) {
            java.math.BigDecimal paid = b.square().add(b.stripe());
            out.merge(b.division(), new DivisionMoney(0, 0, zero, b.stripe(), b.stripePayments(), zero, 0, paid,
                    paid.signum() > 0 ? 1 : 0, 0), AdLeadsService::add);
        }
        return out;
    }

    private static DivisionMoney add(DivisionMoney a, DivisionMoney b) {
        return new DivisionMoney(a.leads() + b.leads(), a.payers() + b.payers(), a.collected().add(b.collected()),
                a.stripeCollected().add(b.stripeCollected()), a.stripePayments() + b.stripePayments(), a.left().add(b.left()),
                a.leftLeads() + b.leftLeads(), a.returningCollected().add(b.returningCollected()),
                a.returningPayers() + b.returningPayers(), a.campaignMismatch() + b.campaignMismatch());
    }

    /** Square customer ids of every Google Ads lead, with the division of the lead. */
    public Map<String, String> divisionOfGoogleCustomers() {
        // Looks at every Google Ads lead ever: kept for five minutes (and dropped when a campaign changes division).
        return divisionOfCustomersCache.get(business.id() + "|" + DivisionService.version(), this::computeDivisionOfGoogleCustomers);
    }

    private final TtlCache<String, Map<String, String>> divisionOfCustomersCache = new TtlCache<>(300_000);

    private Map<String, String> computeDivisionOfGoogleCustomers() {
        Context ctx = context();
        var all = leads.search(new LeadFollowUpService.LeadFilter(List.of(GOOGLE_SOURCE), null, null, null, null, null,
                "created", false, false), 0, 1000).items().stream().map(i -> i.lead()).toList();
        Map<Long, Long> campaignOf = campaignIdOfLeads(all.stream().map(LeadFollowUpService.LeadView::id).toList(), ctx);
        Map<String, String> out = new HashMap<>();
        for (var l : all) {
            if (l.squareCustomerId() == null) continue;
            String division = ctx.divisionOf(l.academy(), ctx.stripe().of(l.id()), campaignOf.get(l.id()));
            leads.customerIdsOf(l.squareCustomerId(), l.phoneNumber(), l.email()).forEach(c -> out.put(c, division));
        }
        return out;
    }

    private final LeadFollowUpService leads;
    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext business;

    private final DivisionService divisions;
    private final StripeLeadMoney stripe;

    public AdLeadsService(LeadFollowUpService leads, JdbcTemplate jdbc, CurrentBusinessContext business,
                          DivisionService divisions, StripeLeadMoney stripe) {
        this.divisions = divisions;
        this.stripe = stripe;
        this.leads = leads;
        this.jdbc = jdbc;
        this.business = business;
    }

    /** Leads whose traffic source is Google Ads, created in the period (Los Angeles days), newest first. */
    public List<LeadRow> googleLeads(LocalDate from, LocalDate to) {
        return googleLeads(from, to, null);
    }

    /** {@code division} null is every lead. */
    public List<LeadRow> googleLeads(LocalDate from, LocalDate to, String division) {
        Context ctx = context();
        var filter = new LeadFollowUpService.LeadFilter(List.of(GOOGLE_SOURCE), null, from, to, null, null,
                "created", false, false);
        var items = leads.search(filter, 0, LIST_LIMIT).items();
        Map<Long, String[]> attribution = attributionOf(items.stream().map(i -> i.lead().id()).toList());
        Map<Long, Long> campaignOf = division == null ? Map.of() : campaignIdOfLeads(items.stream().map(i -> i.lead().id()).toList(), ctx);
        return items.stream().filter(i -> division == null || division.equals(
                ctx.divisionOf(i.lead().academy(), ctx.stripe().of(i.lead().id()), campaignOf.get(i.lead().id())))).map(i -> {
            var l = i.lead();
            String[] a = attribution.getOrDefault(l.id(), new String[2]);
            String procedure = null;
            String consultationAt = l.consultAt();
            LeadMoney m = moneyOf(l, ctx);
            if (l.squareCustomerId() != null) {
                var appts = leads.appointments(l);
                procedure = appts.stream().filter(x -> !"CANCELLED_BY_CUSTOMER".equals(x.status())
                                && !"CANCELLED_BY_SELLER".equals(x.status()) && x.consultKind() == null && x.services() != null)
                        .map(LeadFollowUpService.Appointment::services).findFirst().orElse(null);
                // The consultation date stays visible after a procedure was booked (the CRM state clears then).
                if (consultationAt == null) {
                    consultationAt = appts.stream().filter(x -> x.consultKind() != null && x.startAt() != null
                                    && !"CANCELLED_BY_CUSTOMER".equals(x.status()) && !"CANCELLED_BY_SELLER".equals(x.status()))
                            .map(LeadFollowUpService.Appointment::startAt).findFirst().orElse(null);
                }
            }
            boolean ahead = m != null && m.ahead();
            return new LeadRow(l.id(), l.name(), l.status(), l.createdAt(), a[0], a[1], l.consultState(), procedure,
                    l.lostReason(), l.squareCustomerId(), m == null ? null : m.collected(),
                    ahead ? m.remaining() : null, ahead ? m.nextAt() : null, consultationAt);
        }).toList();
    }

    public Money money(LocalDate from, LocalDate to) {
        return money(from, to, null);
    }

    /** {@code division} null is every lead. */
    public Money money(LocalDate from, LocalDate to, String division) {
        java.math.BigDecimal zero = java.math.BigDecimal.ZERO;
        Context ctx = context();
        Returning returning = returning(from, to, division, ctx);
        var everyone = leads.search(new LeadFollowUpService.LeadFilter(List.of(GOOGLE_SOURCE), null, null, null, null, null,
                "created", false, false), 0, 1000).items();
        java.util.Set<Long> cohort = leads.search(new LeadFollowUpService.LeadFilter(List.of(GOOGLE_SOURCE), null, from, to,
                null, null, "created", false, false), 0, 1000).items().stream().map(i -> i.lead().id())
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, String[]> attribution = attributionOf(everyone.stream().map(i -> i.lead().id()).toList());
        if (division != null) {
            Map<Long, Long> campaignOf = campaignIdOfLeads(everyone.stream().map(i -> i.lead().id()).toList(), ctx);
            everyone = everyone.stream().filter(i -> division.equals(ctx.divisionOf(i.lead().academy(),
                    ctx.stripe().of(i.lead().id()), campaignOf.get(i.lead().id())))).toList();
        }
        java.math.BigDecimal left = zero, estimate = zero, prepaid = zero, collected = zero;
        java.math.BigDecimal periodLeft = zero, periodEstimate = zero, periodPrepaid = zero;
        int leftLeads = 0, periodLeftLeads = 0, siteDeposits = 0, payers = 0;
        List<Long> siteDepositLeads = new java.util.ArrayList<>();
        boolean partial = false;
        Map<String, java.math.BigDecimal[]> byCampaign = new java.util.LinkedHashMap<>();
        Map<String, int[]> counts = new HashMap<>();
        for (var item : everyone) {
            var l = item.lead();
            LeadMoney o = moneyOf(l, ctx);
            boolean ahead = o != null && o.ahead();
            if (ahead) {
                left = left.add(o.remaining());
                estimate = estimate.add(o.estimate());
                prepaid = prepaid.add(o.prepaid());
                partial |= o.partial();
                if (o.remaining().signum() > 0) leftLeads++;
            }
            if (!cohort.contains(l.id())) continue;
            String a = attribution.getOrDefault(l.id(), new String[2])[0];
            String key = a == null ? "" : a;
            var sums = byCampaign.computeIfAbsent(key, k -> new java.math.BigDecimal[]{zero, zero});
            int[] n = counts.computeIfAbsent(key, k -> new int[4]);
            n[0]++;
            if (l.squareCustomerId() != null && leads.siteDeposit(l)) {
                n[2]++;
                siteDeposits++;
                siteDepositLeads.add(l.id());
            }
            if (o != null && o.collected().signum() > 0) {
                n[3]++;
                payers++;
            }
            if (o != null) {
                sums[0] = sums[0].add(o.collected());
                collected = collected.add(o.collected());
                if (ahead) {
                    n[1]++;
                    sums[1] = sums[1].add(o.remaining());
                    periodLeft = periodLeft.add(o.remaining());
                    periodEstimate = periodEstimate.add(o.estimate());
                    periodPrepaid = periodPrepaid.add(o.prepaid());
                    if (o.remaining().signum() > 0) periodLeftLeads++;
                }
            }
        }
        // A lead carries its utm_campaign text, which is written differently from the campaign's name in Google Ads
        // ("Inweb_Search_Academy" vs "Inweb / Search / Academy / макс конв"), so rows are merged by the resolved campaign id.
        Map<String, Long> ids = campaignIds(byCampaign.keySet());
        Map<String, CampaignAgg> merged = new java.util.LinkedHashMap<>();
        for (var e : byCampaign.entrySet()) {
            Long id = ids.get(e.getKey());
            CampaignAgg agg = merged.computeIfAbsent(id != null ? "id:" + id : "raw:" + e.getKey(),
                    k -> new CampaignAgg(e.getKey().isEmpty() ? null : e.getKey(), id));
            agg.leads += counts.get(e.getKey())[0];
            agg.withUpcoming += counts.get(e.getKey())[1];
            agg.siteDeposits += counts.get(e.getKey())[2];
            agg.payers += counts.get(e.getKey())[3];
            agg.collected = agg.collected.add(e.getValue()[0]);
            agg.remaining = agg.remaining.add(e.getValue()[1]);
        }
        List<CampaignMoney> rows = merged.values().stream()
                .map(a -> new CampaignMoney(a.name, a.leads, a.collected, a.withUpcoming, a.remaining, a.id, a.siteDeposits, a.payers))
                .sorted((x, y) -> y.collected().add(y.remaining()).compareTo(x.collected().add(x.remaining()))).toList();
        return new Money(left, leftLeads, estimate, prepaid, partial, collected, periodLeft, periodLeftLeads, rows, periodEstimate, periodPrepaid, siteDeposits,
                siteDepositsByPage(siteDepositLeads), payers, returning.collected(), returning.clients(), returning.payers());
    }

    /** Landing page slugs of the tracked pages, as stored in marketing.landing_pages. */
    static final String PAGE_BOOK = "pmu-book", PAGE_ACADEMY = "academy", PAGE_SITE = "pmu-website";

    /** The tracked page a first-landing path belongs to; "" when the path was never recorded. */
    static String pageSlug(String landing) {
        if (landing == null || landing.isBlank()) return "";
        String path = landing.replaceFirst("^https?://[^/]+", "").toLowerCase(java.util.Locale.ROOT);
        if (path.startsWith("/book")) return PAGE_BOOK;
        if (path.startsWith("/academy")) return PAGE_ACADEMY;
        return PAGE_SITE;
    }

    /** Site deposits per landing page: the page the lead first landed on, "" when that was not recorded. */
    private Map<String, Integer> siteDepositsByPage(List<Long> leadIds) {
        Map<String, Integer> out = new HashMap<>();
        if (leadIds.isEmpty()) return out;
        String marks = String.join(",", java.util.Collections.nCopies(leadIds.size(), "?"));
        Object[] args = new Object[leadIds.size() + 1];
        args[0] = business.id();
        for (int i = 0; i < leadIds.size(); i++) args[i + 1] = leadIds.get(i);
        jdbc.query("SELECT COALESCE(NULLIF(attribution->>'ad_first_landing', ''), NULLIF(attribution->>'landing_url', '')) AS landing "
                + "FROM lead_intake WHERE business_id = ? AND id IN (" + marks + ")",
                rs -> { out.merge(pageSlug(rs.getString("landing")), 1, Integer::sum); }, args);
        return out;
    }

    /** One Google Ads campaign to filter the lost-leads report by; active means it spent in the last 14 days. */
    public record CampaignOption(long campaignId, String name, boolean active) {}

    /** Campaigns that spent in the last 120 days, running ones first, under the latest name each one had. */
    public List<CampaignOption> lostCampaignOptions() {
        return jdbc.query("SELECT campaign_id, (array_agg(campaign_name ORDER BY day DESC))[1] AS name, "
                + "bool_or(day >= current_date - 14 AND cost_micros > 0) AS active "
                + "FROM google_ads_daily WHERE business_id = ? AND day >= current_date - 120 AND (cost_micros > 0 OR clicks > 0) "
                + "GROUP BY campaign_id ORDER BY active DESC, max(day) DESC, campaign_id",
                (rs, i) -> new CampaignOption(rs.getLong("campaign_id"), rs.getString("name"), rs.getBoolean("active")), business.id());
    }

    /** The lost-leads report limited to leads of the chosen Google Ads campaigns (the lead's campaign text matched to the campaign id). */
    public LeadFollowUpService.LostReport lostReport(int days, LocalDate from, LocalDate to, java.util.Set<Long> campaignIds) {
        var report = leads.lostReport(days, from, to);
        if (campaignIds == null || campaignIds.isEmpty()) return report;
        Map<Long, String[]> attribution = attributionOf(report.leads().stream().map(LeadFollowUpService.LostLead::id).toList());
        List<Map.Entry<Long, String>> names = jdbc.query("SELECT DISTINCT campaign_id, campaign_name FROM google_ads_daily WHERE business_id = ?",
                (rs, i) -> Map.entry(rs.getLong(1), rs.getString(2)), business.id());
        Map<String, Long> idOf = resolveCampaignIds(attribution.values().stream().map(a -> a[0]).filter(java.util.Objects::nonNull).distinct().toList(), names);
        List<LeadFollowUpService.LostLead> kept = report.leads().stream().filter(l -> {
            String text = attribution.getOrDefault(l.id(), new String[2])[0];
            Long id = text == null ? null : idOf.get(text);
            return id != null && campaignIds.contains(id);
        }).toList();
        Map<String, Integer> byReason = new java.util.LinkedHashMap<>();
        Map<String, Integer> bySource = new java.util.LinkedHashMap<>();
        for (var l : kept) {
            byReason.merge(l.reason(), 1, Integer::sum);
            bySource.merge(l.reason() + "\u0000" + l.source(), 1, Integer::sum);
        }
        List<LeadFollowUpService.LostRow> reasonRows = byReason.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                .map(e -> new LeadFollowUpService.LostRow(e.getKey(), null, e.getValue())).toList();
        List<LeadFollowUpService.LostRow> sourceRows = bySource.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                .map(e -> { String[] k = e.getKey().split("\u0000", -1); return new LeadFollowUpService.LostRow(k[0], "null".equals(k[1]) ? null : k[1], e.getValue()); }).toList();
        return new LeadFollowUpService.LostReport(report.days(), kept.size(), reasonRows, sourceRows, kept);
    }

    /** Leads of one source created in the period: how many there are, how many paid, and what they paid since their first day. */
    public record Cohort(int leads, int payers, java.math.BigDecimal collected) {}

    public Cohort cohort(String source, LocalDate from, LocalDate to) {
        var items = leads.search(new LeadFollowUpService.LeadFilter(List.of(source), null, from, to, null, null,
                "created", false, false), 0, 1000).items();
        int n = 0, payers = 0;
        java.math.BigDecimal collected = java.math.BigDecimal.ZERO;
        var book = stripe.load();
        for (var item : items) {
            n++;
            var l = item.lead();
            var person = book.of(l.id());
            if (l.squareCustomerId() == null && person == null) continue;
            java.math.BigDecimal c = l.squareCustomerId() == null ? java.math.BigDecimal.ZERO : leads.collectedSinceFirstDay(l);
            c = c.add(StripeLeadMoney.view(person, java.time.Instant.parse(l.createdAt()).atZone(LA).toLocalDate()
                    .atStartOfDay(LA).toInstant(), false).collected());
            if (c.signum() > 0) payers++;
            collected = collected.add(c);
        }
        return new Cohort(n, payers, collected);
    }

    private static final class CampaignAgg {
        final String name;
        final Long id;
        int leads, withUpcoming, siteDeposits, payers;
        java.math.BigDecimal collected = java.math.BigDecimal.ZERO, remaining = java.math.BigDecimal.ZERO;
        CampaignAgg(String name, Long id) { this.name = name; this.id = id; }
    }

    private Map<String, Long> campaignIds(java.util.Collection<String> raw) {
        List<Map.Entry<Long, String>> ads = jdbc.query("SELECT DISTINCT campaign_id, campaign_name FROM google_ads_daily WHERE business_id = ?",
                (rs, i) -> Map.entry(rs.getLong(1), rs.getString(2)), business.id());
        return resolveCampaignIds(raw, ads);
    }

    /** Words of a campaign label: lower case, accents dropped, split on anything that is not a letter or digit. */
    static List<String> words(String label) {
        String plain = java.text.Normalizer.normalize(label == null ? "" : label, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return java.util.Arrays.stream(plain.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{Nd}]+")).filter(w -> !w.isEmpty()).toList();
    }

    /**
     * Maps each lead campaign text to a Google Ads campaign id: the words of one label must start the other's (any name the
     * campaign had), with at least three shared words; the longest match wins and a tie between two campaigns stays unmatched.
     */
    static Map<String, Long> resolveCampaignIds(java.util.Collection<String> raw, List<Map.Entry<Long, String>> ads) {
        Map<String, Long> out = new HashMap<>();
        for (String r : raw) {
            List<String> u = words(r);
            int best = 0;
            java.util.Set<Long> bestIds = new java.util.HashSet<>();
            for (var ad : ads) {
                List<String> n = words(ad.getValue());
                int c = 0;
                while (c < u.size() && c < n.size() && u.get(c).equals(n.get(c))) c++;
                if (c < 3 || c != Math.min(u.size(), n.size())) continue;
                if (c > best) { best = c; bestIds.clear(); }
                if (c == best) bestIds.add(ad.getKey());
            }
            if (bestIds.size() == 1) out.put(r, bestIds.iterator().next());
        }
        return out;
    }

    /** utm_campaign and the search query for each lead: the lead's own capture, else its browser's first tagged visit. */
    private Map<Long, String[]> attributionOf(List<Long> ids) {
        Map<Long, String[]> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        Object[] args = new Object[ids.size() + 1];
        args[0] = business.id();
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        // The lead row itself first, then the same person's other rows and website submissions (a consultation booking
        // used to be saved without attribution while the form or booking submission kept the campaign and keyword).
        String person = "(l.phone_number IS NOT NULL AND l.phone_number <> '' AND %s.phone_number = l.phone_number)";
        jdbc.query("SELECT l.id, "
                + "COALESCE(NULLIF(l.attribution->>'utm_campaign', ''), "
                + "(SELECT x.attribution->>'utm_campaign' FROM lead_intake x WHERE x.business_id = l.business_id AND " + person.formatted("x")
                + " AND COALESCE(x.attribution->>'utm_campaign', '') <> '' ORDER BY x.created_at LIMIT 1), "
                + "(SELECT s.utm_campaign FROM marketing.submissions s WHERE s.business_id = l.business_id AND COALESCE(s.utm_campaign, '') <> '' "
                + "AND (s.customer_phone = l.phone_number OR (COALESCE(l.email, '') <> '' AND lower(s.customer_email) = lower(l.email))) "
                + "ORDER BY s.occurred_at LIMIT 1), "
                // A click Google sent to another page (PMax URL expansion) carries no UTM, only gad_campaignid: take the campaign
                // text other leads of the same gad_campaignid arrived with.
                + "(SELECT y.attribution->>'utm_campaign' FROM lead_intake y WHERE y.business_id = l.business_id "
                + "AND COALESCE(y.attribution->>'utm_campaign', '') <> '' "
                + "AND substring(l.attribution->>'landing_url' from 'gad_campaignid=([0-9]+)') IS NOT NULL "
                + "AND substring(y.attribution->>'landing_url' from 'gad_campaignid=([0-9]+)') = substring(l.attribution->>'landing_url' from 'gad_campaignid=([0-9]+)') "
                + "ORDER BY y.created_at DESC LIMIT 1)) AS campaign, "
                + "COALESCE(NULLIF(l.attribution->>'utm_term', ''), (regexp_match(l.attribution->>'landing_url', '[?&]utm_term=([^&]+)'))[1], "
                + "(SELECT v.utm_term FROM marketing.visits v WHERE v.business_id = l.business_id AND v.visitor_id = l.visitor_id "
                + "AND COALESCE(v.utm_term, '') <> '' ORDER BY v.occurred_at LIMIT 1), "
                + "(SELECT s.utm_term FROM marketing.submissions s WHERE s.business_id = l.business_id AND COALESCE(s.utm_term, '') <> '' "
                + "AND (s.customer_phone = l.phone_number OR (COALESCE(l.email, '') <> '' AND lower(s.customer_email) = lower(l.email))) "
                + "ORDER BY s.occurred_at LIMIT 1)) AS term "
                + "FROM lead_intake l WHERE l.business_id = ? AND l.id IN (" + marks + ")", rs -> {
            out.put(rs.getLong("id"), new String[]{blank(rs.getString("campaign")), term(rs.getString("term"))});
        }, args);
        return out;
    }

    public Card card(long requestedId) {
        var d = leads.detail(requestedId);
        var lead = d.lead();
        String campaign = null;
        String query = null;
        String landing = null;
        var ft = d.firstTouch();
        if (ft != null) {
            campaign = blank(ft.get("utm_campaign"));
            query = term(ft.get("utm_term"));
            landing = blank(ft.get("ad_first_landing"));
            if (query == null) query = termFromUrl(ft.get("landing_url"));
        }
        for (var o : d.origins()) {
            if (campaign == null) campaign = blank(o.utmCampaign());
            if (query == null) query = term(o.utmTerm());
            if (landing == null) landing = blank(o.landingPage());
        }
        var first = d.journey() == null ? null : d.journey().first();
        var firstVisit = first == null ? null : new Visit(first.at(), first.landing(), first.trafficSource(), first.utm(), first.adClick(), first.device());
        var appointments = d.appointments().stream()
                .map(a -> new Appointment(a.status(), a.startAt(), a.services(), a.technician(), a.paid(), a.consultKind() != null))
                .toList();
        java.math.BigDecimal total = d.spend() == null ? java.math.BigDecimal.ZERO : d.spend().total();
        // Status changes only: staff notes, texts and emails stay out of this view.
        var steps = d.events().stream().filter(e -> "STATUS".equals(e.type()))
                .map(e -> new StatusStep(e.createdAt(), e.text())).toList();
        return new Card(lead.id(), d.nameInfo() != null && d.nameInfo().name() != null ? d.nameInfo().name() : lead.name(),
                lead.phoneNumber(), lead.email(), lead.status(), lead.createdAt(), lead.source(), campaign, query, landing,
                lead.lostReason(), lead.lostComment(), firstVisit, appointments, d.payments(), total, steps, d.outlook(),
                ft == null ? Map.of() : ft);
    }

    private static String termFromUrl(String url) {
        if (url == null) return null;
        var m = java.util.regex.Pattern.compile("[?&]utm_term=([^&]+)").matcher(url);
        return m.find() ? term(m.group(1)) : null;
    }

    /** Search queries arrive URL-encoded; empty or unfilled ValueTrack placeholders mean "not provided". */
    static String term(String raw) {
        if (raw == null) return null;
        String t;
        try {
            t = URLDecoder.decode(raw, StandardCharsets.UTF_8).trim();
        } catch (IllegalArgumentException e) {
            t = raw.trim();
        }
        return t.isEmpty() || t.startsWith("{") ? null : t;
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
