package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.square.QualityRegisterService;
import com.salonreview.square.RetentionAnalyticsService;
import com.salonreview.web.dto.RetentionReport;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** A master's own quality page: her fixes and redos for the month, and her client retention. Under /api/settlements/me, PROVIDER only. */
@RestController
@RequestMapping("/api/settlements/me/quality")
public class MyQualityController {

    private final QualityRegisterService quality;
    private final RetentionAnalyticsService retention;
    private final JdbcTemplate jdbc;

    public MyQualityController(QualityRegisterService quality, RetentionAnalyticsService retention, JdbcTemplate jdbc) {
        this.quality = quality;
        this.retention = retention;
        this.jdbc = jdbc;
    }

    public record Retention(int clientsSeen, int newToProvider, int returningToProvider, BigDecimal sameDayRebookRate, int cohortSize,
                            BigDecimal providerRetention, boolean cohortMatured, int windowDays) {}

    public record MyQuality(QualityRegisterService.MyMonth month, Retention retention) {}

    @GetMapping
    public MyQuality mine(@AuthenticationPrincipal AppUserPrincipal me, @RequestParam(required = false) Integer year, @RequestParam(required = false) Integer month) {
        Long providerId = me.getProviderId();
        if (providerId == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account is not linked to a provider");
        LocalDate today = LocalDate.now();
        int y = year != null ? year : today.getYear();
        int m = month != null ? month : today.getMonthValue();
        List<String> refs = jdbc.queryForList("SELECT square_team_member_id FROM provider_square_member WHERE provider_id = ?", String.class, providerId);
        RetentionReport report = retention.report(y, m);
        Retention r = report.providers().stream().filter(p -> refs.contains(p.providerRef())).findFirst()
                .map(p -> new Retention(p.clientsSeen(), p.newToProvider(), p.returningToProvider(), p.sameDayRebookRate(), p.cohortSize(),
                        p.providerRetention(), p.cohortMatured(), report.retentionWindowDays()))
                .orElse(null);
        return new MyQuality(quality.myMonth(providerId, y, m), r);
    }
}
