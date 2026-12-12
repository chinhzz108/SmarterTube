package com.google.android.exoplayer2.upstream;

/**
 * Optional hook for {@link DataSource} implementations that can immediately abort an active
 * blocking network open/read from another thread (for example, when ExoPlayer cancels an
 * in-flight chunk load during a user seek).
 */
public interface CancelableDataSource {

  /**
   * Aborts any currently in-flight request without poisoning subsequent {@link DataSource#open}
   * calls on the same reused instance. Must be safe to call from any thread.
   */
  void cancel();
}
