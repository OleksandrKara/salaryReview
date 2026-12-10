package com.salonreview.email;

import com.salonreview.attachment.AttachmentFile;
import com.salonreview.attachment.AttachmentPolicy;
import com.salonreview.attachment.AttachmentResponses;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.CacheControl;

import static org.assertj.core.api.Assertions.assertThat;

/** Quote folding, signature trimming and how stored files are served. */
class ReplyTextTest {

    private static void check(String body, String reply, String... quoted) {
        ReplyText split = ReplyText.split(body);
        assertThat(split.reply()).isEqualTo(reply);
        if (quoted.length == 0) assertThat(split.quoted()).isEmpty();
        else assertThat(split.quoted()).contains(quoted);
    }

    @Test
    @DisplayName("the new text is separated from history, signatures and footers; nothing is lost")
    void splits() {
        check("Yes!\r\n\r\nOn Mon, Anna <a@b.c>\r\nwrote:\r\n> Hello", "Yes!", "wrote:", "> Hello");
        check("Sure\n\n> old line\n> more", "Sure", "> old line");
        check("On Mon, Anna wrote:\n> Hello\n\nUnder the quote", "Under the quote", "> Hello");
        check("Ok\n\nSent from my iPhone", "Ok", "Sent from my iPhone");
        check("Ok\n-- \nJane Doe\n555", "Ok", "Jane Doe");
        check("Thanks\n\nCONFIDENTIALITY NOTICE: secret", "Thanks", "CONFIDENTIALITY");
        check("Да, буду\n\n10 дек. 2026 г. Anna написал(а):\n> привет", "Да, буду", "> привет");
        check("First\n\nSecond https://x.test/path", "First\n\nSecond https://x.test/path");
        // A reply that is only a signature keeps its text.
        check("Sent from my iPhone", "Sent from my iPhone");
    }

    @Test
    @DisplayName("files are served without sniffing; only safe types open in the browser")
    void serving() {
        var image = AttachmentResponses.of(new AttachmentFile("a.png", "image/png", new byte[1]), false, CacheControl.noStore());
        assertThat(image.getHeaders().getFirst("Content-Disposition")).startsWith("inline");
        assertThat(image.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        for (String[] f : new String[][]{{"a.html", "text/html"}, {"a.svg", "image/svg+xml"}, {"a.exe", "image/png"},
                {"a.docx", null}, {"a.txt", "text/html"}}) {
            var r = AttachmentResponses.of(new AttachmentFile(f[0], f[1], new byte[1]), false, CacheControl.noStore());
            assertThat(r.getHeaders().getFirst("Content-Disposition")).as(f[0]).startsWith("attachment");
            assertThat(r.getHeaders().getFirst("Content-Security-Policy")).contains("sandbox");
        }
        assertThat(AttachmentResponses.of(new AttachmentFile("p.pdf", "application/pdf", new byte[1]), true, CacheControl.noStore())
                .getHeaders().getFirst("Content-Disposition")).startsWith("attachment");
        assertThat(AttachmentPolicy.cleanName("..\\..\\x/y.pdf")).isEqualTo("y.pdf");
    }
}
