# CapulloTube

An Android app that turns one phone into a YouTube radio station for the whole room.

The phone plays YouTube audio and broadcasts it in sync over the LAN with
[Snapcast](https://github.com/badaix/snapcast). Other phones, Raspberry Pis and web browsers listen
as clients. You pick one song. The app extends it into an endless radio:

- The radio plays the song's YouTube Mix, its top related videos, and songs
  [Last.fm](https://www.last.fm) finds similar that YouTube did not offer, in rounds: one song of
  each, each list in its own order. When the queue runs low, the radio continues from the last
  song played.
- **♥ Like** saves the song. It also blends in 2 songs like it after the current song, one of
  them from Last.fm when it found any, in a radio or a list (Settings can change the count, or
  switch to "Save only" or "Switch now").
- **Next** goes to the next song. A skip is not a signal.
- **⌕ Search** starts somewhere new.
- **Lyrics** show under the Player's controls when a song has them: synced lyrics from
  [LRCLIB](https://lrclib.net), or lyrics pasted into the video description. LRCLIB receives the
  artist, the title and the duration of each song that plays; Settings > Look up lyrics online
  turns that off. Tap the lyrics for all of them; hold them to switch between a slim tab and a
  card with the current line.
- **Similar songs** come from Last.fm. Last.fm receives the artist and title of each song a
  radio expands; each new suggestion is looked up once on YouTube and remembered. Settings >
  Similar songs turns this off, picks the Depth (Familiar or Deep), and takes an optional
  personal Last.fm API key in place of the app's. Last.fm answers are cached for 30 days, calls
  are spaced, and a rate-limit answer pauses lookups for 10 minutes.
- **Radio station playlists** come from QuantumCast. With QuantumCast installed, the songs it
  identifies on each radio station show under Library > Radio as one playlist per station. Its
  Play button on a playlist opens that playlist here. Only songs with a YouTube video link play;
  the row counts the others.

Part of the [capullo-tech](https://github.com/capullo-tech) family (RadioCapullo, telecloud-radio).

## Status

Early (v0.2). Playback, the radio, lists, Snapcast, links and the likes backup work on a real
device. The radio constants are first guesses.

## Build

Requirements: JDK 17, Android SDK 36, and NDK 28.2 with CMake 3.22.1 for the agent's native code
(Gradle downloads both when the SDK licenses are accepted). Device: Android 6.0+ (minSdk 23).

Point Gradle at your SDK: open the project once in Android Studio (it writes `local.properties`),
or set `ANDROID_HOME`, or create `local.properties` with `sdk.dir=/path/to/Android/Sdk`.

The app's Last.fm key comes from `LASTFM_API_KEY` in the environment or `lastfm.apiKey` in
`local.properties` (both optional; without one, similar songs need a personal key in Settings).

```bash
./gradlew :app:assembleDebug
./gradlew :app:installDebug
./gradlew :app:testDebugUnitTest
./gradlew spotlessApply
```

The capullo libraries (`capullo-audio`, `build-conventions`, Snapcast binaries) come from
jitpack. You do not need to clone them. To build `capullo-audio` from source instead, clone it to
`../capullo-audio`; `settings.gradle.kts` then substitutes it automatically.

## Preview releases

Every push to `main` publishes a prerelease of its own. Its tag is the APK's version name, such as
`0.2.33`, and its Android version code is the last number, `33`: the run number of the Release
workflow, which is the only place these numbers come from. A cancelled or failed run leaves a
gap, which is harmless. The tag points at the exact commit that was built. Older releases stay.

Install with [Obtainium](https://github.com/ImranR98/Obtainium): add
`https://github.com/capullo-tech/capullo-tube` and enable **Include prereleases**. The default
version detection works, because the tag matches the version inside the APK. An entry that still
uses the old **Release title** setting: switch it back to the default and refresh. Do not uninstall.

Every release is signed with the same key, so each installs over the previous one. A rerun never
replaces a published APK: it must find the same commit and the same file, or it stops. An older
run cannot publish below a newer version.

A build made on your own machine is `0.2`, code `2`, and is older than every release. To build
one that installs over a release, pass both `-PcapulloVersionCode=<n>` and
`-PcapulloVersionName=0.2.<n>` and sign it with the release key. A build signed with another key
(a debug build) never installs over a release, whatever its number: Android refuses it, and
uninstalling to get around that loses the app's data.

## Listen on another device

1. Start a station on the phone. The app shows a **Broadcasting** URL.
2. Open that URL in a browser on the same Wi-Fi, or point any `snapclient` at the phone.

All listeners stay in sync. The browser player's Next button goes to the next song.

A phone with CapulloTube can join instead: scan the multiroom QR and tap **Open in CapulloTube**
on the page it opens. The app pauses its own song, plays the scanned station, and shows
**Listening to** its address with a **Leave** button and, once the station reports them, a
**Devices** button for the volume and latency of every device playing it, on the LAN or through
its public link. Playing a song here also leaves. Without CapulloTube the same button opens the
browser player; the page never offers another capullo app.

Off your Wi-Fi: open the multiroom QR while a song plays and pick **Cloudflare**. That creates a temporary public link; anyone with it can listen and control. It stays on until you tap **Turn off**, join another station or swipe the app away from recents (which also stops playback and the broadcast).

## Debug: cross-device join test

Debuggable builds take commands as `--es dbg <name>` on `MainActivity`; release builds ignore
them. This drives a join between two phones over adb without touching either screen. `A` is the
broadcaster's adb serial, `B` the listener's.

```bash
# A: start a station. Playing anything broadcasts; there is no separate broadcast command.
adb -s "$A" shell am start -a android.intent.action.VIEW -d 'https://youtu.be/dQw4w9WgXcQ' tech.capullo.tubecapullo
# A, optional: the multiroom QR's Cloudflare chip (off is its Turn off button)
adb -s "$A" shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg publiclink --es value on
# A: log the URLs the multiroom QR shows
adb -s "$A" shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg share
adb -s "$A" logcat -d -s SnapcastManager:I | grep ' share '
# share lan=http://192.168.1.20:41234/join/ public=https://x.trycloudflare.com/join/ broadcasting=true listening=-

# B: join one of them, as a scan of the QR would (the join intent-filter takes package-targeted VIEW)
adb -s "$B" shell am start -a android.intent.action.VIEW -d 'http://192.168.1.20:41234/join/' tech.capullo.tubecapullo
adb -s "$B" shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg share   # listening=192.168.1.20
adb -s "$B" logcat -d -s SnapcastManager:I | grep -E ' (join|share) '
# B: leave the station
adb -s "$B" shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg leave
```

`share` prints `lan=none` while not broadcasting, and `public=off|starting|error:<msg>` until the
tunnel is up.

## Debug: the OpenCode agent

Debuggable builds carry an [OpenCode](https://opencode.ai) agent in a private Alpine Linux 3.24
(musl) that runs inside the app through [PRoot](https://github.com/termux/proot): no root, no
other app. Besides its own Linux it can call three functions of this app (below).
*Settings › Developer › Agent debug* (or `--es dbg agent`) has four parts:

1. **Set up** (about 30 s on Wi-Fi): six steps, each skipped when its work is already there, so
   *Repair* only fills the gaps. Host check (warns below kernel 5.1, Bun's minimum; it runs on
   4.4 all the same), Alpine rootfs (the 4 MB mini root filesystem, SHA-256 pinned), guest boots,
   PRoot seccomp probe, `apk add bash libstdc++ ripgrep git curl` (30 MB), OpenCode 1.19.6 (78 MB,
   pinned), which must then print its version.
2. **Model and API key** (the sliders icon): an OpenCode model id, `provider/model`. The default,
   `opencode/big-pickle`, is one of OpenCode's free models and needs no key. Another provider needs
   its key: it is encrypted with an Android Keystore key and written to OpenCode's `auth.json` only
   for the length of a turn, never into the environment the agent's commands inherit.
3. The conversation: the agent's text, its tool calls (tap one for its output) and errors, as they
   arrive. Every message is one `opencode run -s <session>` turn in `/root/work`, so the agent
   remembers the earlier turns. ↻ starts a new session.
4. The message box. **Stop** ends the setup or the turn and kills the guest's processes.

### The app's tools

While a turn runs, the app serves MCP (Streamable HTTP, JSON-RPC answered as JSON) on a loopback
port, and the guest's `opencode.json` points OpenCode at it as the remote server `capullo` with a
one-time bearer token; the endpoint closes when the turn ends. Every request needs that token,
because any app on the phone can reach a loopback port. Three tools, each a call into the same
singletons the UI drives:

| Tool | What it does |
|---|---|
| `capullo_search` | YouTube search: `query`, optional `limit` (1–20). Returns ids, titles, uploaders, durations. |
| `capullo_play_radio` | Starts a song radio from `video_id` (id or URL) or `query` (first result). Reports what started, or that the app refused the start. |
| `capullo_now_playing` | The current song, playing/buffering/paused, the station, position and the next few songs. |

OpenCode asks permission for every MCP call and `opencode run` rejects every ask, so the config
allows `capullo_*`. The tools are listed in the guest's `AGENTS.md`. Code: `agent/mcp/`
(`McpProtocol`, `CapulloMcpServer`, `CapulloTools`).

On the SM-A730F (Android 9) a start also lands while the app is behind the launcher: the process
that hosts the agent has a foreground service, so Android lets it start the media service. On
Android 12+ a background start is refused; the tool then says so.

About 190 MB to download and about 365 MB on disk: Alpine itself is 8.5 MB of that, the apk
packages 30 MB and OpenCode 219 MB; on its first run OpenCode also installs about 110 MB of its own
packages and npm cache under `/root`.

A harness drives it over adb (the prompt is base64, so quotes survive the shell):

```bash
adb shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg agent_setup
adb exec-out run-as tech.capullo.tubecapullo cat files/agent-setup.json   # the steps; "done": true at the end
adb shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg agent --es value "$(printf 'list your files' | base64 -w0)"
adb exec-out run-as tech.capullo.tubecapullo cat files/agent-chat.json    # the turns; "running": false between two
adb logcat -s TubeAgent
adb shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg agent_new   # forget the session
adb shell am start -n tech.capullo.tubecapullo/.MainActivity --es dbg agent_wipe  # delete the environment
```

### How the guest is built (`agent/`, `app/src/main/cpp`, `third_party/`)

| Concern | What the app does | Why |
|---|---|---|
| Running PRoot at targetSdk ≥ 29 | `libproot.so` and `libprootloader.so` are executables built by CMake and packaged as shared libraries; `useLegacyPackaging` extracts them to `nativeLibraryDir` | Since Android 10 an app may only `execve()` from `nativeLibraryDir`. Guest binaries are never exec'd by the kernel: PRoot turns every guest `execve()` into an exec of its loader, which `mmap()`s the guest ELF. |
| Starting the guest | A JNI spawner (`libtubecapullo_agent.so`) forks and execs PRoot in its own session, with a clean signal mask and `SIGPIPE` | `ProcessBuilder` leaves ART's blocked signals in the child, which breaks shell pipelines, and can't kill the whole process tree afterwards. |
| Rootfs | Alpine's mini root filesystem, read by a small tar reader (`Tar.kt`) that recreates symlinks and copies hard links | Nothing in the archive escapes the destination. |
| OpenCode | The musl build of its single-file Bun binary | Alpine's libc is musl. It needs `libstdc++` (apk) and `rg` on `PATH`; without `rg` it downloads a glibc build that can't run there. |
| PRoot mode | A per-device probe chooses between the seccomp fast path and ptrace-only; the choice is kept per build fingerprint | Either mode can be broken on a kernel. On the SM-A730F seccomp won the benchmark, 1624 ms against 2638 ms; on an API 29 x86_64 emulator ptrace-only fails the probe. |
| Bash tool output | `assets/guest/tool-shell.sh` is the bash tool's shell: bash, then a one second pause before the process exits | A command that exits sooner can lose its output under PRoot: of 8 parallel `date`/`echo` calls, all 8 came back "(no output)" without the pause and all 8 came back with it. |

## How it works

```
ui/        Home, Search, Library, Settings, Player, Up next
station/   StationEngine  - radios as chained rounds of YouTube Mix, related videos and
                            Last.fm similar songs (Pairs.kt), Liked radio, playlists,
                            channels and Liked
           StationLoop    - advances the queue
player/    ExoPlayer → PCM → snapfifo   (PlaybackService = foreground media service)
snapcast/  SnapcastManager - runs snapserver on the phone
agent/     The OpenCode agent in a private Alpine Linux (PRoot): setup, model, the session. See "Debug: the OpenCode agent"
data/youtube/  NewPipeExtractor client: search, streams, related, Mix
data/lyrics/   LRCLIB client, the artist and title parser, description lyrics, Room cache
data/similar/  Last.fm client, seed name tries, Depth, YouTube resolver with a Room cache
```

## Contributing

When you report station behaviour, name the tracks: "after liking X it played Y, Z" is useful,
"it felt off" is not.

## License

GPL-3.0. See [`LICENSE`](LICENSE). Same licence as NewPipeExtractor, which this app uses.
The vendored native sources in `third_party/` keep their own: PRoot is GPL-2.0-or-later, talloc
LGPL-3.0-or-later and libandroid-shmem BSD-3-Clause.
