package com.salonreview.email;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;
import org.springframework.web.util.HtmlUtils;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a Mailchimp campaign template into one personal letter: no Mailchimp tags, no unsubscribe link, no internal
 * HTML comments, every {@code {{TOKEN}}} filled, plus the plain-text twin.
 */
final class EmailTemplateRenderer {

    private static final Pattern TOKEN = Pattern.compile("\\{\\{([A-Z0-9_]+)}}");
    private static final Pattern UNSUBSCRIBE_LINK = Pattern.compile("(?is)<a\\b[^>]*href\\s*=\\s*\"\\*\\|UNSUB\\|\\*\"[^>]*>.*?</a>");
    private static final Pattern COMMENT = Pattern.compile("(?s)<!--(?!\\[if|<!\\[).*?-->");
    private static final Pattern ATTRIBUTE_WITH_TOKEN = Pattern.compile("(\\s[a-zA-Z-]+=)\"([^\"]*\\{\\{[A-Z0-9_]+}}[^\"]*)\"");
    private static final Pattern BODY_TAG = Pattern.compile("(?i)<body\\b[^>]*>");
    private static final Pattern HIDDEN = Pattern.compile("(?i)display\\s*:\\s*none");
    static final String STOP_LINE = "Reply STOP to stop emails.";

    private EmailTemplateRenderer() {
    }

    /** The template without campaign-only parts; its tokens are still in place. */
    static String personal(String template) {
        String html = COMMENT.matcher(template).replaceAll("");
        return UNSUBSCRIBE_LINK.matcher(html).replaceAll(STOP_LINE);
    }

    static Set<String> tokens(String html) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = TOKEN.matcher(html);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /**
     * Fills the tokens in one pass, so a value can never be read as another token. {@code values} are already
     * HTML-safe. A token without a value shows as a yellow {@code [label]} in text and as "#" in an attribute: that
     * is only ever seen in the preview, sending is refused while one is left.
     */
    static String fill(String html, Map<String, String> values, Map<String, String> labels) {
        Matcher attribute = ATTRIBUTE_WITH_TOKEN.matcher(html);
        StringBuilder out = new StringBuilder();
        while (attribute.find()) {
            boolean missing = tokens(attribute.group(2)).stream().anyMatch(t -> !values.containsKey(t));
            attribute.appendReplacement(out, Matcher.quoteReplacement(missing ? attribute.group(1) + "\"#\"" : attribute.group()));
        }
        attribute.appendTail(out);
        Matcher token = TOKEN.matcher(out.toString());
        StringBuilder filled = new StringBuilder();
        while (token.find()) {
            String value = values.get(token.group(1));
            if (value == null) {
                value = "<mark style=\"background:#fde047;color:#111111;\">["
                        + HtmlUtils.htmlEscape(labels.getOrDefault(token.group(1), token.group(1))) + "]</mark>";
            }
            token.appendReplacement(filled, Matcher.quoteReplacement(value));
        }
        token.appendTail(filled);
        return filled.toString();
    }

    /** Hidden first line that mail apps show next to the subject. */
    static String withPreheader(String html, String preview) {
        // Most academy letters carry their own hidden preview line.
        if (preview == null || preview.isBlank() || HIDDEN.matcher(html).find()) return html;
        Matcher body = BODY_TAG.matcher(html);
        if (!body.find()) return html;
        return html.substring(0, body.end())
                + "<div data-preheader style=\"display:none;max-height:0;overflow:hidden;opacity:0;\">"
                + HtmlUtils.htmlEscape(preview) + "</div>" + html.substring(body.end());
    }

    /** What would be broken or foreign in a delivered letter; null when clean. */
    static String leftover(String html) {
        String lower = html.toLowerCase(java.util.Locale.ROOT);
        if (html.contains("*|") || html.contains("|*")) return "a Mailchimp tag";
        if (html.contains("{{")) return "an unfilled field";
        if (lower.contains("list-manage.com") || lower.contains("href=\"#\"") || lower.contains("unsubscribe")) {
            return "a mailing-list link";
        }
        return null;
    }

    static String text(String html) {
        Document doc = Jsoup.parse(html);
        doc.select("head, style, script, [data-preheader], [style~=(?i)display\\s*:\\s*none]").remove();
        StringBuilder out = new StringBuilder();
        NodeTraversor.traverse(new NodeVisitor() {
            @Override
            public void head(Node node, int depth) {
                if (node instanceof TextNode t) {
                    String s = t.getWholeText().replaceAll("[\\s\\u00A0]+", " ");
                    if (!s.isBlank()) out.append(s);
                    else if (!out.isEmpty() && !Character.isWhitespace(out.charAt(out.length() - 1))) out.append(' ');
                } else if (node instanceof Element e && e.normalName().equals("br")) {
                    out.append('\n');
                }
            }

            @Override
            public void tail(Node node, int depth) {
                if (!(node instanceof Element e)) return;
                if (e.normalName().equals("a")) {
                    String href = e.attr("href");
                    if (href.startsWith("http") && !e.text().contains(href)) out.append(" (").append(href).append(')');
                }
                switch (e.normalName()) {
                    case "p", "tr", "h1", "h2", "h3", "table" -> out.append("\n\n");
                    case "div", "li" -> out.append('\n');
                    case "td" -> out.append(' ');
                    default -> {
                    }
                }
            }
        }, doc.body());
        return out.toString().replaceAll("[ \\t]+", " ").replaceAll(" ?\\n ?", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }
}
