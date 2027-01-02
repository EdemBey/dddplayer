# Architecture

## Layers

```
PlayerActivity ──(Intent, PiP, result)─────┐
                                            ▼
PlayerFragment ◄──LiveData── PlayerViewModel ──► PlayerManager ──► ExoPlayer
 │  PlayerUiController (views)    │  AnaglyphDelegate     │  OkHttp, DataSource chain,
 │  PlayerInputHandler (remote)   │  SettingsRepository   │  NetworkBufferLoadControl, M3U probe
 │  PlayerTouchHandler (gestures) │  (prefs + Room)       │
 │  PlayerTimerController         │                       │
 ▼                                ▼                       ▼
SurfaceView (2D/HDR)  or  StereoGLSurfaceView ─► StereoRenderer (GLSL)
```

- **`PlayerActivity`** is the only entry point for video. It checks file permissions,
  parses the Intent (`IntentUtils`) and handles PiP (the play/pause action via `RemoteAction` and a
  `BroadcastReceiver`, auto-PiP by setting). The launcher entry point is
  `FileBrowserActivity`; `PlayerActivity` has its own `taskAffinity`: otherwise Android TV treats the PiP window and the app
  icon as one task and opens the start screen inside the player's task. Old shortcuts to `PlayerActivity`
  (MAIN/LAUNCHER) are still redirected to the start screen. In PiP the system moves the player
  to a separate task, so it is remembered in `PlayerActivity.pipActivity`: a new video closes the old PiP window
  (`closeFromPictureInPicture`), and opening the app from outside (launcher, Recents, `PipReturnCallbacks`)
  expands it by launching the same activity again (a start screen opened by the icon is closed immediately
  and never shown) (`restorePictureInPicture`, SystemUI treats this as a
  return from PiP). `finish()` (`prepareFinish`) builds the result for the calling app (`return_result`). Key presses are passed to
  `PlayerFragment.handleKeyEvent` via `dispatchKeyEvent`.
- **`PlayerFragment`** is the player screen. It creates the GL surface (ES 2/3 choice), subscribes to LiveData
  (`observeViewModel`), shows menus, dialogs (resume, playlist, groups,
  quality, zoom) and AFR. It also handles Back with an exit confirmation.
- **`PlayerUiController`** holds `findViewById` and the operations on views: panels, clock, badges,
  surface switching, stereo/VR layout.
- **`PlayerInputHandler`** is the remote control logic: OSD settings, OK/Up on settings, seeking
  with the seek bar, live mode (OK — playlist, Left/Right — channels, Up — info panel).
- **`PlayerViewModel`** holds the player and playlist state. It is responsible for loading media, groups, zapping,
  resume, error recovery, settings of the current video (stereo, tracks, scale, aspect
  ratio), menus and FPS/info badges. 3D/VR parameters are moved to `AnaglyphDelegate`.
- **`SettingsViewModel`** is the state of the OSD settings panel (visibility, current item).
- **`PlayerManager`** owns ExoPlayer. It creates and recreates the player, builds sources,
  applies headers, runs the M3U probe and provides track metadata.
- **`MusicCoverView`** shows the cover, title and artist of a file without video. `PlayerViewModel.musicTrack` takes them from the
  file's tags (`MusicTrack`), otherwise from the playlist; without a cover there is a default one.
- **`PlaybackService`** (phones only) shows the media notification of the player's `MediaSession` (seek bar, previous/next, ±15 s,
  lock screen) and holds the foreground state for background playback. The player stays in `PlayerManager`: the service is
  attached when the player is created and on every return to the screen, and stopped when the player is released.
  With `background_play` on (the setting, the headphones button or the side menu), `PlayerFragment.onStop` does not pause if the user left the app (not when our own screen, e.g.
  settings, covers the player). Closing the PiP window pauses. A tap on the notification goes through `PlayerActivity.openPlayerIntent`.
- **`GlobalSettingsActivity` / `GlobalSettingsViewModel`** are the global settings screen, plus checking
  and installing updates (`UpdateManager`, GitHub Releases).
- **`FileBrowserActivity`** is the start screen (opened on launch from the launcher) and the built-in file browser.
  Main screen: "Continue watching" (history by source: a folder or a playlist, `HistoryEntry`;
  an episode in the same folder replaces the entry instead of adding a new one; the first 3 are shown, the rest are under "All history"),
  playlists by link (`SavedPlaylist`, add/edit/delete, the former `startup_playlist_uri` is migrated here),
  storages, opening a network video by link, SMB network folders and DLNA media servers. The player receives the source via the internal `IntentUtils.EXTRA_HISTORY_*` keys and updates the history
  on video change and on save (`PlayerViewModel.updateWatchHistory`); videos opened by other apps do not get into the
  history. File browser: internal storage, SD, USB (roots — `StorageRoots`,
  filter and natural sort — `FileBrowserLogic`). A long press on a local file deletes it after a confirmation (not a disc folder or a network file). The videos of a folder (or its music, if a song is opened) are passed to the player as a playlist via
  `video_list` (Uri in extras: `file://` in data is forbidden by the system) with `FLAG_ACTIVITY_CLEAR_TOP | SINGLE_TOP`
  so that a second player is not opened. The `file://` path gives the player seeking (unlike the `content://` of
  some file managers) and subtitle search next to the video. On Android 11+ subtitles (not media files) are visible
  only with "all files access" (`MANAGE_EXTERNAL_STORAGE`); the browser offers it as a separate item.
- **Downloads** (`logic/DownloadLogic`, `player/VideoDownloader`, `player/DownloadService`): "Downloads → Download this video" in the player menu saves the
  playing video, quality and audio track to `Download/DDD Player`. The requests look like those of the player: the same client, headers and
  User-Agent, one connection, pieces in order, not faster than 100x of the playback speed (`Pace`; each break slows it down to
  30x, 10x, 4x and 2x). After a break it goes on from the same byte or segment. HLS with a separate audio track becomes a folder with a local playlist; one fMP4 track becomes a file with an index (`sidx`) for instant seeks.
  Not offered for live streams, DASH, SmoothStreaming and discs. The queue lives in memory; the progress (`DownloadService.statusText`, once a second) is in the corner of the player, in "Downloads" of its menu and in the rows of the start screen (`ui/DownloadActions`).
- **Playing on another device** (`logic/CastLogic`, `player/CastService`, `CastClient`, `CastSender`, `MiniHttpServer`,
  `ui/CastControlActivity`). The receiver (`cast_receiver`) answers a UDP broadcast on port 38383 and the HTTP requests `/ddd/state`, `/ddd/play`,
  `/ddd/control` (the header `X-DDD-Cast` and an IP address in `Host` are required, so a web page cannot send them). The playlist goes as JSON with headers, subtitles, qualities, the position, audio and 3D mode.
  - Completely: the other device opens the links itself. Not possible for files, SMB and servers of the phone itself (`127.0.0.1`, its own address).
  - Through the phone: the links lead to the proxy of the phone, `http://<phone>:<port>/<secret token>/<item>/https/<host>/<path>`. It adds the headers
    itself and rewrites the links in HLS, DASH and JSON. It stops when the other device has not been playing it for 5 minutes.
  - Android 10+ lets a closed player open only with "Display over other apps"; without it the receiver answers 409 and the phone shows a hint.
- **DLNA** (`logic/DlnaLogic`, `player/DlnaClient`) uses no third-party libraries: SSDP media server discovery (M-SEARCH
  to 239.255.255.250:1900 with `MulticastLock`, through every IPv4 interface, for `MediaServer:1`, `ContentDirectory:1`
  and `upnp:rootdevice`; the device description is read with a 4 s timeout), the device description (ContentDirectory service), the `Browse` request
  page by page and DIDL-Lite parsing (folders, videos by `protocolInfo` video/*, subtitles text/srt and so on). The videos of a server
  folder are opened as a playlist of HTTP links (seeking via Range), the server's subtitles are passed in
  `video_list.subtitles`. In the history the source is the server description address plus the folder id (`HomeLogic.dlnaSource`): on
  resume the folder is read again, and the video is looked up by link, then by title (the server address may have changed).
- **SMB** (`logic/SmbLogic`, `player/SmbConnections`, `player/SmbDataSource`, the smbj library) — network folders
  of the start screen (`smb_servers`: address `smb://host/share[/folder]`, user, password, domain; empty — guest).
  smbj cannot list the server's shares, so the share is given in the address. The player receives `smb://...`
  links: `SmbRoutingDataSource` under `PrefetchingDataSource` passes them to `SmbDataSource` (reading from any position
  of the file, seeking), everything else goes to `DefaultDataSource`. `SmbConnections` finds the credentials by server and share
  among the saved folders; sessions and resources are reused. Subtitles next to the video (`SmbLogic.subtitlesFor`)
  are passed in `video_list.subtitles`. In the history the source is the folder link without credentials.
- **Torrents** (`logic/TorrentLogic`, `player/TorrentEngine`, `player/TorrentDataSource`, the libtorrent4j library) — the built-in
  client. A single `magnet:` link or `.torrent` file (by path, name or MIME `application/x-bittorrent`) is expanded by
  `PlayerManager.expandTorrent` into a playlist of the torrent's video files (natural order) with `torrent://<infohash>/<file index>/<name>`
  links; the name at the end lets the player detect the format by extension. `SmbRoutingDataSource` passes `torrent://` to
  `TorrentDataSource`. Streaming works like TorrServer: only a window ahead of the read position
  (the network buffer size from the settings, 64 MB in "Auto") plus the first and last 8 MB of the opened file
  (container header and index) are downloaded, all other pieces have priority 0. Inside the window the piece being read is top priority,
  then the nearest 1/16 of the window, 1/8 and so on, the edges of the file in between; no deadlines, they would make these pieces equal. While a seek waits for a piece in the middle of the file, the edges are not wanted: they would take a part of the speed. A read waits for its data without
  a timeout, but not for the whole piece: 16 KB blocks already written to disk (`BlockFinishedAlert`) are served before
  the piece is complete and hash-checked, like TorrServer's responsive reader. The piece being read is loaded from the block being read, not from its beginning
  (the "start block" of our libtorrent build, set with `setPieceDeadline` and all its flags). The blocks before it come after the whole window, or never if the reader moves on to the next piece: a piece without its first blocks
  stays unfinished, so what matters is `hasRest` (everything from the start block on is here), not `havePiece`. `havePiece` waits for the network thread of libtorrent (up to 0.1 s on a TV box), so it is asked only in case an alert was lost, never under the lock of the alerts. Until then the window is
  smaller: 16 MB or 6 s of the current speed. A seek also cancels the requests for the pieces that are not wanted any more: the peers would send them first. While the player waits, every 0.1 s it asks libtorrent to hurry (`HURRY`): a late block is asked from one more peer if that one would have sent it by now, nothing is cancelled. If the block is late by 0.5 s while others arrive, it is stuck at slow peers:
  `retryPiece` cancels the requests of its piece and the next ones, and the peers that answer take it. A closed stream keeps its window for 3 s or until
  the next one sets its own: otherwise every seek tells the peers that nothing is needed, and the speed grows from zero again. Reads go through a 256 KB chunk (the MKV extractor reads the index
  a few bytes at a time). Session settings follow Stremio's libtorrent server: `whole_pieces_threshold = 1` (a piece is split among peers),
  `initial_picker_threshold = 0` (otherwise the first 4 pieces are random, whatever the priorities),
  60 connections per torrent by default (`torrent_max_peers`; with hundreds slow peers hold the blocks the player waits for, and libtorrent itself chokes),
  all trackers are asked at once (the torrent's own and the public ones; a private torrent keeps only its own), TCP first, uTP (slow to gain speed) only after 3 s without the data or the metadata,
  fast connects (`connection_speed`, `torrent_connect_boost`, short timeouts). Each peer keeps 1 s of requests (`request_queue_time`; more would slow seeks down); when the torrent is slower than the film and does not speed up, `TorrentQueueTuner` tries 3 s for up to 16 s and keeps it if the speed grows by half: peers that answer later than 1 s otherwise get stuck near zero. The ngosang tracker list arrives asynchronously and is
  added to the torrent that is already open. A torrent is added paused and resumed by us once its pieces are chosen: libtorrent's queue does it up to
  a second later, and before that the trackers would get `paused` instead of `started`.
  Start: `PlayerViewModel.applyTorrentPreload` holds the pause until `TorrentLogic.preloadBytes` is downloaded ahead of the playhead:
  with bitrate B = size / duration and speed S (smoothed, 80 %), it is R × (1 − S/B) for the remaining R bytes plus 10 s of video
  (at 2x playback B doubles). A connection faster than the video does not wait at all: the player's own buffer is enough.
  Ready bytes count whole pieces and the downloaded 16 KB blocks of an unfinished piece, from the playhead (estimated by the time) but not before the place where the stream was opened: what is before it may never be loaded. The spinner shows the percent of that target. The `torrent_start_wait` setting can limit the wait (10 s to 5 min) or turn it off. Extra trackers (TorrServer's list plus ngosang/trackerslist) are added to every torrent, the client presents itself as qBittorrent
  and keeps connections to seeds while nothing is wanted (`close_redundant_connections = false`). Each player has its own torrent, players do not evict each other. The pieces are kept in the cache
  (`cacheDir/torrents`, a separate folder per torrent instance) and deleted when the player that opened them closes or opens another torrent, when playback moves to another file of the torrent
  (libtorrent cannot delete one file, so the torrent is re-added from the known metadata into a new empty folder, without rechecking, and the peers are reconnected) and on the next app start.
  libtorrent cannot forget downloaded pieces either, so when less than 64 MB is left on the disk the torrent is re-added the same way (`needsNewFiles`, `checkDisk`): the read fails,
  ExoPlayer opens the file again at the same place and plays its buffer meanwhile, and what has been watched is gone. The window is cut to the free space before that (`lastFittingPiece`), and the start
  pause does not wait for more than fits. If even this does not help (less than 64 MB was downloaded), `TorrentDiskFullException` goes to the error screen with a hint. A link from the history
  (`torrent://...`) after a restart finds the metadata by the hash via DHT only. While a torrent video plays, `PlayerViewModel` asks
  `TorrentEngine.stats` once a second (speed, downloaded / file size, peers); the line is shown in the info panel and under the buffering indicator.
  Every opened torrent goes to the "All torrents" screen (one item on the start screen, up to 100 torrents; the torrent being watched is also in "Continue watching" and resumes from the same episode; `torrent_history`, the original magnet or `.torrent` link, a magnet by the hash for a local file).
- **`VrConfigActivity`** accepts Cardboard links (QR codes of lens profiles) and saves the distortion parameters.
- **`CrashHandler` / `CrashActivity`** catch unhandled exceptions and show the log. A device report
  (`DeviceInfoCollector`) is appended to the log; it is collected in the `:crash` process, not in the crashed one.
- **`DeviceInfoActivity`** (Settings → App → Device diagnostics) is a report for analyzing complaints:
  model and Android, display and HDR modes (`Display`), audio outputs with EDID formats (`AudioDeviceInfo`) and
  passthrough according to Media3 (`AudioCapabilities`), video and audio decoders (`MediaCodecList`: HW/SW, size,
  10-bit/HDR10/HDR10+, Dolby Vision profiles) plus the built-in dav1d and FFmpeg. The data is collected by
  `DeviceInfoCollector` (each section separately, an error in one does not break the others), profile labels come from
  `DeviceInfoLogic`. The screen is the same as for the error log: `LogReportView` (layout `dialog_error_log`) — upload
  to termbin.com with a link and a QR code, copying the whole text by a long press on the log. The last upload
  is cached (`LogUploadCache`, the `log_upload_cache` preferences file): with the same SHA-256 of the text the link and QR
  are shown immediately. termbin keeps pastes for a month, the cache trusts a link for 15 days.

## Data model

- `model/MediaItem` is a playlist item. Fields: `uri`, `title`, `filename`, `posterUri`, `headers`, `subtitles`,
  `startPositionMs`, `group`, `uuid` (also the Media3 `mediaId`) and `absoluteIndex` (index in the full playlist).
- `data/VideoSettings` (Room, table `video_settings`, key — URI) stores the stereo mode, anaglyph,
  swap, depth, the last position and duration, and the IDs of the audio and subtitle tracks.
- Global settings live in `SettingsRepository` (SharedPreferences), see [settings.md](settings.md).

## Player lifecycle

1. `PlayerFragment.onViewCreated` creates `PlayerUiController` and the GL surface, and then, when the player
   is created, attaches the surface (`attachSurfaceToPlayer`).
2. `PlayerViewModel.loadMedia` → `PlayerManager.loadPlaylist`. If there is no ExoPlayer yet, `initializePlayer()`
   is called, otherwise the sources are replaced.
3. `onMediaItemTransition` → `handleMediaItemTransition`: the stereo mode is reset, `VideoSettings` are loaded
   by URI (or the global defaults), resume fires for the first item of a new playlist,
   and for M3U the last channel is remembered.
4. If "hard" settings changed on return from settings (decoders, tunneling, DV→HEVC,
   downmix, buffer), `checkSettingsAndRestart()` recreates the player keeping the position.
   Other settings are applied via `applyLiveSettings()`.
5. While running, the player saves the current video settings (`saveCurrentSettings`) when leaving the screen and in `finish()`.

## Threads and coroutines

- ExoPlayer and LiveData are updated on the main thread. The network and file reading of the M3U probe run on
  `Dispatchers.IO` (`expandM3u`), after which the result returns to `viewModelScope`.
- `ParsingDataSource` parses MKV/MP4 metadata in its own coroutine, the data arrives through a pipe.
- `StereoRenderer` runs on the `GLSurfaceView` GL thread (`RENDERMODE_WHEN_DIRTY`, frames by
  `onFrameAvailable`).

## Resources

- Layouts are in `res/layout`: `player_fragment.xml`, `playback_controls.xml`, `layout_top_info_panel.xml`,
  `layout_top_settings_panel.xml`, `activity_global_settings.xml` and `dialog_*.xml`.
- Strings exist in 5 locales: `values` (en), `values-ru`, `values-uk`, `values-be`, `values-zh-rCN`.
  The `MissingTranslation` lint is off, so keep track of translation completeness yourself.
- `xml/network_security_config.xml` allows cleartext and user certificates.
