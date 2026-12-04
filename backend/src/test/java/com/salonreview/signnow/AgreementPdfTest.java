package com.salonreview.signnow;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code -Dagreement.preview.dir=/tmp/x} also writes a PDF and page images per course for a look. */
class AgreementPdfTest {

    private final AgreementPdf pdf = new AgreementPdf();
    private final FakeCatalog site = new FakeCatalog(Instant.parse("2026-12-04T20:00:00Z"));
    private final AgreementCourseCatalog catalog = site.catalog();

    private static Map<String, String> values(String course) {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("student_name", "Jane Fake");
        v.put("student_email", "jane@example.com");
        v.put("certificate_name", "Jane Fake");
        v.put("course_name", course);
        v.put("start_date", "January 25, 2027");
        v.put("tuition", "$2,470");
        v.put("deposit", "$1,000");
        v.put("balance", "$1,470");
        v.put("balance_due_date", "January 11, 2027");
        v.put("course_snapshot_date", "December 4, 2026");
        return v;
    }

    private AgreementCourseCatalog.Snapshot snapshot(String slug) {
        return catalog.snapshot(catalog.catalog(), slug);
    }

    private AgreementPdf.Rendered render(String slug) {
        var snapshot = snapshot(slug);
        return pdf.render(values(snapshot.course().name()), snapshot);
    }

    private static String pageText(PDDocument doc, int from, int to) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(from);
        stripper.setEndPage(to);
        return squash(stripper.getText(doc).replaceAll("Page \\d+ of \\d+", ""));
    }

    private static String source() throws IOException {
        try (var in = AgreementPdfTest.class.getClassLoader()
                .getResourceAsStream("agreement/enrollment-agreement.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("every line of the text file is printed, ten numbered sections, no placeholder left over")
    void wording() throws IOException {
        try (PDDocument doc = Loader.loadPDF(render(FakeCatalog.BROWS).pdf())) {
            String printed = pageText(doc, 1, doc.getNumberOfPages() - 1)
                    // The two later uses of the due date are printed into the page.
                    .replace(squash("January 11, 2027"), "");
            for (String line : source().split("\\R")) {
                String text = line.replaceFirst("^(#+|-) ", "").replace("**", "");
                if (text.startsWith("@")) continue;
                for (String part : text.split("\\{\\{[a-z_]+}}")) {
                    assertThat(printed).contains(squash(part));
                }
            }
            for (int section = 1; section <= 10; section++) assertThat(printed).contains(section + ".1");
            assertThat(printed).doesNotContain("{{").doesNotContain("[").doesNotContain("Decision2");
        }
    }

    @Test
    @DisplayName("the balance due date is a field once and printed text in both refund headings")
    void repeatedDueDate() throws IOException {
        AgreementPdf.Rendered rendered = render(FakeCatalog.BROWS);
        assertThat(rendered.fields()).filteredOn(f -> f.name().equals("balance_due_date")).hasSize(1);
        try (PDDocument doc = Loader.loadPDF(rendered.pdf())) {
            assertThat(pageText(doc, 1, doc.getNumberOfPages())).contains(squash("Cancellation before January 11, 2027."),
                    squash("From January 11, 2027. From the balance due date"));
        }
    }

    @Test
    @DisplayName("Schedule A is the last page, one page for every course, in the website's own words")
    void scheduleA() throws IOException {
        int withoutSchedule = -1;
        for (AgreementCourseCatalog.Course course : catalog.catalog().courses()) {
            var snapshot = snapshot(course.slug());
            AgreementPdf.Rendered rendered = pdf.render(values(course.name()), snapshot);
            try (PDDocument doc = Loader.loadPDF(rendered.pdf())) {
                int pages = doc.getNumberOfPages();
                if (withoutSchedule < 0) withoutSchedule = pages - 1;
                assertThat(pages).as(course.slug()).isEqualTo(withoutSchedule + 1);
                String last = pageText(doc, pages, pages).replace("•", "");
                assertThat(last).startsWith(squash("Schedule A: Course Description"))
                        .contains(squash("Course: " + course.name()), squash("Format: " + course.mode()),
                                squash("Duration: " + course.duration()),
                                squash("List price on the website: " + AgreementService.money(course.price())),
                                squash("Source: https://site.test/academy/courses/" + course.slug() + "/")
                                        .substring(0, 40),
                                squash("Captured: December 4, 2026"), snapshot.sha256());
                for (var day : course.days()) {
                    assertThat(last).contains(squash(day.title()));
                    for (String point : day.points()) assertThat(last).contains(squash(point));
                }
                for (String line : course.program()) assertThat(last).contains(squash(line));
                for (String line : course.kit()) assertThat(last).contains(squash(line));
                assertThat(last).doesNotContain("Marketingstatements");
                if (course.classHours() != null) {
                    assertThat(last).contains(squash("In-person class time: " + course.classHours() + " hours"));
                }
                preview(course.slug(), rendered, doc);
            }
        }
    }

    @Test
    @DisplayName("fields: CRM values, the two checkboxes, signature and date, inside the page, not overlapping")
    void fields() throws IOException {
        AgreementPdf.Rendered rendered = render(FakeCatalog.BROWS);
        List<AgreementPdf.Field> fields = rendered.fields();
        assertThat(fields).extracting(AgreementPdf.Field::name).containsExactlyInAnyOrder("student_name",
                "student_email", "certificate_name", "course_name", "start_date", "tuition", "deposit", "balance",
                "balance_due_date", "course_snapshot_date", "refund_ack", "promo_consent", "student_signature",
                "student_signed_date");
        try (PDDocument doc = Loader.loadPDF(rendered.pdf())) {
            for (AgreementPdf.Field f : fields) {
                assertThat(f.page()).isBetween(0, doc.getNumberOfPages() - 2);
                assertThat(f.x()).isGreaterThanOrEqualTo(50);
                assertThat(f.x() + f.width()).isLessThanOrEqualTo(612 - 50);
                assertThat(f.y() + f.height()).isLessThanOrEqualTo(792 - 40);
                for (AgreementPdf.Field other : fields) {
                    boolean overlap = other != f && other.page() == f.page()
                            && f.x() < other.x() + other.width() && other.x() < f.x() + f.width()
                            && f.y() < other.y() + other.height() && other.y() < f.y() + f.height();
                    assertThat(overlap).as(f.name() + " / " + other.name()).isFalse();
                }
            }
        }
    }

    @Test
    @DisplayName("CRM values are locked; the refund checkbox is required, the photo one optional")
    void signNowDefinition() {
        for (AgreementPdf.Field f : render(FakeCatalog.BROWS).fields()) {
            var definition = f.toSignNow(f.fromCrm() ? "value" : null);
            assertThat(definition).containsEntry("role", "Student");
            if (f.fromCrm()) {
                assertThat(definition).containsEntry("prefilled_text", "value")
                        .containsEntry("lock_to_sign_prefill", true).containsEntry("required", false);
                assertThat(f.toSignNow(null)).doesNotContainKeys("prefilled_text", "lock_to_sign_prefill");
            } else {
                assertThat(definition).doesNotContainKey("prefilled_text")
                        .containsEntry("required", !f.name().equals("promo_consent"));
            }
            if (f.name().equals("refund_ack") || f.name().equals("promo_consent")) {
                assertThat(definition).containsEntry("type", "checkbox");
            }
        }
        assertThat(pdf.version()).hasSize(16).isEqualTo(new AgreementPdf().version());
    }

    @Test
    @DisplayName("a character the PDF cannot print stops the agreement instead of changing the text")
    void unprintable() {
        site.edit(FakeCatalog.BROWS, c -> c.put("duration", "2 days → 3 days"));
        assertThatThrownBy(() -> render(FakeCatalog.BROWS)).isInstanceOf(AgreementException.class)
                .hasMessageContaining("U+2192");
    }

    private void preview(String slug, AgreementPdf.Rendered rendered, PDDocument doc) throws IOException {
        String dir = System.getProperty("agreement.preview.dir");
        if (dir == null) return;
        Files.write(Path.of(dir, slug + ".pdf"), rendered.pdf());
        PDFRenderer renderer = new PDFRenderer(doc);
        for (int i = 0; i < doc.getNumberOfPages(); i++) {
            if (!slug.equals(FakeCatalog.BROWS) && i < doc.getNumberOfPages() - 1) continue;
            var image = renderer.renderImageWithDPI(i, 80);
            var g = image.createGraphics();
            g.setColor(new java.awt.Color(0, 90, 255, 70));
            for (AgreementPdf.Field f : rendered.fields()) {
                if (f.page() != i) continue;
                double s = 80 / 72.0;
                g.fillRect((int) (f.x() * s), (int) (f.y() * s), (int) (f.width() * s), (int) (f.height() * s));
            }
            g.dispose();
            ImageIO.write(image, "png", new File(dir, slug + "-page" + (i + 1) + ".png"));
        }
    }

    private static String squash(String value) {
        return value.replaceAll("\\s+", "");
    }
}
