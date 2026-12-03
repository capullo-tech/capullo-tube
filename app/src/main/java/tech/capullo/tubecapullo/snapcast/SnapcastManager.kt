package tech.capullo.tubecapullo.snapcast

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tech.capullo.audio.contracts.NowPlaying
import tech.capullo.audio.contracts.PlaybackController
import tech.capullo.audio.player.AudioFocusController
import tech.capullo.audio.player.DeviceSilence
import tech.capullo.audio.player.OutputWatcher
import tech.capullo.audio.snapcast.ClientOnConnect
import tech.capullo.audio.snapcast.ClientOnDisconnect
import tech.capullo.audio.snapcast.ClientOnLatencyChanged
import tech.capullo.audio.snapcast.ClientOnNameChanged
import tech.capullo.audio.snapcast.ClientOnVolumeChanged
import tech.capullo.audio.snapcast.Group
import tech.capullo.audio.snapcast.JoinTarget
import tech.capullo.audio.snapcast.ServerGetStatusResponse
import tech.capullo.audio.snapcast.ServerOnUpdate
import tech.capullo.audio.snapcast.ServerStatusResult
import tech.capullo.audio.snapcast.SnapcastControlClient
import tech.capullo.audio.snapcast.SnapclientProcess
import tech.capullo.audio.snapcast.SnapcontrolPlugin
import tech.capullo.audio.snapcast.SnapserverListenInfo
import tech.capullo.audio.snapcast.SnapserverNsdRegistrar
import tech.capullo.audio.snapcast.SnapserverPorts
import tech.capullo.audio.snapcast.SnapserverProcess
import tech.capullo.audio.snapcast.StreamOnProperties
import tech.capullo.audio.snapcast.Volume
import tech.capullo.audio.snapcast.othersListening
import tech.capullo.tubecapullo.data.settings.AppSettings
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SnapcastManager @Inject constructor(
    @ApplicationContext private val context: Context,
    // Lazy: the settings are read only when the earphones rule needs them, so building this
    // (the activity does, at its start) never waits for the settings file.
    private val settings: Lazy<AppSettings>,
) {
    data class SnapcastState(
        val isBroadcasting: Boolean = false,
        val groups: List<Group> = emptyList(),
        val streamId: String = "",
        val broadcastHttpPort: Int = 0,
        /** Host of the station this device joined from its join URL; null when it plays its own. */
        val listeningTo: String? = null,
        /** The local snapclient's connection, whichever station it plays. */
        val clientConnection: SnapclientProcess.ConnectionState = SnapclientProcess.ConnectionState.STARTING,
        /**
         * The player of the stream the local snapclient plays, as its server reports it:
         * "playing", "paused"…, empty when it reports none. Read only for a joined station; our
         * own broadcast is our own player.
         */
        val streamPlayback: String = "",
        /** The server lets that stream be paused; a QuantumCast broadcaster says no while it locks it. */
        val streamCanPause: Boolean = false,
        /** What the earphones rule holds on this phone ([DeviceSilence]). */
        val silence: DeviceSilence.Status = DeviceSilence.Status.NONE,
    )

    private val _state = MutableStateFlow(SnapcastState())
    val state: StateFlow<SnapcastState> = _state.asStateFlow()

    val localClientId: String get() = SnapclientProcess.localHostId(context)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var snapserverProcess: SnapserverProcess? = null
    private var snapcontrolPlugin: SnapcontrolPlugin? = null
    private var nsdRegistrar: SnapserverNsdRegistrar? = null
    private var snapserverJob: Job? = null

    private var snapclientProcess: SnapclientProcess? = null
    private var snapclientJob: Job? = null
    private var snapclientStateJob: Job? = null
    private var currentSnapclient: ClientTarget? = null
    private var joinJob: Job? = null

    private var audioFocus: AudioFocusController? = null

    private var controlClient: SnapcastControlClient? = null
    private var controlJob: Job? = null

    /**
     * This phone's own player, while PlaybackService runs: what the earphones rule pauses and
     * plays when the broadcast is this phone's own. Main thread.
     */
    interface LocalPlayer {
        /** Playing, or about to: a track that still loads plays in a moment. */
        val playing: Boolean

        fun play()

        fun pause()
    }

    var localPlayer: LocalPlayer? = null

    // --- Earphones or a Bluetooth speaker disconnect ---
    // The rules are DeviceSilence (capullo-audio); this is what they do to this phone. It lives
    // here, not in PlaybackService, because a phone that only joined another phone's broadcast
    // plays through this class with no service running. "Silent on this device" is the local
    // snapclient stopped and the audio focus given up, with [currentSnapclient] kept so that
    // [DeviceSilence.Device.comeBack] can dial the same station again. Main thread only.
    private val deviceSilence = DeviceSilence(
        device = object : DeviceSilence.Device {
            override fun session(): DeviceSilence.Session {
                val st = _state.value
                val joined = st.listeningTo != null
                return DeviceSilence.Session(
                    // A joined stream that reports no player state counts as playing: the rule
                    // then cannot let it sound from the phone's speaker, and such a stream also
                    // reports canPause false, so it is never paused for the others either.
                    playing = if (joined) {
                        st.streamPlayback.isEmpty() || st.streamPlayback == PLAYING
                    } else {
                        localPlayer?.playing == true
                    },
                    audibleHere = snapclientProcess != null,
                    othersListen = st.groups.othersListening(localClientId),
                    mayPause = !joined || st.streamCanPause,
                )
            }

            override fun goSilent() {
                destroySnapclientProcess()
                audioFocus?.abandon()
            }

            override fun comeBack(askedByUser: Boolean): Boolean {
                val granted = audioFocus?.request() == true
                if (!askedByUser && !granted) return false
                val target = currentSnapclient
                if (target != null && snapclientProcess == null) launchSnapclientProcess(target)
                return true
            }

            override fun pauseBroadcast() {
                if (_state.value.listeningTo != null) sendStreamControl(PAUSE) else localPlayer?.pause()
            }

            override fun playBroadcast(askedByUser: Boolean): Boolean {
                if (!askedByUser && audioFocus?.request() != true) return false
                if (_state.value.listeningTo != null) sendStreamControl(PLAY) else localPlayer?.play()
                return true
            }
        },
        settings = {
            val s = settings.get()
            DeviceSilence.Settings(
                resumeOnReconnect = s.resumeOnReconnect.value,
                resumeOnAppOpen = s.resumeOnAppOpen.value,
                reconnectWindowMin = s.reconnectWindowMin.value,
            )
        },
        nowMs = SystemClock::elapsedRealtime,
        log = { Log.i(SILENCE_TAG, it) },
    )

    // Registered while a local snapclient session exists (own broadcast or a joined station),
    // so a reconnect is still seen while the phone is silent.
    private val outputWatcher by lazy {
        OutputWatcher(
            context,
            onDisconnected = deviceSilence::onOutputDisconnected,
            onConnected = deviceSilence::onOutputConnected,
        )
    }

    init {
        scope.launch { deviceSilence.status.collect { s -> _state.update { it.copy(silence = s) } } }
    }

    /** This phone is silent after a disconnect while the broadcast may play on. Any thread. */
    val silentHere: Boolean get() = deviceSilence.status.value.silentHere

    /**
     * Play was pressed on this phone: the app's button, the notification, the lock screen, an
     * earbud button. Not a Play that another listener sent. True when the press is used up and
     * the caller must not play this phone's own player: the sound is back here, or the joined
     * station was asked to play, which its broadcast does and this phone's player does not.
     * Main thread.
     */
    fun playPressedHere(): Boolean {
        val held = deviceSilence.status.value.hold != DeviceSilence.Hold.NONE
        if (deviceSilence.onPlayPressed()) return true
        if (held && _state.value.listeningTo != null) {
            sendStreamControl(PLAY)
            return true
        }
        return false
    }

    /** A pause that somebody asked for: on this phone, or a listener of our broadcast. Main thread. */
    fun pausedByRequest() = deviceSilence.onUserPause()

    /** Our own player plays again, whoever asked: a pause of the earphones rule is over. Main thread. */
    fun ownBroadcastPlays() = deviceSilence.onBroadcastPlaying()

    /** The app came to the front, not only for a new configuration. Main thread. */
    fun appOpened() = deviceSilence.onAppOpened()

    /** A stream command to the joined station's server, as its listeners' web players send. */
    private fun sendStreamControl(command: String) {
        val streamId = _state.value.streamId
        if (streamId.isEmpty()) {
            Log.w(SILENCE_TAG, "$command: the joined station named no stream yet, not sent")
            return
        }
        scope.launch { controlClient?.sendStreamControl(streamId, command) }
    }

    fun prepareBroadcast(): String {
        stopBroadcast()
        return SnapserverProcess(
            context,
            STREAM_NAME,
            SnapserverPorts.free(),
            controlSocketName = SnapserverProcess.controlSocketName(context),
        ).also { snapserverProcess = it }.pipeFilepath
    }

    fun startBroadcast(nowPlaying: StateFlow<NowPlaying>, controller: PlaybackController) {
        // Playing here takes the speaker back from a joined station.
        leave()
        if (_state.value.isBroadcasting) return
        outputWatcher.start()
        val snapserver = snapserverProcess
            ?: SnapserverProcess(
                context,
                STREAM_NAME,
                SnapserverPorts.free(),
                controlSocketName = SnapserverProcess.controlSocketName(context),
            ).also { snapserverProcess = it }
        val ports = snapserver.ports
        Log.d(TAG, "Starting broadcast stack (stream=${ports.streamPort} http=${ports.httpPort})")
        snapcontrolPlugin = SnapcontrolPlugin(
            nowPlaying,
            controller,
            scope.coroutineContext[Job]!!,
            socketName = snapserver.controlSocketName,
        ).also { it.start() }
        snapserverJob = scope.launch { snapserver.start() }
        startLocalSnapclient(ClientTarget("localhost", ports.streamPort))
        nsdRegistrar = SnapserverNsdRegistrar(context)
            .also { it.start(STREAM_NAME, ports.streamPort, ports.tcpPort, ports.httpPort) }
        startControl("localhost", ports.httpPort)
        _state.update { it.copy(isBroadcasting = true, broadcastHttpPort = ports.httpPort) }
    }

    fun notifyPropertiesChanged() {
        snapcontrolPlugin?.notifyPropertiesChanged()
    }

    fun reclaimAudioFocus() {
        // Not while this phone is silent after a disconnect: a Play of another listener would take
        // the focus from whatever the user plays on this phone now, for no sound of ours. Play on
        // this phone ends the silence before it gets here.
        if (silentHere) return
        audioFocus?.let {
            it.request()
            it.refocus()
        }
    }

    fun adjustClientVolume(clientId: String, percent: Int, muted: Boolean) {
        _state.update { st ->
            st.copy(
                groups = st.groups.map { group ->
                    group.copy(
                        clients = group.clients.map { c ->
                            if (c.id == clientId) c.copy(config = c.config.copy(volume = Volume(muted, percent))) else c
                        },
                    )
                },
            )
        }
        scope.launch { controlClient?.sendSetVolume(clientId, muted, percent) }
    }

    fun adjustClientLatency(clientId: String, latencyMs: Int) {
        scope.launch { controlClient?.sendSetLatency(clientId, latencyMs) }
    }

    fun stopBroadcast() {
        if (snapserverProcess == null && snapcontrolPlugin == null) return
        Log.d(TAG, "Stopping broadcast stack")
        nsdRegistrar?.stop()
        nsdRegistrar = null
        snapcontrolPlugin?.stop()
        snapcontrolPlugin = null
        // A joined station outlives our broadcast stack: its snapclient and control client, and the
        // groups that client reports, are not ours to stop.
        val listening = _state.value.listeningTo != null
        if (!listening) {
            stopControl()
            stopLocalSnapclient()
        }
        snapserverJob?.cancel()
        snapserverJob = null
        snapserverProcess = null
        _state.update {
            val stopped = it.copy(isBroadcasting = false)
            if (listening) stopped else stopped.copy(groups = emptyList(), streamId = "")
        }
    }

    /**
     * Listens to the station a join URL points at: this device's snapclient and control client leave
     * our own snapserver for it, so the groups, client volumes and latencies are the station's. Our
     * broadcast stack keeps running; the caller pauses local playback. Through the tunnel both go
     * over the tunnel's 443: snapclient streams over `wss`, JSON-RPC runs on `wss://host/jsonrpc`. On
     * the LAN the station's `listen.json` names the stream and HTTP ports, with the URL's port-block
     * guess as the fallback. Ended by [leave], or by playing something here ([startBroadcast]).
     */
    fun join(station: JoinTarget) {
        Log.i(TAG, "join host=${station.host} httpPort=${station.httpPort} secure=${station.secure}")
        joinJob?.cancel()
        stopControl()
        // A new session: whatever the rule held was about the one before.
        deviceSilence.reset()
        outputWatcher.start()
        _state.update {
            it.copy(
                listeningTo = station.host,
                clientConnection = SnapclientProcess.ConnectionState.STARTING,
                groups = emptyList(),
                streamId = "",
                streamPlayback = "",
                streamCanPause = false,
            )
        }
        joinJob = scope.launch {
            // Through the tunnel only its HTTPS port is reachable: no listen.json, no port block.
            val ports = if (station.secure) {
                null
            } else {
                SnapserverListenInfo.fetch(station.host, station.httpPort) ?: station.ports
            }
            val client = ClientTarget(station.host, ports?.streamPort ?: station.port, station.scheme)
            val httpPort = ports?.httpPort ?: station.httpPort
            ensureActive()
            Log.i(TAG, "join dial=${client.scheme}://${client.host}:${client.port} control=$httpPort")
            startLocalSnapclient(client)
            startControl(station.host, httpPort, secure = station.secure)
        }
    }

    /**
     * Stops listening to a joined station; our own broadcast, if running, gets the speaker and the
     * control client back.
     */
    fun leave() {
        if (_state.value.listeningTo == null) return
        Log.i(TAG, "leave host=${_state.value.listeningTo}")
        joinJob?.cancel()
        joinJob = null
        deviceSilence.reset()
        _state.update {
            it.copy(listeningTo = null, groups = emptyList(), streamId = "", streamPlayback = "", streamCanPause = false)
        }
        val server = snapserverProcess
        if (_state.value.isBroadcasting && server != null) {
            startLocalSnapclient(ClientTarget("localhost", server.ports.streamPort))
            startControl("localhost", server.ports.httpPort)
        } else {
            stopLocalSnapclient()
            stopControl()
        }
    }

    private fun startLocalSnapclient(target: ClientTarget) {
        destroySnapclientProcess()
        currentSnapclient = target
        launchSnapclientProcess(target)
        val focus = audioFocus ?: AudioFocusController(
            context,
            onPause = { scope.launch { destroySnapclientProcess() } },
            onResume = {
                scope.launch {
                    val t = currentSnapclient
                    if (t != null && snapclientProcess == null) {
                        launchSnapclientProcess(t)
                    }
                }
            },
        ).also { audioFocus = it }
        focus.request()
    }

    private fun launchSnapclientProcess(target: ClientTarget) {
        val sc = SnapclientProcess(context).also { snapclientProcess = it }
        snapclientStateJob = scope.launch {
            sc.connectionState.collect { c -> _state.update { it.copy(clientConnection = c) } }
        }
        snapclientJob = scope.launch { sc.start(target.host, target.port, scheme = target.scheme) }
    }

    private fun destroySnapclientProcess() {
        snapclientStateJob?.cancel()
        snapclientStateJob = null
        snapclientJob?.cancel()
        snapclientJob = null
        snapclientProcess?.destroy()
        snapclientProcess = null
    }

    private fun stopLocalSnapclient() {
        destroySnapclientProcess()
        currentSnapclient = null
        audioFocus?.abandon()
        outputWatcher.stop()
        deviceSilence.reset()
    }

    private fun startControl(host: String, httpPort: Int, secure: Boolean = false) {
        stopControl()
        val client = SnapcastControlClient(host, httpPort, secure).also { controlClient = it }
        controlJob = scope.launch {
            client.initialize()
            client.notifications.collect { notif ->
                when (notif) {
                    is ServerGetStatusResponse -> applyServer(notif.result)
                    is ServerOnUpdate -> applyServer(notif.params)
                    is ClientOnVolumeChanged -> _state.update { st ->
                        st.copy(
                            groups = st.groups.map { group ->
                                group.copy(
                                    clients = group.clients.map { c ->
                                        if (c.id == notif.params.clientId) {
                                            c.copy(config = c.config.copy(volume = notif.params.volume))
                                        } else {
                                            c
                                        }
                                    },
                                )
                            },
                        )
                    }
                    is ClientOnLatencyChanged -> _state.update { st ->
                        st.copy(
                            groups = st.groups.map { group ->
                                group.copy(
                                    clients = group.clients.map { c ->
                                        if (c.id == notif.params.clientId) {
                                            c.copy(config = c.config.copy(latency = notif.params.latency))
                                        } else {
                                            c
                                        }
                                    },
                                )
                            },
                        )
                    }
                    is ClientOnConnect,
                    is ClientOnDisconnect,
                    is ClientOnNameChanged,
                    -> controlClient?.sendGetStatus()
                    is StreamOnProperties -> notif.params.let { p ->
                        applyStreamPlayer(p.id, p.properties.playbackStatus, p.properties.canPause)
                    }
                    else -> {}
                }
            }
        }
    }

    private fun stopControl() {
        controlJob?.cancel()
        controlJob = null
        runCatching { controlClient?.close() }
        controlClient = null
    }

    private suspend fun applyServer(result: ServerStatusResult) {
        val groups = result.server.groups
        _state.update {
            it.copy(groups = groups, streamId = groups.firstOrNull()?.streamId ?: it.streamId)
        }
        val streamId = _state.value.streamId
        result.server.streams.find { it.id == streamId }?.properties?.let { p ->
            applyStreamPlayer(streamId, p.playbackStatus.orEmpty(), p.canPause)
        }
        mergeGroupsIfNeeded(groups)
    }

    /** What the server says of the player of [streamId]; only the one the local snapclient plays counts. */
    private fun applyStreamPlayer(streamId: String, playback: String, canPause: Boolean) {
        if (streamId != _state.value.streamId) return
        _state.update { it.copy(streamPlayback = playback, streamCanPause = canPause) }
        // A joined station that plays again, whoever asked: a pause of the earphones rule is over.
        if (playback == PLAYING && _state.value.listeningTo != null) {
            scope.launch(Dispatchers.Main) { deviceSilence.onBroadcastPlaying() }
        }
    }

    private fun mergeGroupsIfNeeded(groups: List<Group>) {
        val groupsWithConnected = groups.filter { g -> g.clients.any { it.connected } }
        if (groupsWithConnected.size <= 1) return
        val targetGroupId = groupsWithConnected.first().id
        val connectedIds = groups.flatMap { it.clients }.filter { it.connected }.map { it.id }
        scope.launch { controlClient?.sendGroupSetClients(targetGroupId, connectedIds) }
        Log.d(TAG, "Merging ${groupsWithConnected.size} groups → $targetGroupId (${connectedIds.size} clients)")
    }

    /** Where the local snapclient dials: our own snapserver, or a joined station. */
    private data class ClientTarget(val host: String, val port: Int, val scheme: String = "tcp")

    companion object {
        const val TAG = "SnapcastManager"

        private const val STREAM_NAME = "CapulloTube"

        /** The earphones rule's decisions, one info line each (also DeviceSilence's own). */
        private const val SILENCE_TAG = "DeviceSilence"

        // Snapcast's MPRIS words: a stream's playbackStatus, and the Stream.Control commands.
        private const val PLAYING = "playing"
        private const val PLAY = "play"
        private const val PAUSE = "pause"
    }
}
