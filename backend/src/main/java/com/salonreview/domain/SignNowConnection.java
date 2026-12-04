package com.salonreview.domain;

import com.salonreview.signnow.SignNowEnvironment;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * One business's SignNow connection. {@link #clientSecretEncrypted} and
 * {@link #refreshTokenEncrypted} are AES-GCM ciphertext
 * ({@code com.salonreview.config.SeoCredentialCipher}), never plaintext. The SignNow password is
 * never stored. A row without a refresh token is saved credentials that are not connected yet.
 */
@Entity
@Table(name = "signnow_connection")
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor @Builder
public class SignNowConnection {

    @Id
    @Column(name = "business_id")
    private Long businessId;

    @Enumerated(EnumType.STRING)
    @Column(name = "environment", nullable = false)
    @Builder.Default
    private SignNowEnvironment environment = SignNowEnvironment.SANDBOX;

    @Column(name = "client_id")
    private String clientId;

    @Column(name = "client_secret_encrypted")
    private String clientSecretEncrypted;

    @Column(name = "refresh_token_encrypted")
    private String refreshTokenEncrypted;

    /** As reported by SignNow's {@code GET /user}, so the owner can see which account is linked. */
    @Column(name = "account_email")
    private String accountEmail;

    @Column(name = "connected_at")
    private Instant connectedAt;

    @Column(name = "last_checked_at")
    private Instant lastCheckedAt;

    @Column(name = "last_error")
    private String lastError;

    /** The fixed template of the first agreement version. No longer created; deleted from SignNow by the
     * next test agreement. */
    @Column(name = "agreement_template_id")
    private String agreementTemplateId;

    /** Hash of the text and field layout the template was built from. */
    @Column(name = "agreement_template_version")
    private String agreementTemplateVersion;

    @Column(name = "agreement_template_created_at")
    private Instant agreementTemplateCreatedAt;
}
