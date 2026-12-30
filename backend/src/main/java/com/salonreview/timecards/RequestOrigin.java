package com.salonreview.timecards;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** IP address and device of the request that caused an audited time record change; null outside a web request. */
final class RequestOrigin {

    private RequestOrigin() {}

    record Origin(String ip, String userAgent) {}

    static Origin current() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes sra)) return new Origin(null, null);
        HttpServletRequest req = sra.getRequest();
        String forwarded = req.getHeader("X-Forwarded-For");
        String ip = forwarded != null && !forwarded.isBlank() ? forwarded.split(",")[0].trim() : req.getRemoteAddr();
        return new Origin(clip(ip, 64), clip(req.getHeader("User-Agent"), 300));
    }

    static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
