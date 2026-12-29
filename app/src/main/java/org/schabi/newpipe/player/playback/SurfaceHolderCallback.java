package org.schabi.newpipe.player.playback;

import android.content.Context;
import android.view.SurfaceHolder;

import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.video.PlaceholderSurface;

/**
 * Prevent error message: 'Unrecoverable player error occurred'
 * In case of rotation some users see this kind of error which is preventable
 * having a Callback that handles the lifecycle of the surface.
 * <p>
 * How?: In case we are no longer able to write to the surface e.g. through rotation/putting in
 * background we set a DummySurface. Although it works on API >= 23 only.
 * Result: we get a little video interruption (audio is still fine) but we won't get the
 * 'Unrecoverable player error occurred' error message.
 * <p>
 * This implementation is based on:
 * 'ExoPlayer stuck in buffering after re-adding the surface view a few time #2703'
 * <p>
 * -> exoplayer fix suggestion link
 * https://github.com/google/ExoPlayer/issues/2703#issuecomment-300599981
 */
public final class SurfaceHolderCallback implements SurfaceHolder.Callback {

    private final Context context;
    private final Player player;
    private PlaceholderSurface placeholderSurface;
    private Player.Listener labFirstFrame;
    private long labDestroyedAt;

    public SurfaceHolderCallback(final Context context, final Player player) {
        this.context = context;
        this.player = player;
    }

    @Override
    public void surfaceCreated(final SurfaceHolder holder) {
        player.setVideoSurface(holder.getSurface());
        // NewPipe Lab: only a measurement. After the picture area was built anew (e.g. the
        // phone was turned), note how long the picture took to come back and whether playback
        // stalled meanwhile. Sound and position are not touched here.
        if (placeholderSurface != null) {
            try {
                if (labFirstFrame != null) {
                    player.removeListener(labFirstFrame);
                }
                final long created = android.os.SystemClock.elapsedRealtime();
                final long gap = labDestroyedAt == 0 ? -1 : created - labDestroyedAt;
                final int state = player.getPlaybackState();
                labFirstFrame = new Player.Listener() {
                    private boolean stalled;

                    @Override
                    public void onPlaybackStateChanged(final int playbackState) {
                        stalled |= playbackState == Player.STATE_BUFFERING;
                    }

                    @Override
                    public void onRenderedFirstFrame() {
                        player.removeListener(this);
                        labFirstFrame = null;
                        org.schabi.newpipe.lab.Lab.surfaceReady(
                                android.os.SystemClock.elapsedRealtime() - created,
                                player.getVideoSize().height, gap, state, stalled);
                    }
                };
                player.addListener(labFirstFrame);
            } catch (final Exception ignored) {
                // then there is simply no measurement
            }
        }
    }

    @Override
    public void surfaceChanged(final SurfaceHolder holder,
                               final int format,
                               final int width,
                               final int height) {
    }

    @Override
    public void surfaceDestroyed(final SurfaceHolder holder) {
        labDestroyedAt = android.os.SystemClock.elapsedRealtime();
        if (placeholderSurface == null) {
            placeholderSurface = PlaceholderSurface.newInstanceV17(context, false);
        }
        player.setVideoSurface(placeholderSurface);
    }

    public void release() {
        if (placeholderSurface != null) {
            placeholderSurface.release();
            placeholderSurface = null;
        }
    }
}
