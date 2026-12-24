package com.salonreview.marketing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Prepares the Google Ads Customer Match list of a business: who is on it, as one-way hashes, and what changed since the last
 * upload. It never sends anything: {@link Upload} is the only way out, and the default implementation only counts.
 *
 * Who is on the list: customers with a paid order for a permanent makeup service. Customers who ever had a health-related
 * service (scars, areola, scalp, stretch marks and the like) are always left out, because Google does not allow Customer Match
 * for sensitive categories. Emails on the suppression list are left out too.
 */
@Service
public class CustomerMatchService {

    static final Pattern PMU_SERVICE = Pattern.compile("(?i)touch-?up|eyebrow|brow|lip |lip$|eyeliner|lash|color booster|bb glow|nano|ombre|powder|combo|neutraliz|microblad|hairstroke");
    static final Pattern SENSITIVE_SERVICE = Pattern.compile("(?i)scar|areola|paramedical|stretch|vitiligo|alopecia|scalp|smp|camouflage|mastectomy|reconstruct|burn|hair loss|trichopigment|rejuvenat");
    public static final String LIST_CLIENTS = "pmu-clients";

    public record Contact(String customerId, String email, String phone) {}

    /** Hashes to add and to remove for one list, split by kind. */
    public record Plan(String listKey, Set<String> addEmails, Set<String> addPhones, Set<String> removeEmails, Set<String> removePhones) {
        public int total() {
            return addEmails.size() + addPhones.size() + removeEmails.size() + removePhones.size();
        }
    }

    /** The way out. The default only logs what would be sent. */
    public interface Upload {
        void send(long businessId, Plan plan);
    }

    private final JdbcTemplate jdbc;

    public CustomerMatchService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static boolean isPmu(String service) {
        return service != null && PMU_SERVICE.matcher(service).find();
    }

    static boolean isSensitive(String service) {
        return service != null && SENSITIVE_SERVICE.matcher(service).find();
    }

    /** Lower case, trimmed; gmail.com and googlemail.com lose their dots and anything after a plus, as Google normalizes them. Null when it is not an address. */
    static String normalizeEmail(String raw) {
        if (raw == null) return null;
        String e = raw.trim().toLowerCase(Locale.ROOT);
        int at = e.indexOf('@');
        if (at <= 0 || at != e.lastIndexOf('@') || at == e.length() - 1 || e.contains(" ")) return null;
        String local = e.substring(0, at), domain = e.substring(at + 1);
        if (domain.equals("gmail.com") || domain.equals("googlemail.com")) {
            int plus = local.indexOf('+');
            if (plus >= 0) local = local.substring(0, plus);
            local = local.replace(".", "");
            domain = "gmail.com";
        }
        return local.isEmpty() ? null : local + "@" + domain;
    }

    /** E.164 for a US number; null when it does not look like a phone number. */
    static String normalizePhone(String raw) {
        if (raw == null) return null;
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() == 10) return "+1" + digits;
        if (digits.length() == 11 && digits.startsWith("1")) return "+" + digits;
        return raw.trim().startsWith("+") && digits.length() >= 8 && digits.length() <= 15 ? "+" + digits : null;
    }

    static String sha256(String value) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Customers who qualify, one row each, with their raw email and phone. */
    public List<Contact> eligibleContacts(long businessId) {
        record Row(String id, String email, String phone, boolean pmu, boolean sensitive) {}
        java.util.Map<String, boolean[]> flags = new java.util.HashMap<>();
        jdbc.query("SELECT o.square_customer_id, l->>'name' FROM square_order o, jsonb_array_elements(o.line_items_json) l "
                + "WHERE o.business_id = ? AND o.state = 'COMPLETED' AND o.square_customer_id IS NOT NULL", rs -> {
            boolean[] f = flags.computeIfAbsent(rs.getString(1), k -> new boolean[2]);
            String name = rs.getString(2);
            if (isPmu(name)) f[0] = true;
            if (isSensitive(name)) f[1] = true;
        }, businessId);
        Set<String> suppressed = new HashSet<>(jdbc.queryForList("SELECT lower(email_address) FROM email_suppression WHERE business_id = ?", String.class, businessId));
        List<Contact> out = new ArrayList<>();
        jdbc.query("SELECT square_customer_id, email_address, phone_number FROM square_customer WHERE business_id = ?", rs -> {
            boolean[] f = flags.get(rs.getString(1));
            if (f == null || !f[0] || f[1]) return;
            String email = normalizeEmail(rs.getString(2));
            if (email != null && suppressed.contains(email)) email = null;
            String phone = normalizePhone(rs.getString(3));
            if (email == null && phone == null) return;
            out.add(new Contact(rs.getString(1), email, phone));
        }, businessId);
        return out;
    }

    /** What would change in the list: everyone eligible now against what was sent before. */
    public Plan plan(long businessId, String listKey) {
        Set<String> emails = new HashSet<>(), phones = new HashSet<>();
        for (Contact c : eligibleContacts(businessId)) {
            if (c.email() != null) emails.add(sha256(c.email()));
            if (c.phone() != null) phones.add(sha256(c.phone()));
        }
        Set<String> sentEmails = sent(businessId, listKey, "EMAIL"), sentPhones = sent(businessId, listKey, "PHONE");
        return new Plan(listKey, minus(emails, sentEmails), minus(phones, sentPhones), minus(sentEmails, emails), minus(sentPhones, phones));
    }

    /** Remembers that the plan went out, so the next night only the difference is sent. */
    public void markSent(long businessId, Plan plan) {
        for (String h : plan.addEmails()) insert(businessId, plan.listKey(), "EMAIL", h);
        for (String h : plan.addPhones()) insert(businessId, plan.listKey(), "PHONE", h);
        for (String h : plan.removeEmails()) delete(businessId, plan.listKey(), "EMAIL", h);
        for (String h : plan.removePhones()) delete(businessId, plan.listKey(), "PHONE", h);
    }

    private Set<String> sent(long businessId, String listKey, String kind) {
        return new HashSet<>(jdbc.queryForList("SELECT member_hash FROM customer_match_member WHERE business_id = ? AND list_key = ? AND kind = ?", String.class, businessId, listKey, kind));
    }

    private void insert(long businessId, String listKey, String kind, String hash) {
        jdbc.update("INSERT INTO customer_match_member (business_id, list_key, member_hash, kind) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING", businessId, listKey, hash, kind);
    }

    private void delete(long businessId, String listKey, String kind, String hash) {
        jdbc.update("DELETE FROM customer_match_member WHERE business_id = ? AND list_key = ? AND kind = ? AND member_hash = ?", businessId, listKey, kind, hash);
    }

    private static Set<String> minus(Set<String> a, Set<String> b) {
        Set<String> out = new HashSet<>(a);
        out.removeAll(b);
        return out;
    }
}
