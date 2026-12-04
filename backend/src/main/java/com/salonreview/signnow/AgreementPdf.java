package com.salonreview.signnow;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders one enrollment agreement: the wording of
 * {@code resources/agreement/enrollment-agreement.txt} with the Academy logo, followed by Schedule A
 * made from the course snapshot, and remembers where every SignNow field sits on the page. The
 * wording lives only in the text file; changing it (or the layout) changes {@link #version()}.
 *
 * <p>Text file markup: {@code # title}, {@code ## section}, {@code - numbered clause},
 * {@code @signature}, {@code **Label:** text} and {@code {{field}}} placeholders. A line that starts
 * with a checkbox placeholder is a checkbox with its sentence. A value used a second time is printed
 * into the page itself, because a SignNow field exists only once.
 */
@Component
public class AgreementPdf {

    /** Bump when the drawing code moves a field. */
    private static final int LAYOUT = 3;
    static final String ROLE = "Student";
    /** SignNow's MM/DD/YYYY text validator. */
    static final String DATE_VALIDATOR = "13435fa6c2a17f83177fcbb5c4a9376ce85befeb";
    static final String SIGNATURE = "student_signature";
    static final String SIGNED_DATE = "student_signed_date";
    /** The student cannot finish signing without ticking it. */
    static final String REFUND_ACK = "refund_ack";
    /** The student's free choice about promotional photos and video. */
    static final String PROMO_CONSENT = "promo_consent";
    private static final Set<String> CHECKBOXES = Set.of(REFUND_ACK, PROMO_CONSENT);
    private static final int BOX = 12;
    private static final float BOX_INDENT = 44;

    /** Field widths in points, sized for the longest realistic value. */
    private static final Map<String, Integer> WIDTHS = Map.of(
            "student_name", 180, "student_email", 200, "certificate_name", 190, "course_name", 260,
            "start_date", 100, "tuition", 56, "deposit", 56, "balance", 56, "balance_due_date", 100,
            "course_snapshot_date", 100);

    private static final float PAGE_W = PDRectangle.LETTER.getWidth();
    private static final float PAGE_H = PDRectangle.LETTER.getHeight();
    private static final float MARGIN = 60;
    private static final float BOTTOM = 58;
    private static final float BODY = 10;
    private static final float LEADING = 14.5f;
    private static final float INDENT = 24;
    private static final int FIELD_H = 13;
    /** SignNow writes a value at the top of its box: this far below the baseline the box has to
     * end for the value to sit on the line of the surrounding text (measured on a live document). */
    private static final int FIELD_DROP = 6;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([a-z_]+)}}");

    /** One SignNow field. {@code x}/{@code y} are points from the top left corner of the page. */
    public record Field(String name, String type, int page, int x, int y, int width, int height) {
        /** True for a value filled from the CRM; the others are the student's own. */
        public boolean fromCrm() {
            return WIDTHS.containsKey(name);
        }

        public boolean checkbox() {
            return CHECKBOXES.contains(name);
        }

        /** Whether SignNow refuses to finish the signature while this field is empty. */
        public boolean required() {
            return !fromCrm() && !PROMO_CONSENT.equals(name);
        }

        /** The SignNow field definition. A CRM value is printed locked, so the signer cannot edit it. */
        public Map<String, Object> toSignNow(String value) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("type", type);
            f.put("name", name);
            f.put("role", ROLE);
            f.put("page_number", page);
            f.put("x", x);
            f.put("y", y);
            f.put("width", width);
            f.put("height", height);
            f.put("required", required());
            if (SIGNED_DATE.equals(name)) {
                f.put("label", "Date");
                f.put("validator_id", DATE_VALIDATOR);
                f.put("lock_to_sign_date", true);
            } else if (fromCrm()) {
                f.put("label", name);
                if (value != null) {
                    f.put("prefilled_text", value);
                    f.put("lock_to_sign_prefill", true);
                }
            }
            return f;
        }
    }

    public record Rendered(byte[] pdf, List<Field> fields) {
    }

    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

    private final String text = new String(resource("agreement/enrollment-agreement.txt"), StandardCharsets.UTF_8);
    private final byte[] logo = resource("agreement/logo.png");

    /**
     * @param values   the text of every CRM field
     * @param schedule the course as it stood when the agreement was made: Schedule A, the last page
     */
    public Rendered render(Map<String, String> values, AgreementCourseCatalog.Snapshot schedule) {
        try {
            return new Layout(values).draw(schedule);
        } catch (IOException e) {
            throw new UncheckedIOException("The agreement PDF could not be generated", e);
        }
    }

    /** Hash of the wording and of the layout. */
    public String version() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((LAYOUT + "\n" + text).getBytes(StandardCharsets.UTF_8));
            digest.update(logo);
            return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] resource(String path) {
        try (InputStream in = AgreementPdf.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing resource " + path);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A paragraph of Schedule A; {@code gap} is the space above it, in lines. */
    private record Block(String text, boolean bold, boolean bullet, float gap) {
    }

    /** A word, or a field placeholder; {@code glue} means no space before it. */
    private record Token(String word, String field, PDFont font, boolean glue) {
    }

    private final class Layout {
        private final PDDocument doc = new PDDocument();
        private final PDFont regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        private final PDFont bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
        private final List<Field> fields = new ArrayList<>();
        private PDPageContentStream out;
        /** Baseline of the next line, in PDF coordinates (from the bottom). */
        private float y;
        private int section;
        private int clause;
        private final Map<String, String> values;
        private final Set<String> placed = new HashSet<>();

        Layout(Map<String, String> values) {
            this.values = values;
        }

        Rendered draw(AgreementCourseCatalog.Snapshot schedule) throws IOException {
            try (doc) {
                newPage();
                header();
                for (String line : text.split("\\R")) {
                    if (line.isBlank()) continue;
                    if (line.startsWith("## ")) {
                        heading(line.substring(3));
                    } else if (line.startsWith("# ")) {
                        title(line.substring(2));
                    } else if (line.startsWith("- ")) {
                        String number = section + "." + (++clause);
                        List<Token> tokens = tokens(line.substring(2));
                        room(lines(tokens, INDENT) * LEADING);
                        text(regular, BODY, MARGIN, y, number);
                        paragraph(tokens, INDENT);
                        y -= 3;
                    } else if (line.equals("@signature")) {
                        signature();
                    } else if (checkboxLine(line) != null) {
                        checkbox(checkboxLine(line), line.substring(line.indexOf("}}") + 2).trim());
                    } else {
                        List<Token> tokens = tokens(line);
                        room(lines(tokens, 0) * LEADING);
                        paragraph(tokens, 0);
                        y -= 4;
                    }
                }
                schedule(schedule);
                out.close();
                footers();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                doc.save(bytes);
                return new Rendered(bytes.toByteArray(), List.copyOf(fields));
            }
        }

        private void newPage() throws IOException {
            if (out != null) out.close();
            PDPage page = new PDPage(PDRectangle.LETTER);
            doc.addPage(page);
            out = new PDPageContentStream(doc, page);
            y = PAGE_H - MARGIN;
        }

        private void room(float needed) throws IOException {
            if (y - needed + LEADING < BOTTOM) newPage();
        }

        private void header() throws IOException {
            PDImageXObject image = PDImageXObject.createFromByteArray(doc, logo, "logo");
            float width = 250;
            float height = width * image.getHeight() / image.getWidth();
            float top = PAGE_H - 42;
            out.drawImage(image, (PAGE_W - width) / 2, top - height, width, height);
            y = top - height - 34;
        }

        private void title(String title) throws IOException {
            float width = bold.getStringWidth(title) / 1000 * 15;
            text(bold, 15, (PAGE_W - width) / 2, y, title);
            y -= 26;
        }

        private void heading(String heading) throws IOException {
            section++;
            clause = 0;
            // Never leave a heading at the bottom of a page without its first clause.
            room(LEADING * 4);
            y -= 6;
            text(bold, 11.5f, MARGIN, y, heading);
            y -= 18;
        }

        private void signature() throws IOException {
            // The signature stays on one page together with the Company line.
            room(100);
            y -= 34;
            float x = MARGIN;
            x = label(x, "Student signature:");
            underline(x, y - 3, 220);
            field(SIGNATURE, "signature", x, Math.round(PAGE_H - (y - 3) - 30), 220, 30);
            x += 220 + 24;
            x = label(x, "Date:");
            underline(x, y - 3, 100);
            valueField(SIGNED_DATE, x, 100);
            y -= 28;
        }

        private String checkboxLine(String line) {
            Matcher m = PLACEHOLDER.matcher(line);
            return m.find() && m.start() == 0 && CHECKBOXES.contains(m.group(1)) ? m.group(1) : null;
        }

        private void checkbox(String name, String sentence) throws IOException {
            List<Token> tokens = tokens(sentence);
            y -= 3;
            room(lines(tokens, BOX_INDENT) * LEADING);
            float x = MARGIN + INDENT;
            // The printed square lies exactly under the SignNow checkbox.
            float bottom = y - 2.5f;
            out.setStrokingColor(0.35f);
            out.setLineWidth(0.8f);
            out.addRect(x, bottom, BOX, BOX);
            out.stroke();
            out.setStrokingColor(0f);
            field(name, "checkbox", x, Math.round(PAGE_H - bottom - BOX), BOX, BOX);
            paragraph(tokens, BOX_INDENT);
            y -= 6;
        }

        /** Schedule A on a page of its own, in the website's own words. The type shrinks until the
         * course fits on one page; only a course too long even then runs onto another. */
        private void schedule(AgreementCourseCatalog.Snapshot snapshot) throws IOException {
            List<Block> blocks = blocks(snapshot);
            float size = 10;
            while (size > 7.5f && height(blocks, size) > PAGE_H - MARGIN - BOTTOM - 30) size -= 0.5f;
            newPage();
            title("Schedule A: Course Description");
            for (Block block : blocks) {
                float leading = size * 1.4f;
                y -= block.gap() * size;
                PDFont font = block.bold() ? bold : regular;
                float indent = block.bullet() ? 14 : 0;
                List<String> lines = wrap(block.text(), font, size, PAGE_W - 2 * MARGIN - indent);
                for (int i = 0; i < lines.size(); i++) {
                    if (y < BOTTOM) newPage();
                    if (i == 0 && block.bullet()) text(regular, size, MARGIN + 3, y, "\u2022");
                    text(font, size, MARGIN + indent, y, lines.get(i));
                    y -= leading;
                }
            }
        }

        private float height(List<Block> blocks, float size) throws IOException {
            float height = 0;
            for (Block block : blocks) {
                float indent = block.bullet() ? 14 : 0;
                height += block.gap() * size + size * 1.4f
                        * wrap(block.text(), block.bold() ? bold : regular, size, PAGE_W - 2 * MARGIN - indent).size();
            }
            return height;
        }

        private List<Block> blocks(AgreementCourseCatalog.Snapshot snapshot) {
            AgreementCourseCatalog.Course c = snapshot.course();
            List<Block> blocks = new ArrayList<>();
            blocks.add(line("Course: " + c.name()));
            blocks.add(line("Format: " + c.mode()));
            blocks.add(line("Duration: " + c.duration()));
            if (c.classHours() != null) blocks.add(line("In-person class time: " + c.classHours() + " hours"));
            blocks.add(line("List price on the website: "
                    + (c.price() == null ? "not listed" : AgreementService.money(c.price()))));
            if (!c.days().isEmpty() || !c.program().isEmpty()) blocks.add(head("Program"));
            for (AgreementCourseCatalog.Day day : c.days()) {
                blocks.add(new Block(clean(day.title()), true, false, 0.3f));
                day.points().forEach(p -> blocks.add(bullet(p)));
            }
            if (!c.days().isEmpty() && !c.program().isEmpty()) blocks.add(new Block("", false, false, 0));
            c.program().forEach(p -> blocks.add(bullet(p)));
            if (!c.kit().isEmpty()) {
                blocks.add(head("What is included"));
                c.kit().forEach(p -> blocks.add(bullet(p)));
            }
            blocks.add(new Block(clean("Source: " + c.sourceUrl()), false, false, 1));
            blocks.add(line("Captured: " + LONG_DATE.format(snapshot.fetchedAt().atZone(AgreementService.ZONE))));
            blocks.add(line("Version (SHA-256): " + snapshot.sha256()));
            return blocks;
        }

        private Block line(String text) {
            return new Block(clean(text), false, false, 0.15f);
        }

        private Block head(String text) {
            return new Block(text, true, false, 0.8f);
        }

        private Block bullet(String text) {
            return new Block(clean(text), false, true, 0.2f);
        }

        /** Contract text is never altered silently: a character the font cannot print stops the agreement. */
        private String clean(String value) {
            String text = value.replaceAll("\\s+", " ").trim();
            text.codePoints().forEach(code -> {
                try {
                    regular.encode(Character.toString(code));
                } catch (IOException | IllegalArgumentException e) {
                    throw new AgreementException(HttpStatus.BAD_GATEWAY, "CATALOG",
                            String.format("The course text on the website has a character the agreement cannot "
                                    + "print (U+%04X). No agreement was made.", code));
                }
            });
            return text;
        }

        private List<String> wrap(String value, PDFont font, float size, float max) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (String word : value.split(" ")) {
                String next = current.isEmpty() ? word : current + " " + word;
                if (!current.isEmpty() && font.getStringWidth(next) / 1000 * size > max) {
                    lines.add(current.toString());
                    current = new StringBuilder(word);
                } else {
                    current = new StringBuilder(next);
                }
                // A word longer than the line (an address) is cut.
                while (font.getStringWidth(current.toString()) / 1000 * size > max && current.length() > 1) {
                    int cut = current.length() - 1;
                    while (cut > 1 && font.getStringWidth(current.substring(0, cut)) / 1000 * size > max) cut--;
                    lines.add(current.substring(0, cut));
                    current.delete(0, cut);
                }
            }
            lines.add(current.toString());
            return lines;
        }

        private float label(float x, String label) throws IOException {
            text(bold, BODY, x, y, label);
            return x + bold.getStringWidth(label) / 1000 * BODY + 8;
        }

        private void valueField(String name, float x, int width) {
            field(name, "text", x, Math.round(PAGE_H - y - FIELD_H + FIELD_DROP), width, FIELD_H);
        }

        private void field(String name, String type, float x, int top, int width, int height) {
            fields.add(new Field(name, type, doc.getNumberOfPages() - 1, Math.round(x), top, width, height));
        }

        private List<Token> tokens(String line) {
            List<Token> tokens = new ArrayList<>();
            PDFont font = regular;
            for (String chunk : line.split(" ")) {
                boolean opens = chunk.startsWith("**");
                if (opens) {
                    chunk = chunk.substring(2);
                    font = bold;
                }
                boolean closes = chunk.endsWith("**");
                if (closes) chunk = chunk.substring(0, chunk.length() - 2);
                Matcher m = PLACEHOLDER.matcher(chunk);
                if (m.find()) {
                    boolean prefixed = m.start() > 0;
                    if (prefixed) tokens.add(new Token(chunk.substring(0, m.start()), null, font, false));
                    String name = m.group(1);
                    if (placed.add(name)) {
                        tokens.add(new Token(null, name, font, prefixed));
                    } else {
                        tokens.add(new Token(value(name), null, font, prefixed));
                    }
                    if (m.end() < chunk.length()) {
                        tokens.add(new Token(chunk.substring(m.end()), null, font, true));
                    }
                } else if (!chunk.isEmpty()) {
                    tokens.add(new Token(chunk, null, font, false));
                }
                if (closes) font = regular;
            }
            return tokens;
        }

        private float width(Token token) throws IOException {
            if (token.field() == null) return token.font().getStringWidth(token.word()) / 1000 * BODY;
            Integer width = WIDTHS.get(token.field());
            if (width == null) throw new IllegalStateException("Unknown agreement field " + token.field());
            // A long course name gets a longer field.
            if (token.field().equals("course_name")) {
                float needed = regular.getStringWidth(clean(value(token.field()))) / 1000 * BODY + 12;
                return Math.min(Math.max(width, needed), PAGE_W - 2 * MARGIN - INDENT);
            }
            return width;
        }

        private String value(String name) {
            String value = values.get(name);
            if (value == null || value.isBlank()) throw new IllegalStateException("No value for agreement field " + name);
            return value;
        }

        /** Line breaks: the index of the first token of every line. Glued tokens never wrap apart. */
        private List<Integer> breaks(List<Token> tokens, float indent) throws IOException {
            float max = PAGE_W - 2 * MARGIN - indent;
            float space = regular.getStringWidth(" ") / 1000 * BODY;
            List<Integer> starts = new ArrayList<>(List.of(0));
            float used = 0;
            for (int i = 0; i < tokens.size(); ) {
                int end = i + 1;
                float group = width(tokens.get(i));
                while (end < tokens.size() && tokens.get(end).glue()) group += width(tokens.get(end++));
                float next = used == 0 ? group : used + space + group;
                if (next > max && used > 0) {
                    starts.add(i);
                    next = group;
                }
                used = next;
                i = end;
            }
            return starts;
        }

        private int lines(List<Token> tokens, float indent) throws IOException {
            return breaks(tokens, indent).size();
        }

        private void paragraph(List<Token> tokens, float indent) throws IOException {
            List<Integer> starts = breaks(tokens, indent);
            float space = regular.getStringWidth(" ") / 1000 * BODY;
            for (int line = 0; line < starts.size(); line++) {
                int end = line + 1 < starts.size() ? starts.get(line + 1) : tokens.size();
                float x = MARGIN + indent;
                for (int i = starts.get(line); i < end; i++) {
                    Token token = tokens.get(i);
                    if (i > starts.get(line) && !token.glue()) x += space;
                    if (token.field() == null) {
                        text(token.font(), BODY, x, y, token.word());
                    } else {
                        valueField(token.field(), x, (int) width(token));
                    }
                    x += width(token);
                }
                y -= LEADING;
            }
        }

        private void text(PDFont font, float size, float x, float baseline, String value) throws IOException {
            out.beginText();
            out.setFont(font, size);
            out.newLineAtOffset(x, baseline);
            out.showText(value);
            out.endText();
        }

        private void underline(float x, float at, float width) throws IOException {
            out.setStrokingColor(0.65f);
            out.setLineWidth(0.5f);
            out.moveTo(x, at);
            out.lineTo(x + width, at);
            out.stroke();
            out.setStrokingColor(0f);
        }

        private void footers() throws IOException {
            int total = doc.getNumberOfPages();
            for (int i = 0; i < total; i++) {
                try (PDPageContentStream footer = new PDPageContentStream(doc, doc.getPage(i),
                        PDPageContentStream.AppendMode.APPEND, true)) {
                    out = footer;
                    String label = "Page " + (i + 1) + " of " + total;
                    float width = regular.getStringWidth(label) / 1000 * 8;
                    footer.setNonStrokingColor(0.45f);
                    text(regular, 8, (PAGE_W - width) / 2, 32, label);
                }
            }
        }
    }
}
