package com.salonreview.email;

/** One business's decrypted mailbox settings. Never serialized and never printed with its secrets. */
public record Mailbox(long businessId, Provider provider, String fromAddress, String fromName, String signature,
                      String serviceAccountJson, String smtpHost, int smtpPort, String imapHost, int imapPort,
                      String password, boolean sendingEnabled, int dailyLimit) {

    public enum Provider { GMAIL, SMTP }

    /** Has everything needed to hand a message to the mail server. */
    public boolean canSend() {
        if (fromAddress == null) return false;
        return provider == Provider.GMAIL ? serviceAccountJson != null : smtpHost != null && password != null;
    }

    public boolean canReceive() {
        if (fromAddress == null) return false;
        return provider == Provider.GMAIL ? serviceAccountJson != null : imapHost != null && password != null;
    }

    @Override
    public String toString() {
        return "Mailbox[business=" + businessId + ", " + provider + ", secrets hidden]";
    }
}
