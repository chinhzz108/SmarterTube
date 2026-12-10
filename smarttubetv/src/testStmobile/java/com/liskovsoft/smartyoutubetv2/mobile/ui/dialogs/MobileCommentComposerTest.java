package com.liskovsoft.smartyoutubetv2.mobile.ui.dialogs;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MobileCommentComposerTest {

    @Test
    public void extractJsonStringField_findsCreateCommentParamsAndCommentId() {
        String sample = "{\"createCommentEndpoint\":{\"createCommentParams\":\"Eg0SC2RRdzR3OVdnWGNRGAA%3D\"},\"commentId\":\"UgxAbc123\"}";
        assertEquals("Eg0SC2RRdzR3OVdnWGNRGAA%3D",
                MobileCommentComposer.extractJsonStringField(sample, "createCommentParams"));
        assertEquals("UgxAbc123",
                MobileCommentComposer.extractJsonStringField(sample, "commentId"));
        assertNull(MobileCommentComposer.extractJsonStringField(sample, "missingKey"));
    }

    @Test
    public void escapeJson_handlesQuotesNewlinesAndBackslashes() {
        assertEquals("Hello \\\"world\\\"\\nLine 2 \\\\ ok",
                MobileCommentComposer.escapeJson("Hello \"world\"\nLine 2 \\ ok"));
    }

    @Test
    public void extractJsonStringField_decodesUnicodeEscapesAndSkipsNonStringValues() {
        // First "message" is an object (must be skipped), second is a string with \u003d and \n.
        String sample = "{\"message\":{\"runs\":[{\"text\":\"ignored\"}]},"
                + "\"createCommentParams\":\"abc\\u003ddef\",\"message\":\"Line1\\nLine2\"}";
        assertEquals("abc=def",
                MobileCommentComposer.extractJsonStringField(sample, "createCommentParams"));
        assertEquals("Line1\nLine2",
                MobileCommentComposer.extractJsonStringField(sample, "message"));
    }

    @Test
    public void friendlyError_mapsAuthAndChannelErrorsCleanly() {
        assertTrue(MobileCommentComposer.friendlyError(401, null).toLowerCase().contains("sign in"));
        assertTrue(MobileCommentComposer.friendlyError(403, "User has no channel").toLowerCase().contains("channel"));
        assertEquals("Comments are turned off",
                MobileCommentComposer.friendlyError(400, "Comments are turned off"));
    }
}
