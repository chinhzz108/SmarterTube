package com.liskovsoft.smartyoutubetv2.mobile.ui.signin;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.browser.customtabs.CustomTabsClient;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.browser.customtabs.CustomTabsServiceConnection;
import androidx.browser.customtabs.CustomTabsSession;
import androidx.fragment.app.Fragment;

import java.util.List;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.oauth.Account;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.BrowsePresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.SignInPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.YTSignInPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.SignInView;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.MobileBrowseActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.dialogs.MobileAppDialogActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerTasks;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

/**
 * Single-phone sign-in screen. Implements {@link SignInView}, driven directly by
 * {@link YTSignInPresenter} (the OAuth device-code flow).
 *
 * The device-code flow is mandatory — it is the only flow that yields InnerTube-compatible
 * credentials, and Google blocks OAuth inside embedded WebViews. To make it seamless on a
 * single phone, the code is pre-filled into the URL and opened in an in-app Chrome Custom
 * Tab: the user signs in and approves without leaving the app, then the presenter's poll
 * detects completion and closes this screen automatically.
 */
public class MobileSignInFragment extends Fragment implements SignInView {
    private SignInPresenter mPresenter;
    private View mTitleView;
    private View mInstructionsView;
    private View mCodeLabelView;
    private TextView mCodeView;
    private Button mBrowserButton;
    private Button mDoneButton;
    private LinearLayout mErrorBlock;
    private TextView mErrorBody;
    private boolean mBrowserLaunched;
    private boolean mSignInCompleted;
    private boolean mReturningHome;
    private int mAccountsBeforeBrowser;
    private String mFullSignInUrl;
    private String mCustomTabPackage;
    private boolean mCustomTabServiceBound;
    @Nullable
    private CustomTabsSession mCustomTabsSession;
    @Nullable
    private CustomTabsServiceConnection mCustomTabsConnection;

    private static final int REQ_CUSTOM_TAB = 4001;
    private static final long RETURN_FALLBACK_DELAY_MS = 180L;

    // Bounded auto-retry of the user-code fetch. The device-code flow occasionally errors
    // on a transient OS-resolver miss (UnknownHostException) — the app's network stack is
    // fine (Home loads), it's a momentary DNS blip. Rather than dump the user straight to
    // the "Sign-in failed" screen, silently re-arm the flow a few times with a short
    // backoff first. Only applies BEFORE the browser is launched (a pre-approval failure to
    // even get a code); errors after that fall through to the manual error screen.
    private static final int MAX_AUTO_RETRIES = 3;
    private static final long AUTO_RETRY_DELAY_MS = 2000;
    private int mAutoRetries;
    private final android.os.Handler mHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Use YTSignInPresenter directly. The base SignInPresenter is only a dispatcher:
        // it drives nothing unless a sub-presenter was pre-"armed" by a start() call,
        // which never happens when the screen is opened via startView(). Going direct
        // runs the OAuth device-code flow (updateUserCode) immediately.
        mPresenter = YTSignInPresenter.instance(getContext());
        mPresenter.setView(this);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.mobile_signin_fragment, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        mTitleView = view.findViewById(R.id.signin_title);
        mInstructionsView = view.findViewById(R.id.signin_instructions);
        mCodeLabelView = view.findViewById(R.id.signin_code_label);
        mCodeView = view.findViewById(R.id.signin_code);
        mBrowserButton = view.findViewById(R.id.signin_browser_button);
        mDoneButton = view.findViewById(R.id.signin_done_button);
        mErrorBlock = view.findViewById(R.id.signin_error_block);
        mErrorBody = view.findViewById(R.id.signin_error_body);

        mBrowserButton.setEnabled(false);
        mBrowserButton.setOnClickListener(v -> openInBrowser());
        mDoneButton.setOnClickListener(v -> returnToApp());
        view.findViewById(R.id.signin_retry_button).setOnClickListener(v -> retrySignIn());

        mPresenter.onViewInitialized();
        warmUpCustomTabs();
    }

    @Override
    public void onResume() {
        super.onResume();
        Activity activity = getActivity();
        if (activity == null || mReturningHome) {
            return;
        }
        if (SignInReturnPolicy.shouldFinishToHomeOnResume(
                mBrowserLaunched, mSignInCompleted, mAccountsBeforeBrowser, accountCount())) {
            finishToHome(activity);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        mHandler.removeCallbacksAndMessages(null);
        unbindCustomTabs();
        if (mPresenter != null) {
            mPresenter.onViewDestroyed();
        }
    }

    @Override
    public void showCode(String userCode, String signInUrl) {
        showCode(userCode, signInUrl, null);
    }

    @Override
    public void showCode(String userCode, String signInUrl, String fullSignInUrl) {
        if (!isAdded()) {
            return;
        }

        // YTSignInPresenter routes errors through this same callback with an empty
        // signInUrl and the error message in the userCode slot (see
        // YTSignInPresenter.updateUserCode -> error -> showCode(error.getMessage(), "")).
        if (TextUtils.isEmpty(signInUrl) && fullSignInUrl == null) {
            // Transient failure before the user ever opened the browser (e.g. a momentary
            // DNS miss fetching the user code): silently re-arm a few times before giving
            // up to the manual error screen.
            if (!mBrowserLaunched && mAutoRetries < MAX_AUTO_RETRIES) {
                mAutoRetries++;
                mHandler.postDelayed(this::reArmSignIn, AUTO_RETRY_DELAY_MS);
                return;
            }
            showError(userCode);
            return;
        }
        if (TextUtils.isEmpty(userCode)) {
            return;
        }

        mAutoRetries = 0; // got a code — reset the budget for any later re-arm
        hideError();
        String candidateUrl = fullSignInUrl != null
                ? fullSignInUrl
                : signInUrl + "?user_code=" + Uri.encode(userCode.replace(" ", "-"));
        mFullSignInUrl = SignInReturnPolicy.isTrustedSignInUrl(candidateUrl) ? candidateUrl : null;
        mCodeView.setText(userCode);
        mBrowserButton.setEnabled(mFullSignInUrl != null);
        if (mCustomTabsSession != null && mFullSignInUrl != null) {
            try {
                mCustomTabsSession.mayLaunchUrl(Uri.parse(mFullSignInUrl), null, null);
            } catch (Exception ignored) {
            }
        }
    }

    private void showError(@Nullable String message) {
        String safeMessage = message != null ? message : "";
        mErrorBody.setText(getString(R.string.mobile_signin_error_generic, safeMessage));
        mErrorBlock.setVisibility(View.VISIBLE);

        if (mTitleView != null) mTitleView.setVisibility(View.GONE);
        if (mInstructionsView != null) mInstructionsView.setVisibility(View.GONE);
        if (mCodeLabelView != null) mCodeLabelView.setVisibility(View.GONE);
        mCodeView.setVisibility(View.GONE);
        mBrowserButton.setVisibility(View.GONE);
        mDoneButton.setVisibility(View.GONE);
    }

    private void hideError() {
        if (mErrorBlock != null) mErrorBlock.setVisibility(View.GONE);
        if (mTitleView != null) mTitleView.setVisibility(View.VISIBLE);
        if (mInstructionsView != null) mInstructionsView.setVisibility(View.VISIBLE);
        if (mCodeLabelView != null) mCodeLabelView.setVisibility(View.VISIBLE);
        mCodeView.setVisibility(View.VISIBLE);
        mBrowserButton.setVisibility(View.VISIBLE);
        if (mDoneButton != null) {
            mDoneButton.setVisibility(mBrowserLaunched ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * Re-arm the device-code observable from scratch. The previous attempt errored
     * and the observable terminated; calling {@code onViewInitialized()} disposes the
     * dead disposable and calls {@code updateUserCode()} again, yielding a fresh code.
     */
    private void retrySignIn() {
        if (mPresenter == null) {
            return;
        }
        mAutoRetries = 0; // manual retry restores the auto-retry budget
        mBrowserLaunched = false;
        mSignInCompleted = false;
        mReturningHome = false;
        mAccountsBeforeBrowser = accountCount();
        hideError();
        mBrowserButton.setEnabled(false);
        mCodeView.setText("");
        mPresenter.onViewInitialized();
    }

    /**
     * Silent re-arm used by the bounded auto-retry: unlike {@link #retrySignIn()} it does
     * not reset the retry budget or touch the (still hidden) error UI — it just re-runs the
     * device-code fetch. Guards on still being added in case the user left during backoff.
     */
    private void reArmSignIn() {
        if (mPresenter == null || !isAdded()) {
            return;
        }
        mPresenter.onViewInitialized();
    }

    @Override
    public void close() {
        Activity activity = getActivity();
        if (activity == null || activity.isFinishing() || mReturningHome) {
            return;
        }

        mSignInCompleted = true;

        // Right after this returns, YTSignInPresenter force-shows the account-selection
        // dialog (show(true)) — even for a single account. On a fresh single-account
        // sign-in that picker is redundant (the service already auto-selected the new
        // account). Suppress that one redundant dialog when there's <=1 account.
        if (SignInReturnPolicy.shouldSuppressAccountPicker(accountCount())) {
            MobileAppDialogActivity.suppressNextDialog();
        }

        showReturningState();

        // Dismiss an in-task Custom Tab child cleanly (allowed without BAL restriction) so
        // MobileSignInActivity resumes into foreground and hands straight off to Home.
        try {
            activity.finishActivity(REQ_CUSTOM_TAB);
        } catch (Exception ignored) {
        }

        if (isResumed()) {
            finishToHome(activity);
            return;
        }

        // Wait briefly for finishActivity(REQ_CUSTOM_TAB) to collapse the Custom Tab and invoke
        // onResume(); if the browser ran in an external task instead, fall back to pulling the
        // browse task forward.
        mHandler.removeCallbacks(mReturnFallbackRunnable);
        mHandler.postDelayed(mReturnFallbackRunnable, RETURN_FALLBACK_DELAY_MS);
    }

    private void showReturningState() {
        if (mTitleView instanceof TextView) {
            ((TextView) mTitleView).setText(R.string.mobile_signin_returning);
        }
        if (mDoneButton != null) {
            mDoneButton.setText(R.string.mobile_signin_return_now);
            mDoneButton.setVisibility(View.VISIBLE);
        }
    }

    private final Runnable mReturnFallbackRunnable = () -> {
        Activity activity = getActivity();
        if (activity == null || activity.isFinishing() || mReturningHome) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) {
            return;
        }
        if (isResumed()) {
            finishToHome(activity);
            return;
        }
        MiniPlayerTasks.bringBrowseForward(activity);
        Intent intent = new Intent(activity, MobileBrowseActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            activity.startActivity(intent);
        } catch (Exception ignored) {
        }
        BrowsePresenter.instance(activity).selectSection(MediaGroup.TYPE_HOME);
    };

    private void finishToHome(@NonNull Activity activity) {
        if (mReturningHome || activity.isFinishing()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) {
            return;
        }
        mReturningHome = true;
        mHandler.removeCallbacks(mReturnFallbackRunnable);
        if (activity instanceof MobileSignInActivity) {
            ((MobileSignInActivity) activity).setSuppressExitTransition(true);
        }
        Intent intent = new Intent(activity, MobileBrowseActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        activity.startActivity(intent);
        activity.overridePendingTransition(0, 0);
        activity.finish();
        activity.overridePendingTransition(0, 0);
        BrowsePresenter.instance(activity).selectSection(MediaGroup.TYPE_HOME);
    }

    /** Read-only count of stored accounts; 0 if the service isn't available. */
    private int accountCount() {
        try {
            List<Account> accounts = YouTubeServiceManager.instance().getSignInService().getAccounts();
            return accounts != null ? accounts.size() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Bring the app's task to the foreground manually. If sign-in already completed, exit directly
     * to Home cleanly.
     */
    private void returnToApp() {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        if (SignInReturnPolicy.shouldFinishToHomeOnResume(
                mBrowserLaunched, mSignInCompleted, mAccountsBeforeBrowser, accountCount())) {
            finishToHome(activity);
            return;
        }
        MiniPlayerTasks.bringBrowseForward(activity);
        Intent intent = new Intent(activity, MobileBrowseActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        activity.startActivity(intent);
    }

    private void warmUpCustomTabs() {
        Context context = getContext();
        if (context == null || mCustomTabServiceBound) {
            return;
        }
        mCustomTabPackage = resolveCustomTabsBrowser();
        if (mCustomTabPackage == null) {
            return;
        }
        Context appContext = context.getApplicationContext();
        mCustomTabsConnection = new CustomTabsServiceConnection() {
            @Override
            public void onCustomTabsServiceConnected(@NonNull ComponentName name, @NonNull CustomTabsClient client) {
                try {
                    client.warmup(0L);
                    mCustomTabsSession = client.newSession(null);
                    if (mCustomTabsSession != null && SignInReturnPolicy.isTrustedSignInUrl(mFullSignInUrl)) {
                        mCustomTabsSession.mayLaunchUrl(Uri.parse(mFullSignInUrl), null, null);
                    }
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                mCustomTabsSession = null;
            }
        };
        try {
            mCustomTabServiceBound = CustomTabsClient.bindCustomTabsService(
                    appContext, mCustomTabPackage, mCustomTabsConnection);
        } catch (Exception ignored) {
            mCustomTabServiceBound = false;
        }
    }

    private void unbindCustomTabs() {
        if (mCustomTabServiceBound && getContext() != null && mCustomTabsConnection != null) {
            try {
                getContext().getApplicationContext().unbindService(mCustomTabsConnection);
            } catch (Exception ignored) {
            }
        }
        mCustomTabServiceBound = false;
        mCustomTabsConnection = null;
        mCustomTabsSession = null;
    }

    private String resolveCustomTabsBrowser() {
        if (getContext() == null) {
            return null;
        }
        String pkg = CustomTabsClient.getPackageName(getContext(), null);
        if (pkg != null) {
            return pkg;
        }
        return CustomTabsClient.getPackageName(
                getContext(), SignInReturnPolicy.getPreferredCustomTabPackages(), true);
    }

    /**
     * Opens the activation URL in an in-app Chrome Custom Tab via {@code startActivityForResult}
     * inside TubeTube's task so {@link #close()} can dismiss it with {@code finishActivity} as
     * soon as Google confirms sign-in. Falls back to an external browser if no Custom Tabs
     * provider is available.
     */
    private void openInBrowser() {
        Activity activity = getActivity();
        if (!SignInReturnPolicy.isTrustedSignInUrl(mFullSignInUrl) || activity == null || activity.isFinishing()) {
            return;
        }
        mAccountsBeforeBrowser = accountCount();
        mSignInCompleted = false;
        mReturningHome = false;
        try {
            CustomTabsIntent.Builder builder = mCustomTabsSession != null
                    ? new CustomTabsIntent.Builder(mCustomTabsSession)
                    : new CustomTabsIntent.Builder();
            CustomTabsIntent customTabs = builder
                    .setShowTitle(true)
                    .build();
            String browserPkg = mCustomTabPackage != null ? mCustomTabPackage : resolveCustomTabsBrowser();
            if (browserPkg != null) {
                customTabs.intent.setPackage(browserPkg);
            }
            customTabs.intent.setData(Uri.parse(mFullSignInUrl));
            activity.startActivityForResult(customTabs.intent, REQ_CUSTOM_TAB);
        } catch (Exception e) {
            Utils.openLinkExt(activity, mFullSignInUrl);
        }
        mBrowserLaunched = true;
        if (mDoneButton != null) {
            mDoneButton.setVisibility(View.VISIBLE);
        }
    }
}
