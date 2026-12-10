package com.liskovsoft.smartyoutubetv2.mobile.cast;

/**
 * What the TV last told us it is playing, with the position extrapolated between updates (the TV only
 * posts state changes and an occasional time update). Pure logic, unit-tested.
 */
final class CastPlayback {
    volatile String videoId;
    volatile long positionMs = -1;
    volatile long durationMs = -1;
    volatile int state = LoungeProtocol.STATE_IDLE;
    volatile int volume = -1;
    private long mUpdatedAtMs;

    /** Folds one TV event in; returns true when something shown on screen changed. */
    synchronized boolean apply(LoungeProtocol.Event event, long nowMs) {
        switch (event.name) {
            case "nowPlaying": {
                if (event.payload == null) {
                    return false;
                }
                String id = event.payload.isNull("videoId") ? null : event.payload.optString("videoId", null);
                if (id == null || id.isEmpty()) {
                    videoId = null;
                    positionMs = -1;
                    durationMs = -1;
                    state = LoungeProtocol.STATE_IDLE;
                    mUpdatedAtMs = nowMs;
                    return true;
                }
                boolean videoChanged = !id.equals(videoId);
                videoId = id;
                long position = event.millis("currentTime");
                long duration = event.millis("duration");
                if (position >= 0) {
                    positionMs = position;
                } else if (videoChanged) {
                    positionMs = 0;
                }
                if (duration > 0) {
                    durationMs = duration;
                } else if (videoChanged) {
                    durationMs = -1;
                }
                state = event.intValue("state", state);
                mUpdatedAtMs = nowMs;
                return true;
            }
            case "onStateChange": {
                if (event.payload == null) {
                    return false;
                }
                String id = event.payload.isNull("videoId") ? null : event.payload.optString("videoId", null);
                if (id != null && !id.isEmpty()) {
                    if (!id.equals(videoId)) {
                        durationMs = -1;
                    }
                    videoId = id;
                }
                long position = event.millis("currentTime");
                long duration = event.millis("duration");
                if (position >= 0) {
                    positionMs = position;
                }
                if (duration > 0) {
                    durationMs = duration;
                }
                state = event.intValue("state", state);
                mUpdatedAtMs = nowMs;
                return true;
            }
            case "onVolumeChanged":
                int v = event.intValue("volume", -1);
                if (v >= 0) {
                    volume = v;
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    /** Position now: the last reported one plus the time since, while playing; clamped to the duration. */
    synchronized long positionAt(long nowMs) {
        if (positionMs < 0) {
            return -1;
        }
        long position = positionMs;
        if (state == LoungeProtocol.STATE_PLAYING) {
            position += Math.max(0, nowMs - mUpdatedAtMs);
        }
        return durationMs > 0 ? Math.min(position, durationMs) : position;
    }

    synchronized boolean isPlaying() {
        return state == LoungeProtocol.STATE_PLAYING;
    }

    synchronized String getVideoId() {
        return videoId;
    }

    synchronized long getDurationMs() {
        return durationMs;
    }

    synchronized int getState() {
        return state;
    }

    synchronized int getVolume() {
        return volume;
    }

    synchronized void setVolume(int newVolume) {
        volume = Math.max(0, Math.min(100, newVolume));
    }

    /** Local optimistic updates so buttons feel instant before the TV confirms. */
    synchronized void assume(int newState, long positionNowMs, long nowMs) {
        state = newState;
        if (positionNowMs >= 0) {
            positionMs = positionNowMs;
        }
        mUpdatedAtMs = nowMs;
    }

    synchronized void reset(String newVideoId, long startMs, long nowMs) {
        videoId = newVideoId;
        positionMs = startMs;
        durationMs = -1;
        state = LoungeProtocol.STATE_PLAYING;
        mUpdatedAtMs = nowMs;
    }
}
