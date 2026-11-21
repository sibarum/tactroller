package sibarum.tactroller.clipboard.windows;

import java.nio.charset.StandardCharsets;

/**
 * The Windows {@code "HTML Format"} clipboard payload (CF_HTML): UTF-8, a header of ASCII {@code Key:value} lines naming
 * byte offsets into the whole payload, then a document whose copied part sits between
 * {@code <!--StartFragment-->} and {@code <!--EndFragment-->}.
 *
 * <p>Pure, so it is tested without a clipboard. Offsets are counted in UTF-8 bytes from the payload's first byte, which
 * is what every reader (browsers, Word) trusts; a header whose offsets are characters breaks on the first non-ASCII
 * letter.
 */
final class CfHtml {

    private static final String START_MARK = "<!--StartFragment-->";
    private static final String END_MARK = "<!--EndFragment-->";
    /** Ten digits per offset, so the header's own length is known before the offsets are. */
    private static final String HEADER = "Version:0.9\r\nStartHTML:%010d\r\nEndHTML:%010d\r\n"
            + "StartFragment:%010d\r\nEndFragment:%010d\r\n";

    private CfHtml() {
    }

    /** {@code fragment} as a CF_HTML payload, UTF-8, without the terminating NUL. */
    static byte[] encode(String fragment) {
        byte[] head = "<html><body>\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] start = START_MARK.getBytes(StandardCharsets.UTF_8);
        byte[] body = fragment.getBytes(StandardCharsets.UTF_8);
        byte[] end = END_MARK.getBytes(StandardCharsets.UTF_8);
        byte[] tail = "\r\n</body></html>".getBytes(StandardCharsets.UTF_8);
        int headerLength = String.format(HEADER, 0, 0, 0, 0).length();
        int startHtml = headerLength;
        int startFragment = startHtml + head.length + start.length;
        int endFragment = startFragment + body.length;
        int endHtml = endFragment + end.length + tail.length;
        byte[] header = String.format(HEADER, startHtml, endHtml, startFragment, endFragment)
                .getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[endHtml];
        int at = 0;
        for (byte[] part : new byte[][]{header, head, start, body, end, tail}) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    /**
     * The copied fragment of a CF_HTML payload: between the header's {@code StartFragment} and {@code EndFragment}
     * offsets, or failing those between the two marker comments, or failing those the document from
     * {@code StartHTML}. Never null; empty for a payload with nothing readable.
     */
    static String fragment(byte[] payload) {
        int length = payload.length;
        for (int i = 0; i < payload.length; i++) {
            if (payload[i] == 0) {
                length = i;   // the NUL the clipboard block ends with, and anything after it
                break;
            }
        }
        String ascii = new String(payload, 0, Math.min(length, 512), StandardCharsets.ISO_8859_1);
        int startFragment = offset(ascii, "StartFragment:");
        int endFragment = offset(ascii, "EndFragment:");
        if (startFragment >= 0 && endFragment >= startFragment && endFragment <= length) {
            return new String(payload, startFragment, endFragment - startFragment, StandardCharsets.UTF_8);
        }
        String all = new String(payload, 0, length, StandardCharsets.UTF_8);
        int s = all.indexOf(START_MARK);
        int e = all.indexOf(END_MARK);
        if (s >= 0 && e > s) {
            return all.substring(s + START_MARK.length(), e);
        }
        int startHtml = offset(ascii, "StartHTML:");
        if (startHtml >= 0 && startHtml <= length) {
            return new String(payload, startHtml, length - startHtml, StandardCharsets.UTF_8);
        }
        return "";
    }

    /** The decimal value after {@code key} in the header, or -1. */
    private static int offset(String header, String key) {
        int at = header.indexOf(key);
        if (at < 0) {
            return -1;
        }
        int i = at + key.length();
        long v = 0;
        int digits = 0;
        while (i < header.length() && Character.isDigit(header.charAt(i)) && digits < 10) {
            v = v * 10 + (header.charAt(i) - '0');
            i++;
            digits++;
        }
        return digits == 0 || v > Integer.MAX_VALUE ? -1 : (int) v;
    }
}
