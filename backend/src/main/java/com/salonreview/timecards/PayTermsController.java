package com.salonreview.timecards;

import com.salonreview.config.CurrentBusinessContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Owner-only: how a W2 employee paid a percentage of revenue is paid. Under /admin, so the security rules already keep it to owners. */
@RestController
@RequestMapping("/api/timecards/admin/providers/{id}/pay-terms")
public class PayTermsController {

    public record TermsRequest(BigDecimal percent, Integer downtimeRateCents, Integer bonusThreshold, Integer bonusCents,
                               BigDecimal guaranteePercent, String revenueBasis, String effectiveFrom) {}

    public record TermsView(boolean set, BigDecimal percent, Integer downtimeRateCents, Integer bonusThreshold,
                            Integer bonusCents, BigDecimal guaranteePercent, String revenueBasis, String effectiveFrom,
                            int minimumWageCents) {}

    private final CurrentBusinessContext business;
    private final PayTermsService terms;

    public PayTermsController(CurrentBusinessContext business, PayTermsService terms) {
        this.business = business;
        this.terms = terms;
    }

    @GetMapping
    public TermsView get(@PathVariable Long id) {
        return view(id);
    }

    @PutMapping
    public TermsView put(@PathVariable Long id, @RequestBody TermsRequest r) {
        if (r.percent() == null || r.downtimeRateCents() == null || r.effectiveFrom() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Percent, downtime rate and start date are required");
        }
        LocalDate from;
        try {
            from = LocalDate.parse(r.effectiveFrom());
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid start date");
        }
        terms.start(business.id(), id, r.percent(), r.downtimeRateCents(),
                r.bonusThreshold() == null ? 30 : r.bonusThreshold(), r.bonusCents() == null ? 1000 : r.bonusCents(),
                r.guaranteePercent(), r.revenueBasis() == null ? "GROSS" : r.revenueBasis(), from);
        return view(id);
    }

    private TermsView view(Long id) {
        int min = terms.minimumWageCents(LocalDate.now(TimecardDayService.RULES.zone()));
        return terms.latest(business.id(), id)
                .map(s -> new TermsView(true, s.terms().percent(), s.terms().downtimeRateCents(), s.terms().bonusThreshold(),
                        s.terms().bonusCents(), s.terms().guaranteePercent(), s.revenueBasis(), s.effectiveFrom().toString(), min))
                .orElse(new TermsView(false, null, null, null, null, null, "GROSS", null, min));
    }
}
