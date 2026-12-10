package com.salonreview.sms;

import com.salonreview.attachment.AttachmentFile;
import com.salonreview.attachment.AttachmentResponses;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/**
 * Serves a stored MMS photo by its opaque {@link com.salonreview.domain.MessageAttachment#getAccessToken()} — unauthenticated
 * ({@code permitAll()} in {@link com.salonreview.config.SecurityConfig}), same shape as the
 * click-tracked {@code /r/{token}} short link: no session/auth header, so both the manager
 * dashboard's plain {@code <img src>} tags and Twilio's own outbound-media-fetch requests (see
 * {@code TwilioSmsClient#send} with {@code mediaUrls}) can retrieve it. Not enumerable — the token
 * is a {@link ClickTokens}-generated random string, not the row's own id.
 */
@RestController
public class SmsMediaController {

    private final SmsMediaService mediaService;

    public SmsMediaController(SmsMediaService mediaService) {
        this.mediaService = mediaService;
    }

    @GetMapping("/api/public/sms-media/{token}")
    public ResponseEntity<byte[]> get(@PathVariable String token,
                                     @RequestParam(defaultValue = "false") boolean download) {
        return mediaService.get(token)
                .map(m -> AttachmentResponses.of(new AttachmentFile(
                                m.getFileName() == null ? "mms-" + m.getId() + extension(m.getContentType()) : m.getFileName(),
                                m.getContentType(), m.getFileData()),
                        download, CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    private static String extension(String contentType) {
        String sub = contentType.substring(contentType.indexOf('/') + 1).replaceAll("[^a-z0-9]", "");
        return sub.isEmpty() ? "" : "." + sub;
    }
}
