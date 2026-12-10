package com.salonreview.attachment;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;

/** The one way a stored file leaves the server: never sniffed, never rendered as a page. */
public final class AttachmentResponses {

    private AttachmentResponses() {
    }

    public static ResponseEntity<byte[]> of(AttachmentFile file, boolean download, CacheControl cache) {
        String name = AttachmentPolicy.cleanName(file.name());
        String type = AttachmentPolicy.contentType(file.contentType(), name);
        boolean inline = !download && AttachmentPolicy.showsInBrowser(type, name);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(inline || !AttachmentPolicy.isDangerous(name) ? type : "application/octet-stream"))
                .cacheControl(cache)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, (inline ? ContentDisposition.inline() : ContentDisposition.attachment())
                        .filename(name, StandardCharsets.UTF_8).build().toString());
        // The browser's PDF viewer does not start inside a sandbox; nothing else needs scripts at all.
        if (!type.equals("application/pdf")) response.header("Content-Security-Policy", "default-src 'none'; sandbox");
        return response.body(file.data());
    }
}
