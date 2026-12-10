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
}
