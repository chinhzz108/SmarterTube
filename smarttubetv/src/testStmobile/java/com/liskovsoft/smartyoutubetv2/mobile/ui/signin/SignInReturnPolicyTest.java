package com.liskovsoft.smartyoutubetv2.mobile.ui.signin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class SignInReturnPolicyTest {
    @Test
    public void suppressesPickerForZeroOrSingleAccount() {
        assertTrue(SignInReturnPolicy.shouldSuppressAccountPicker(0));
        assertTrue(SignInReturnPolicy.shouldSuppressAccountPicker(1));
        assertFalse(SignInReturnPolicy.shouldSuppressAccountPicker(2));
    }

    @Test
    public void finishesToHomeOnResumeWhenSignInCompleted() {
        assertTrue(SignInReturnPolicy.shouldFinishToHomeOnResume(true, true, 0, 1));
        assertTrue(SignInReturnPolicy.shouldFinishToHomeOnResume(false, true, 1, 1));
    }

    @Test
    public void finishesToHomeOnResumeWhenAccountAddedInBrowser() {
        assertTrue(SignInReturnPolicy.shouldFinishToHomeOnResume(true, false, 0, 1));
        assertTrue(SignInReturnPolicy.shouldFinishToHomeOnResume(true, false, 1, 2));
        assertFalse(SignInReturnPolicy.shouldFinishToHomeOnResume(true, false, 1, 1));
        assertFalse(SignInReturnPolicy.shouldFinishToHomeOnResume(false, false, 0, 1));
    }

    @Test
    public void includesMajorAndRegionalCustomTabBrowsers() {
        List<String> packages = SignInReturnPolicy.getPreferredCustomTabPackages();
        assertTrue(packages.contains("com.android.chrome"));
        assertTrue(packages.contains("com.sec.android.app.sbrowser"));
        assertTrue(packages.contains("com.coccoc.trinhduyet"));
        assertTrue(packages.contains("com.heytap.browser"));
    }

    @Test
    public void trustsOnlyGoogleAndYoutubeHttpsSignInUrls() {
        assertTrue(SignInReturnPolicy.isTrustedSignInUrl("https://www.google.com/device"));
        assertTrue(SignInReturnPolicy.isTrustedSignInUrl("https://accounts.google.com/o/oauth2/device/usercode"));
        assertTrue(SignInReturnPolicy.isTrustedSignInUrl("https://www.youtube.com/activate"));
        assertTrue(SignInReturnPolicy.isTrustedSignInUrl("https://youtube.com/activate?user_code=ABCD-EFGH"));
        assertFalse(SignInReturnPolicy.isTrustedSignInUrl(null));
        assertFalse(SignInReturnPolicy.isTrustedSignInUrl(""));
        assertFalse(SignInReturnPolicy.isTrustedSignInUrl("http://www.google.com/device"));
        assertFalse(SignInReturnPolicy.isTrustedSignInUrl("https://google.com.evil.com/device"));
        assertFalse(SignInReturnPolicy.isTrustedSignInUrl("javascript:alert(1)"));
        assertFalse(SignInReturnPolicy.isTrustedSignInUrl("https://user@www.google.com/device"));
    }
}
