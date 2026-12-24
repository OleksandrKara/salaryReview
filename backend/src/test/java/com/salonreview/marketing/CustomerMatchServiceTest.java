package com.salonreview.marketing;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class CustomerMatchServiceTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerMatchService service;

    @Test
    @DisplayName("emails and phones are normalized the way Google does before hashing")
    void normalizes() {
        assertThat(CustomerMatchService.normalizeEmail("  Jane.Doe+promo@GMAIL.com ")).isEqualTo("janedoe@gmail.com");
        assertThat(CustomerMatchService.normalizeEmail("Anna@Example.COM")).isEqualTo("anna@example.com");
        assertThat(CustomerMatchService.normalizeEmail("not an email")).isNull();
        assertThat(CustomerMatchService.normalizePhone("(619) 218-8542")).isEqualTo("+16192188542");
        assertThat(CustomerMatchService.normalizePhone("1-619-218-8542")).isEqualTo("+16192188542");
        assertThat(CustomerMatchService.normalizePhone("123")).isNull();
        assertThat(CustomerMatchService.sha256("a@b.com")).hasSize(64);
    }

    @Test
    @DisplayName("health-related services keep a client off the list, nails-only clients are not on it, and the plan is only the difference")
    void listAndPlan() {
        long b = businesses.saveAndFlush(Business.builder().name("CM").shortCode("cm-" + System.nanoTime()).timezone("America/Los_Angeles").active(true).build()).getId();
        String[][] people = {{"C1", "brows@example.com", "6195550001", "Eyebrows Powder&Ombre Technique"},
                {"C2", "scar@example.com", "6195550002", "Scar Camouflage"},
                {"C3", "nails@example.com", "6195550003", "Nails Regular Manicure Gel-Overlay"},
                {"C4", "lips@example.com", "6195550004", "Lip Blush Tattoo by Anna"}};
        for (String[] p : people) {
            jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name, email_address, phone_number) VALUES (?, ?, 'X', 'Y', ?, ?)", b, p[0], p[1], p[2]);
            jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, line_items_json) VALUES (?, ?, ?, 'COMPLETED', now(), ?::jsonb)",
                    b, "O-" + p[0], p[0], "[{\"name\":\"" + p[3] + "\"}]");
        }
        // C1 also had a scar service earlier, so C1 is out as well
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, line_items_json) VALUES (?, 'O-C1b', 'C1', 'COMPLETED', now(), '[{\"name\":\"Scar camouflage\"}]'::jsonb)", b);
        jdbc.update("INSERT INTO email_suppression (business_id, email_address, reason) VALUES (?, 'lips@example.com', 'UNSUBSCRIBED')", b);
        var contacts = service.eligibleContacts(b);
        assertThat(contacts).hasSize(1);                                  // only C4
        assertThat(contacts.get(0).customerId()).isEqualTo("C4");
        assertThat(contacts.get(0).email()).isNull();                      // suppressed email, phone still counts
        assertThat(contacts.get(0).phone()).isEqualTo("+16195550004");
        var plan = service.plan(b, CustomerMatchService.LIST_CLIENTS);
        assertThat(plan.addPhones()).hasSize(1);
        assertThat(plan.addEmails()).isEmpty();
        service.markSent(b, plan);
        assertThat(service.plan(b, CustomerMatchService.LIST_CLIENTS).total()).isZero();
        // a person who leaves the list (scar service later) is removed on the next plan
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, line_items_json) VALUES (?, 'O-C4b', 'C4', 'COMPLETED', now(), '[{\"name\":\"Areola Tattoo\"}]'::jsonb)", b);
        var after = service.plan(b, CustomerMatchService.LIST_CLIENTS);
        assertThat(after.removePhones()).hasSize(1);
        assertThat(after.addPhones()).isEmpty();
    }
}
