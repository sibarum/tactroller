package sibarum.tactroller.clipboard.windows;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The CF_HTML payload: offsets in UTF-8 bytes, and the fragment read back from what browsers write. */
class CfHtmlTest {

    @Test
    void aFragmentRoundTripsThroughItsOwnOffsets() {
        String fragment = "<b>bold</b> caf\u00e9 \u2014 <span style=\"color:#ff0000\">red</span>";
        byte[] payload = CfHtml.encode(fragment);
        assertEquals(fragment, CfHtml.fragment(payload));
        String text = new String(payload, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("Version:0.9\r\nStartHTML:"), text);
    }

    @Test
    void theOffsetsAreBytesNotCharacters() {
        byte[] payload = CfHtml.encode("\u00e9\u00e9\u00e9");
        String header = new String(payload, 0, 120, StandardCharsets.ISO_8859_1);
        int start = Integer.parseInt(header.replaceAll("(?s).*StartFragment:([0-9]+).*", "$1"));
        int end = Integer.parseInt(header.replaceAll("(?s).*EndFragment:([0-9]+).*", "$1"));
        assertEquals(6, end - start, "three two-byte letters");
        assertEquals(payload.length, Integer.parseInt(header.replaceAll("(?s).*EndHTML:([0-9]+).*", "$1")));
    }

    @Test
    void aBrowsersPayloadGivesTheMarkedFragmentAndStopsAtItsNul() {
        String doc = "<html><body>\r\n<!--StartFragment--><i>it</i><!--EndFragment-->\r\n</body></html>";
        String head = "Version:0.9\r\nStartHTML:-1\r\nEndHTML:-1\r\nStartFragment:-1\r\nEndFragment:-1\r\n";
        byte[] body = (head + doc).getBytes(StandardCharsets.UTF_8);
        byte[] withNul = java.util.Arrays.copyOf(body, body.length + 8);
        assertEquals("<i>it</i>", CfHtml.fragment(withNul), "no offsets: the marker comments");
    }
}
