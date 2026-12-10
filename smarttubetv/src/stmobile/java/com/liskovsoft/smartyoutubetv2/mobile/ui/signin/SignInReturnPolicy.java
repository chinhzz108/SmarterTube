package com.liskovsoft.smartyoutubetv2.mobile.ui.signin;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure decision rules for the phone OAuth sign-in return flow.
 * Kept Android-free so every branch is unit-tested cleanly.
 */
final class SignInReturnPolicy {
    private static final List<String> PREFERRED_CUSTOM_TAB_PACKAGES = Collections.unmodifiableList(
            Arrays.asList(
                    "com.android.chrome",
                    "com.chrome.beta",
                    "com.sec.android.app.sbrowser",
                    "com.brave.browser",
                    "com.microsoft.emmx",
                    "com.coccoc.trinhduyet",
                    "org.mozilla.firefox",
                    "com.opera.browser",
                    "com.heytap.browser",
                    "com.coloros.browser",
                    "com.mi.globalbrowser"
            )
    );

    private SignInReturnPolicy() {}

    static List<String> getPreferredCustomTabPackages() {
        return PREFERRED_CUSTOM_TAB_PACKAGES;
    }

    /**
     * Suppress the post-sign-in account picker dialog when 0 or 1 account is present so the user
     * lands straight back on the Home feed after signing in.
     */
    static boolean shouldSuppressAccountPicker(int accountCount) {
        return accountCount <= 1;
    }

    /**
     * True when returning to MobileSignInFragment onResume should immediately finish Sign-In and
     * navigate to Home: either polling already completed, or the account count grew while the
     * browser was open.
     */
    static boolean shouldFinishToHomeOnResume(boolean browserLaunched,
                                              boolean signInCompleted,
                                              int accountsBeforeBrowser,
                                              int currentAccounts) {
        if (signInCompleted) {
            return true;
        }
        return browserLaunched && currentAccounts > accountsBeforeBrowser;
    }
}
