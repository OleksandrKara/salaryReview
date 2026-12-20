package com.salonreview.web;

import com.salonreview.square.QualityRegisterService;
import com.salonreview.square.QualityRegisterService.Register;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Free fixes and redos for owner and managers (gated in SecurityConfig). */
@RestController
@RequestMapping("/api/quality")
public class QualityRegisterController {

    private final QualityRegisterService quality;

    public QualityRegisterController(QualityRegisterService quality) {
        this.quality = quality;
    }

    @GetMapping("/register")
    public Register register(@RequestParam(defaultValue = "90") int days) {
        return quality.register(days);
    }
}
