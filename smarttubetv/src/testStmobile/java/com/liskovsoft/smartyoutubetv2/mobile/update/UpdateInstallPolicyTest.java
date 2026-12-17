package com.liskovsoft.smartyoutubetv2.mobile.update;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UpdateInstallPolicyTest {

    @Test
    public void apkMagic_acceptsValidZipHeaderAndRejectsHtmlOrTruncated() {
        assertTrue(UpdateInstallPolicy.isValidApkMagic(new byte[]{0x50, 0x4B, 0x03, 0x04, 0x14}, 5));
        assertFalse(UpdateInstallPolicy.isValidApkMagic(new byte[]{0x50, 0x4B, 0x03}, 3));
        assertFalse(UpdateInstallPolicy.isValidApkMagic("<html".getBytes(), 5));
        assertFalse(UpdateInstallPolicy.isValidApkMagic(null, 4));
    }

    @Test
    public void completeDownload_validatesLengthWhenKnown() {
        assertTrue(UpdateInstallPolicy.isCompleteDownload(45_000_000L, 45_000_000L));
        assertFalse(UpdateInstallPolicy.isCompleteDownload(44_999_999L, 45_000_000L));
        assertTrue(UpdateInstallPolicy.isCompleteDownload(12_345_678L, -1L));
        assertFalse(UpdateInstallPolicy.isCompleteDownload(0L, -1L));
    }

    @Test
    public void computePercent_clampsAndHandlesIndeterminate() {
        assertEquals(-1, UpdateInstallPolicy.computePercent(1024L, -1L));
        assertEquals(0, UpdateInstallPolicy.computePercent(0L, 1000L));
        assertEquals(50, UpdateInstallPolicy.computePercent(500L, 1000L));
        assertEquals(100, UpdateInstallPolicy.computePercent(1200L, 1000L));
    }

    @Test
    public void formatProgress_formatsKnownAndUnknownTotals() {
        long mb = 1024L * 1024L;
        assertEquals("10.0 MB / 40.0 MB (25%)", UpdateInstallPolicy.formatProgress(10 * mb, 40 * mb));
        assertEquals("5.5 MB", UpdateInstallPolicy.formatProgress((long) (5.5 * mb), -1L));
    }

    @Test
    public void authorityAndFilename_areSafe() {
        assertEquals("com.codesculptor.smartertube.update_provider",
                UpdateInstallPolicy.fileProviderAuthority("com.codesculptor.smartertube"));
        assertEquals("TubeTube-v1.0.8-st32.93.apk",
                UpdateInstallPolicy.safeApkFilename("v1.0.8+st32.93"));
        assertEquals("TubeTube-update.apk", UpdateInstallPolicy.safeApkFilename(null));
        assertEquals("TubeTube-update.apk", UpdateInstallPolicy.safeApkFilename("   "));
    }

    @Test
    public void trustedGithubUrl_enforcesHttpsAndAllowlistedHosts() {
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://api.github.com/repos/chinhzz108/TubeTube/releases"));
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://api.github.com/repositories/1490192675/releases?per_page=30"));
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com/chinhzz108/TubeTube/releases/download/v1.0.30%2Bst32.93/TubeTube.apk"));
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://api.github.com/repos/chinhzz108/SmarterTube/releases"));
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com/chinhzz108/SmarterTube/releases/download/v1.0.15/app.apk"));
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://objects.githubusercontent.com/github-production-release-asset/123"));
        assertTrue(UpdateInstallPolicy.isTrustedGithubUrl("https://release-assets.githubusercontent.com/file.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("http://github.com/chinhzz108/TubeTube/releases"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("http://github.com/chinhzz108/SmarterTube/releases"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://api.github.com/repositories/9999999999/releases"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://api.github.com/repositories/1490192675/../999999/releases"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com/chinhzz108/TubeTubeEvil/releases"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://evil.example.com/fake.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com.evil.com/fake.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com/attacker/FakeRepo/releases/download/v1/app.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://api.github.com/repos/attacker/FakeRepo/releases"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com/chinhzz108/SmarterTube/../attacker/app.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://github.com/chinhzz108/SmarterTube/%2e%2e/attacker/app.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("https://user@github.com/file.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl("file:///sdcard/evil.apk"));
        assertFalse(UpdateInstallPolicy.isTrustedGithubUrl(null));
    }
}
