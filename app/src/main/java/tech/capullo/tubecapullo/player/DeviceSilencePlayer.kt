package tech.capullo.tubecapullo.player

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * The player as the media session shows it (notification, lock screen, earbud and Bluetooth
 * buttons), with the earphones rule (DeviceSilence in capullo-audio) on top.
 *
 * While this phone is silent after its earphones disconnected, the broadcast plays on for the
 * others, so ExoPlayer plays. The next press on this phone must still be Play, because that is
 * what it does: it brings the sound back here, and only the press after it is a Pause for
 * everybody. So this player reports "not playing" while [silentHere], and a Play goes to
 * [playPressedHere] first, which says whether the press was used up. A Pause tells [pausedHere]
 * that somebody asked for it, which a reconnect must not undo.
 *
 * It is playWhenReady that reports false, not only isPlaying with a suppression reason: Media3
 * 1.9 turns an earbud's play/pause key into Pause whenever playWhenReady is true
 * (MediaSessionImpl.applyMediaButtonKeyEvent), so a suppressed-but-ready player would pause the
 * broadcast for everybody on the first earbud press. The cost is that Media3 no longer sees
 * playback as ongoing; PlaybackService.onUpdateNotification keeps the service in the foreground
 * for it.
 *
 * A [ForwardingSimpleBasePlayer], not a ForwardingPlayer: its listeners hear the state that
 * [getState] reports, so a Play of another listener that starts ExoPlayer does not turn this
 * phone's button to Pause while it is silent, and [silenceChanged] tells them when only the
 * silence changed. Application (main) thread only, as every Player call.
 */
@OptIn(UnstableApi::class)
internal class DeviceSilencePlayer(
    player: Player,
    private val silentHere: () -> Boolean,
    private val playPressedHere: () -> Boolean,
    private val pausedHere: () -> Unit,
) : ForwardingSimpleBasePlayer(player) {
    override fun getState(): State {
        val state = super.getState()
        if (!silentHere()) return state
        return state.buildUpon()
            .setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        // Used up: the sound is back here, and the broadcast already plays (or, on a phone that
        // joined another one's broadcast, was asked to play): this phone's ExoPlayer stays as is.
        if (playWhenReady && playPressedHere()) return Futures.immediateVoidFuture()
        if (!playWhenReady) pausedHere()
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    /** The silence began or ended: the play state the listeners know is no longer the shown one. */
    fun silenceChanged() = invalidateState()
}
