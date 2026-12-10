package com.salonreview.attachment;

import java.net.URLConnection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** What may be attached, how a name and type are cleaned up, and how a stored file may be shown. */
public final class AttachmentPolicy {

    /** Outgoing: Gmail allows 25 MB per message and SMTP providers often less; base64 adds a third. */
    public static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    public static final long MAX_TOTAL_BYTES = 15L * 1024 * 1024;
    public static final int MAX_FILES = 10;
    /** Incoming: what is kept from one received email. */
    public static final long MAX_INBOUND_FILE_BYTES = 15L * 1024 * 1024;
    public static final long MAX_INBOUND_TOTAL_BYTES = 26L * 1024 * 1024;
    public static final int MAX_INBOUND_FILES = 20;

    private static final Set<String> DANGEROUS = Set.of(
            "ade", "adp", "apk", "app", "appx", "bat", "chm", "cmd", "com", "cpl", "deb", "dll", "dmg", "docm", "exe", "hta",
            "htm", "html", "img", "inf", "ins", "iso", "isp", "jar", "js", "jse", "lib", "lnk", "mht", "mhtml", "mjs", "mde",
            "msc", "msi", "msix", "msp", "mst", "nsh", "pif", "pkg", "pptm", "ps1", "ps1xml", "ps2", "psc1", "psm1", "reg",
            "rpm", "scf", "scr", "sct", "sh", "shb", "svg", "svgz", "sys", "url", "vb", "vbe", "vbs", "vxd", "wsc", "wsf",
            "wsh", "xhtml", "xlsm", "xll");

    /** Shown by the browser itself; everything else is downloaded. No HTML, SVG or XML here. */
    private static final Set<String> INLINE_TYPES = Set.of(
            "image/jpeg", "image/png", "image/gif", "image/webp", "image/avif", "image/bmp", "application/pdf",
            "video/mp4", "video/3gpp", "video/quicktime", "audio/mpeg", "audio/mp4", "audio/ogg", "audio/amr");

    private static final Pattern MIME = Pattern.compile("[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+-]*");
    // Control and direction-changing characters can make "gpj.exe" read as "exe.jpg".
    private static final Pattern HIDDEN = Pattern.compile("[\\p{Cc}\\p{Cf}]");

    private AttachmentPolicy() {
    }

    public static String cleanName(String raw) {
        String name = raw == null ? "" : HIDDEN.matcher(raw).replaceAll("");
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1).strip();
        // Windows drops trailing dots and spaces, so "a.exe." runs as "a.exe".
        name = name.replaceAll("[. ]+$", "").replaceAll("^\\.+", "");
        if (name.length() > 150) {
            String ext = extension(name);
            name = name.substring(0, 140) + (ext.isEmpty() || ext.length() > 8 ? "" : "." + ext);
        }
        return name.isEmpty() ? "file" : name;
    }

    public static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isDangerous(String name) {
        return DANGEROUS.contains(extension(cleanName(name)));
    }

    /** The bare MIME type: the declared one when it is well formed, else a guess from the name. */
    public static String contentType(String declared, String name) {
        String type = declared == null ? "" : declared.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (!MIME.matcher(type).matches() || type.equals("application/octet-stream")) {
            String guess = switch (extension(name)) {
                case "pdf" -> "application/pdf";
                case "jpg", "jpeg" -> "image/jpeg";
                case "png" -> "image/png";
                case "gif" -> "image/gif";
                case "webp" -> "image/webp";
                case "heic" -> "image/heic";
                case "mp4" -> "video/mp4";
                case "mov" -> "video/quicktime";
                case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                default -> URLConnection.getFileNameMap().getContentTypeFor("x." + extension(name));
            };
            return guess == null ? "application/octet-stream" : guess;
        }
        return type;
    }

    public static boolean showsInBrowser(String contentType, String name) {
        return INLINE_TYPES.contains(contentType) && !isDangerous(name);
    }

    /** Why these files must not be sent, in words for the manager, or null. */
    public static String problem(List<AttachmentFile> files) {
        if (files.size() > MAX_FILES) return "At most " + MAX_FILES + " files per email";
        long total = 0;
        for (AttachmentFile f : files) {
            if (isDangerous(f.name())) return f.name() + ": this type of file cannot be sent";
            if (f.data().length == 0) return f.name() + " is empty";
            if (f.data().length > MAX_FILE_BYTES) return f.name() + " is larger than " + megabytes(MAX_FILE_BYTES);
            total += f.data().length;
        }
        return total > MAX_TOTAL_BYTES ? "The files are larger than " + megabytes(MAX_TOTAL_BYTES) + " together" : null;
    }

    private static String megabytes(long bytes) {
        return bytes / (1024 * 1024) + " MB";
    }
}
