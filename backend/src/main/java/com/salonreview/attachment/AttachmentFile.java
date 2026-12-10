package com.salonreview.attachment;

/** A file in memory: on its way into a message, or read back to be served. */
public record AttachmentFile(String name, String contentType, byte[] data) {
}
