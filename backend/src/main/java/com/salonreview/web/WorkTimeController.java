package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.timecards.WorkTimeService;
import java.time.LocalDate;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Work-time speed for W2 masters: a master sees her own, the owner and managers see all W2 masters. Read only. */
@RestController
public class WorkTimeController {

    private final WorkTimeService service;

    public WorkTimeController(WorkTimeService service) {
        this.service = service;
    }

    /** Under /api/settlements/me, PROVIDER only. */
    @GetMapping("/api/settlements/me/work-time")
    public WorkTimeService.Mine mine(@AuthenticationPrincipal AppUserPrincipal me, @RequestParam(required = false) Integer year, @RequestParam(required = false) Integer month) {
        Long providerId = me.getProviderId();
        if (providerId == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account is not linked to a provider");
        LocalDate today = LocalDate.now();
        return service.mine(providerId, year != null ? year : today.getYear(), month != null ? month : today.getMonthValue());
    }

    /** Under /api/quality, OWNER and MANAGER. */
    @GetMapping("/api/quality/work-time")
    public WorkTimeService.Overview overview() {
        return service.overview();
    }
}
