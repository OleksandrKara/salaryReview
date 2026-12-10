package com.salonreview.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * A file on a message: an MMS attachment of an {@link SmsMessage} or an email attachment ({@code email_message}), exactly
 * one of the two. Stored as {@code bytea} (same convention as {@link StaffDocument#getFileData()}); the table keeps its
 * V69 name, see V256. {@link #accessToken} is the public identifier of an MMS file only (dashboard and Twilio fetch it
 * with no session); email files are served only to signed-in staff of the business, by id.
 */
@Entity
@Table(name = "sms_message_media")
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor @Builder
public class MessageAttachment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "sms_message_id")
    private Long smsMessageId;

    @Column(name = "email_message_id")
    private Long emailMessageId;

    @Column(name = "file_name")
    private String fileName;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "content_type", nullable = false)
    private String contentType;

    @Column(name = "file_data", nullable = false)
    private byte[] fileData;

    @Column(name = "access_token", nullable = false)
    private String accessToken;

    @Column(name = "created_at", nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();
}
