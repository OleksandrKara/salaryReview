package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.timecards.LevelsService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Levels of hourly (W2) masters: a master sees her own, the owner and managers see everyone, only the owner sets a level. */
@RestController
public class LevelsController {

    private final LevelsService service;

    public LevelsController(LevelsService service) {
        this.service = service;
    }

    /** Under /api/settlements/me, PROVIDER only. */
    @GetMapping("/api/settlements/me/growth")
    public LevelsService.Growth mine(@AuthenticationPrincipal AppUserPrincipal me) {
        if (me.getProviderId() == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account is not linked to a provider");
        return service.growth(me.getProviderId());
    }

    /** Under /api/quality, OWNER and MANAGER. */
    @GetMapping("/api/quality/growth")
    public List<LevelsService.Growth> overview() {
        return service.overview();
    }

    public record SetLevel(Long providerId, Integer level) {}

    /** Under /api/owner, OWNER only. A null level clears it. */
    @PutMapping("/api/owner/provider-level")
    public void set(@AuthenticationPrincipal AppUserPrincipal me, @RequestBody SetLevel req) {
        if (req.providerId() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "providerId is required");
        service.setLevel(req.providerId(), req.level(), me.getUsername());
    }
}
