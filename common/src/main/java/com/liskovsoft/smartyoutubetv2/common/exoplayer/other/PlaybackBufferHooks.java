package com.liskovsoft.smartyoutubetv2.common.exoplayer.other;

import android.content.Context;
import androidx.annotation.Nullable;

import com.google.android.exoplayer2.LoadControl;
import com.google.android.exoplayer2.upstream.DataSource;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;

/**
 * Opt-in extension hooks allowing flavor-specific builds (such as phone {@code stmobile})
 * to supply a custom low-RAM {@link LoadControl}, wrap DASH media {@link DataSource.Factory}
 * with single-video flash disk caching, and observe media source openings without altering
 * upstream TV playback behavior (all hooks default to {@code null}).
 */
public final class PlaybackBufferHooks {
    public interface LoadControlFactory {
        @Nullable
        LoadControl create(Context context, int bufferType);
    }

    public interface MediaDataSourceDecorator {
        DataSource.Factory decorate(Context context, DataSource.Factory upstream);
    }

    public interface MediaSourceListener {
        void onDashOpened(@Nullable MediaItemFormatInfo formatInfo);
        void onSabrOpened(@Nullable MediaItemFormatInfo formatInfo);
        void onOtherOpened(@Nullable String sourceTag);
        void onPlayerReleased();
    }

    @Nullable
    public static volatile LoadControlFactory sLoadControlFactory;

    @Nullable
    public static volatile MediaDataSourceDecorator sMediaDataSourceDecorator;

    @Nullable
    public static volatile MediaSourceListener sMediaSourceListener;

    private PlaybackBufferHooks() {}
}
