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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code -Dagreement.preview.dir=/tmp/x} also writes the PDF and page images for a look. */
class AgreementPdfTest {

    private final AgreementPdf pdf = new AgreementPdf();

    @Test
    @DisplayName("every clause of the text file is printed, numbered in sections 1 to 7")
    void wording() throws IOException {
        String source;
        try (var in = getClass().getClassLoader().getResourceAsStream("agreement/enrollment-agreement.txt")) {
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (PDDocument doc = Loader.loadPDF(pdf.render().pdf())) {
            String printed = squash(new PDFTextStripper().getText(doc).replaceAll("Page \\d+ of \\d+", ""));
            for (String line : source.split("\\R")) {
                String text = line.replaceFirst("^(#+|-) ", "").replace("**", "");
                if (text.startsWith("@")) continue;
                for (String part : text.split("\\{\\{[a-z_]+}}")) {
                    assertThat(printed).contains(squash(part));
                }
            }
            for (int section = 1; section <= 7; section++) assertThat(printed).contains(section + ".1");
            assertThat(printed).doesNotContain("{{").doesNotContain("Tochecke").doesNotContain("draftforreview");
        }
    }

    @Test
    @DisplayName("one field per CRM value plus signature and date, inside the page and not overlapping")
    void fields() throws IOException {
        List<AgreementPdf.Field> fields = pdf.render().fields();
        assertThat(fields).extracting(AgreementPdf.Field::name).containsExactlyInAnyOrder("student_name",
                "student_email", "certificate_name", "course_name", "start_date", "tuition", "deposit", "balance",
                "balance_due_date", "student_signature", "student_signed_date");
        try (PDDocument doc = Loader.loadPDF(pdf.render().pdf())) {
            for (AgreementPdf.Field f : fields) {
                assertThat(f.page()).isBetween(0, doc.getNumberOfPages() - 1);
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
            String dir = System.getProperty("agreement.preview.dir");
            if (dir != null) {
                Files.write(Path.of(dir, "agreement.pdf"), pdf.render().pdf());
                PDFRenderer renderer = new PDFRenderer(doc);
                for (int i = 0; i < doc.getNumberOfPages(); i++) {
                    var image = renderer.renderImageWithDPI(i, 80);
                    var g = image.createGraphics();
                    g.setColor(new java.awt.Color(0, 90, 255, 90));
                    for (AgreementPdf.Field f : fields) {
                        if (f.page() != i) continue;
                        double s = 80 / 72.0;
                        g.fillRect((int) (f.x() * s), (int) (f.y() * s), (int) (f.width() * s), (int) (f.height() * s));
                    }
                    g.dispose();
                    ImageIO.write(image, "png", new File(dir, "page" + (i + 1) + ".png"));
                }
            }
        }
    }

    @Test
    @DisplayName("CRM values are locked, the student's own fields are required")
    void signNowDefinition() {
        for (AgreementPdf.Field f : pdf.render().fields()) {
            var definition = f.toSignNow(f.fromCrm() ? "value" : null);
            assertThat(definition).containsEntry("role", "Student").containsEntry("required", !f.fromCrm());
            if (f.fromCrm()) {
                assertThat(definition).containsEntry("prefilled_text", "value")
                        .containsEntry("lock_to_sign_prefill", true);
                assertThat(f.toSignNow(null)).doesNotContainKeys("prefilled_text", "lock_to_sign_prefill");
            } else {
                assertThat(definition).doesNotContainKey("prefilled_text");
            }
        }
        assertThat(pdf.version()).hasSize(16).isEqualTo(new AgreementPdf().version());
    }

    private static String squash(String value) {
        return value.replaceAll("\\s+", "");
    }
}
