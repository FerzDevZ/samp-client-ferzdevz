// Clean-room rewrite. Provenance, pinned names and what libGame.so expects: docs/OSWRAPPER.md.
package com.rockstargames.oswrapper.view;

import android.util.Log;

import com.rockstargames.oswrapper.GameActivityBase;
import com.rockstargames.oswrapper.GameThread;

/**
 * Menu music entry point the engine reaches through {@code GamePlatformServices.playlistOpen}.
 *
 * This client ships with menu music disabled: it builds no playlist and never touches
 * {@code MediaStore}, so it needs no audio-media permission. Asking for that permission
 * here made Android show the "access music and audio" dialog on every launch, for a feature that
 * cannot play anything. The engine gets the same answer a device without music always got: an
 * empty playlist and zero tracks, delivered through {@code onPlaylistOpenComplete}.
 *
 * The playback methods stay because {@code libGame.so} calls them by literal name
 * (tests/pins/oswrapper-pins.txt); with no playlist they are the no-op the engine already
 * handles when {@code playlistCount()} is zero.
 */
public final class PlaylistHandler implements GameViewHandler {

    private static final String TAG = "GameView.PlaylistHandler";

    private GameActivityBase activity;

    // --- open ---------------------------------------------------------------

    /** The engine asked for a named playlist. Report it as unavailable, without a permission. */
    public void open(final String name) {
        if (name == null) {
            throw new NullPointerException("name is null");
        }
        Log.i(TAG, "open: " + name + " ignored, menu music is not enabled");
        GameActivityBase host = activity;
        if (host != null) {
            host.runOnUiThread(this::reportEmpty);
        } else {
            reportEmpty();
        }
    }

    private void reportEmpty() {
        GameThread.INSTANCE.onPlaylistOpenComplete(false, 0);
    }

    // --- playback -----------------------------------------------------------

    public void play() {
        // No playlist exists, so there is nothing to prepare.
    }

    public void pause() {
        // No playlist exists, so nothing is playing.
    }

    public void stop() {
        // No playlist exists, so nothing is playing.
    }

    public void setVolume(final float volume) {
        Log.i(TAG, "setVolume: " + volume + " (no playlist)");
    }

    // --- GameViewHandler ----------------------------------------------------

    @Override
    public void setup(GameActivityBase activity) {
        if (activity == null) {
            throw new NullPointerException("activity is null");
        }
        this.activity = activity;
    }

    @Override
    public void onPause() {
        // Nothing is playing across the pause.
    }

    @Override
    public void onResume() {
        // Nothing to resume: the playlist is always empty.
    }

    // --- accessors ----------------------------------------------------------

    public int getCount() {
        return 0;
    }

    public boolean isPlaying() {
        return false;
    }
}
