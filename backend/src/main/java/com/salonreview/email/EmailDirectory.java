package com.salonreview.email;

import com.salonreview.util.PhoneNumbers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Who an email address belongs to, from every place this business already knows its clients. Local data only. */
@Component
public class EmailDirectory {

    /** Square customers first (staff-verified), then website contacts, CRM leads and Academy requests. */
    private static final String PEOPLE = """
            SELECT 1 AS rank, phone_number AS phone, email_address AS email,
                   NULLIF(trim(concat_ws(' ', given_name, family_name)), '') AS name
              FROM square_customer WHERE business_id = ?
            UNION ALL
            SELECT 2, phone_number, email_address, given_name FROM marketing.contacts WHERE business_id = ?
            UNION ALL
            SELECT 3, phone_number, email, name FROM lead_intake WHERE business_id = ?
            UNION ALL
            SELECT 4, phone, email, name FROM academy_lead WHERE business_id = ?
            """;

    public record Person(String phone, String name) {
    }

    private final JdbcTemplate jdbc;

    public EmailDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty when the address belongs to nobody we know; {@code phone} is null for an email-only client. */
    public Optional<Person> byAddress(long businessId, String address) {
        List<Person> found = jdbc.query("SELECT phone, name FROM (" + PEOPLE + ") p WHERE lower(trim(p.email)) = ? ORDER BY rank",
                (rs, i) -> new Person(phoneKey(rs.getString("phone")), rs.getString("name")),
                businessId, businessId, businessId, businessId, address);
        if (found.isEmpty()) return Optional.empty();
        String phone = found.stream().map(Person::phone).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        String name = found.stream().map(Person::name).filter(n -> n != null && !n.isBlank()).findFirst().orElse(null);
        return Optional.of(new Person(phone, name));
    }

    /** The address to offer for a conversation: the one last written to or from, else the client card's. */
    public Optional<String> addressFor(long businessId, String key) {
        List<String> used = jdbc.queryForList("""
                SELECT lower(CASE WHEN direction = 'IN' THEN from_address ELSE to_address END) FROM email_message
                WHERE business_id = ? AND thread_key = ? ORDER BY created_at DESC LIMIT 1
                """, String.class, businessId, key);
        if (!used.isEmpty()) return Optional.of(used.get(0));
        if (PhoneNumbers.isEmailKey(key)) return Optional.of(key.substring(PhoneNumbers.EMAIL_PREFIX.length()));
        String tail = PhoneNumbers.last10Digits(key);
        if (tail.isEmpty()) return Optional.empty();
        return jdbc.queryForList("SELECT lower(trim(email)) FROM (" + PEOPLE + ") p WHERE coalesce(trim(email), '') <> '' "
                        + "AND right(regexp_replace(coalesce(phone, ''), '\\D', '', 'g'), 10) = ? ORDER BY rank",
                String.class, businessId, businessId, businessId, businessId, tail).stream()
                .filter(a -> EmailAddresses.problem(a) == null).findFirst();
    }

    /** Names for email-only conversations, by conversation key. */
    public Map<String, String> names(long businessId, List<String> keys) {
        Map<String, String> out = new java.util.HashMap<>();
        for (String key : keys) {
            byAddress(businessId, key.substring(PhoneNumbers.EMAIL_PREFIX.length()))
                    .map(Person::name).ifPresent(n -> out.put(key, n));
        }
        return out;
    }

    private static String phoneKey(String raw) {
        return PhoneNumbers.last10Digits(raw).isEmpty() ? null : PhoneNumbers.normalize(raw);
    }
}
