package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class LikeCountFormatterTest {

    @Test
    public void incrementsAndDecrementsPlainIntegers() {
        assertEquals("198", LikeCountFormatter.applyDelta("197", 1));
        assertEquals("196", LikeCountFormatter.applyDelta("197", -1));
        assertEquals("1000", LikeCountFormatter.applyDelta("999", 1));
        assertEquals("0", LikeCountFormatter.applyDelta("1", -1));
        assertEquals("0", LikeCountFormatter.applyDelta("0", -1));
    }

    @Test
    public void preservesThousandsSeparatorsAcrossBoundaries() {
        assertEquals("1,235", LikeCountFormatter.applyDelta("1,234", 1));
        assertEquals("999", LikeCountFormatter.applyDelta("1,000", -1));
        assertEquals("1.000.000", LikeCountFormatter.applyDelta("999.999", 1));
        assertEquals("12 346", LikeCountFormatter.applyDelta("12 345", 1));
    }

    @Test
    public void handlesEmptyAndAbbreviatedCountsSafely() {
        assertEquals("1", LikeCountFormatter.applyDelta(null, 1));
        assertEquals("1", LikeCountFormatter.applyDelta("", 1));
        assertNull(LikeCountFormatter.applyDelta("", 0));
        assertNull(LikeCountFormatter.applyDelta("", -1));
        assertEquals("1.8K", LikeCountFormatter.applyDelta("1.8K", 1));
        assertEquals("45 N", LikeCountFormatter.applyDelta("45 N", 1));
        assertEquals("1,2 Tr", LikeCountFormatter.applyDelta("1,2 Tr", -1));
    }
}
