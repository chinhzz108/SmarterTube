package com.liskovsoft.smartyoutubetv2.tv.ui.playback.mod.surface;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.view.LayoutInflater;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.TextureView.SurfaceTextureListener;
import android.view.View;
import android.view.ViewGroup;
import com.liskovsoft.smartyoutubetv2.tv.R;

public class TextureViewWrapper implements SurfaceWrapper {
    private int mState = SURFACE_NOT_CREATED;
    private final TextureView mVideoSurface;
    private SurfaceHolder.Callback mMediaPlaybackCallback;
    private Surface mSurface;

    @SuppressLint("WrongConstant")
    public TextureViewWrapper(Context context, ViewGroup root) {
        mVideoSurface = (TextureView) LayoutInflater.from(context).inflate(
                R.layout.lb_video_texture, root, false);
        mVideoSurface.setSurfaceTextureListener(new SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                releaseCachedSurface();
                mSurface = new Surface(surface);
                if (mMediaPlaybackCallback != null) {
                    mMediaPlaybackCallback.surfaceCreated(new TextureViewSurfaceHolder(mSurface));
                }
                mState = SURFACE_CREATED;
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                if (mSurface == null || !mSurface.isValid()) {
                    releaseCachedSurface();
                    mSurface = new Surface(surface);
                }
                if (mMediaPlaybackCallback != null) {
                    mMediaPlaybackCallback.surfaceChanged(new TextureViewSurfaceHolder(mSurface), 4, width, height);
                }
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                if (mMediaPlaybackCallback != null) {
                    mMediaPlaybackCallback.surfaceDestroyed(new TextureViewSurfaceHolder(mSurface));
                }
                releaseCachedSurface();
                mState = SURFACE_NOT_CREATED;

                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {

            }
        });
    }

    private void releaseCachedSurface() {
        if (mSurface != null) {
            try {
                mSurface.release();
            } catch (Throwable ignored) {
            }
            mSurface = null;
        }
    }

    /**
     * Adds {@link SurfaceHolder.Callback} to {@link SurfaceView}.
     */
    public void setSurfaceHolderCallback(SurfaceHolder.Callback callback) {
        mMediaPlaybackCallback = callback;

        if (callback != null) {
            if (mState == SURFACE_CREATED) {
                if ((mSurface == null || !mSurface.isValid()) && mVideoSurface.getSurfaceTexture() != null) {
                    releaseCachedSurface();
                    mSurface = new Surface(mVideoSurface.getSurfaceTexture());
                }
                if (mSurface != null) {
                    mMediaPlaybackCallback.surfaceCreated(new TextureViewSurfaceHolder(mSurface));
                }
            }
        }
    }

    @Override
    public View getSurfaceView() {
        return mVideoSurface;
    }
}
