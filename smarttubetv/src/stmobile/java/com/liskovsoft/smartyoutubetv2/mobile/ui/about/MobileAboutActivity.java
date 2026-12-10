package com.liskovsoft.smartyoutubetv2.mobile.ui.about;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBenchmark;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SystemBarInsets;
import com.liskovsoft.smartyoutubetv2.mobile.update.MobileUpdateChecker;
import com.liskovsoft.smartyoutubetv2.mobile.update.MobileUpdateFlow;
import com.liskovsoft.smartyoutubetv2.tv.BuildConfig;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * About screen — the fork-attribution surface. Shows app name, current version (from
 * the stmobile flavor block in build.gradle, NOT upstream defaultConfig), and explicit
 * credit + links to upstream SmartTube and this fork. This is the in-app "this is a
 * fork, not original code" disclosure.
 *
 * "Check for updates" does a real, scheme-aware check against the fork's GitHub releases
 * (see {@link MobileUpdateChecker}): it parses the SmarterTube version out of each release
 * tag, honours the release channel, and picks the APK for this device's ABI — rather than
 * the upstream AppUpdateChecker, which points at SmartTube's own (TV) release URLs.
 */
public class MobileAboutActivity extends AppCompatActivity {
    private boolean mChecking;
    private boolean mBenchmarking;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.mobile_about_activity);
        SystemBarInsets.apply(this); // not a MobileActivity, so apply the #37 inset fix here

        ((TextView) findViewById(R.id.about_version))
                .setText(getString(R.string.mobile_about_version, BuildConfig.VERSION_NAME));

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        findViewById(R.id.link_upstream).setOnClickListener(v ->
                openUrl(getString(R.string.mobile_about_url_upstream)));
        findViewById(R.id.link_star).setOnClickListener(v ->
                openUrl(getString(R.string.mobile_about_url_fork)));
        findViewById(R.id.link_share).setOnClickListener(v -> shareApp());
        findViewById(R.id.link_report).setOnClickListener(v ->
                openUrl(getString(R.string.mobile_about_url_report)));
        findViewById(R.id.link_telegram).setOnClickListener(v ->
                openUrl(getString(R.string.mobile_about_url_telegram)));
        findViewById(R.id.link_discord).setOnClickListener(v ->
                openUrl(getString(R.string.mobile_about_url_discord)));

        findViewById(R.id.btn_check_updates).setOnClickListener(v -> checkForUpdates());
        TextView benchBtn = findViewById(R.id.btn_run_benchmark);
        if (benchBtn != null) {
            benchBtn.setOnClickListener(v -> runBenchmark());
        }
        if (getIntent() != null && getIntent().getBooleanExtra("run_benchmark", false)) {
            runBenchmark();
        }
    }

    private void runBenchmark() {
        if (mBenchmarking) {
            return;
        }
        mBenchmarking = true;
        TextView benchBtn = findViewById(R.id.btn_run_benchmark);
        if (benchBtn != null) {
            benchBtn.setText(R.string.mobile_about_benchmark_running);
        }
        new Thread(() -> {
            TubeTubeRustBenchmark.Report report = null;
            Throwable error = null;
            try {
                report = TubeTubeRustBenchmark.runAll();
            } catch (Throwable t) {
                error = t;
            }
            final TubeTubeRustBenchmark.Report finalReport = report;
            final Throwable finalError = error;
            runOnUiThread(() -> {
                mBenchmarking = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (benchBtn != null) {
                    benchBtn.setText(R.string.mobile_about_benchmark);
                }
                if (finalReport == null) {
                    Toast.makeText(this, "Benchmark failed: " + (finalError != null ? finalError.getMessage() : "unknown"),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle(R.string.mobile_about_benchmark_title)
                        .setMessage(finalReport.formatSummary())
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            });
        }, "tubetube-bench").start();
    }

    /**
     * Kicks off a scheme-aware update check. {@link MobileUpdateChecker} runs the network/parse
     * work off the main thread and calls back here on the main thread; we bail if finishing.
     */
    private void checkForUpdates() {
        if (mChecking) {
            return;
        }
        mChecking = true;
        ((TextView) findViewById(R.id.btn_check_updates)).setText(R.string.mobile_about_checking);

        MobileUpdateChecker.check(
                getString(R.string.mobile_about_url_releases_api),
                BuildConfig.VERSION_NAME,
                result -> {
                    mChecking = false;
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    ((TextView) findViewById(R.id.btn_check_updates))
                            .setText(R.string.mobile_about_check_updates);
                    showResult(result);
                });
    }

    private void showResult(MobileUpdateChecker.Result result) {
        MobileUpdateFlow.showResult(this, result);
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            // No browser installed (or it refused): show the address so it isn't a dead tap.
            Toast.makeText(this, getString(R.string.mobile_about_no_browser, url), Toast.LENGTH_LONG).show();
        }
    }

    private void shareApp() {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, getString(R.string.mobile_about_share_text,
                        getString(R.string.mobile_about_url_fork)));
        try {
            startActivity(Intent.createChooser(send, getString(R.string.mobile_about_link_share)));
        } catch (Exception ignored) {
        }
    }
}
