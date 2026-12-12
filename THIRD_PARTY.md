# Third-party references

These projects informed behavior, product research, or compatible protocol implementation.

| Project | License | How it was used |
|---|---|---|
| [jsososo/QQMusicApi](https://github.com/jsososo/QQMusicApi) | GPL-3.0 | Research into public response shapes and feature vocabulary only |
| [luchfilip/Tides-WearOS](https://github.com/luchfilip/Tides-WearOS) | GPL-3.0 | Product-flow research for a watch music client only |
| [google/horologist](https://github.com/google/horologist) | Apache-2.0 | The Material 3 media layout, three-button interaction, and scalloped play-button shape were adapted for API 24 square watches; modified source retains its copyright header |
| [Calvin-LL/Reorderable](https://github.com/Calvin-LL/Reorderable) | Apache-2.0 | Earlier queue drag-and-drop dependency. The current touch handling and edge scrolling are implemented in the app; this library is no longer bundled. |
| [alexzhirkevich/KLyrics](https://github.com/alexzhirkevich/KLyrics) | MIT | Lyrics rendering and auto-centering behavior research only; no source code copied |
| [gabrielluizone/Svartifoss](https://github.com/gabrielluizone/Svartifoss) | GPL-3.0 | Immersive watch-player visual research only; no source code copied |
| [AdamNiederer/cassette](https://github.com/AdamNiederer/cassette) | AGPL-3.0 | Compact watch-player and lyrics-page visual research only; no source code copied |
| [m16a4666/HeyWear](https://github.com/m16a4666/HeyWear) | MIT | Square-watch layout and QR usability research only |
| [Yuanzer/WatchAgents](https://github.com/Yuanzer/WatchAgents) | PolyForm Noncommercial 1.0.0 | Research into rotary-event coverage, source-less vendor events and opt-in volume-key scrolling only; no source code copied or dependency introduced |
| [Ghz114514/yuque-wear](https://github.com/Ghz114514/yuque-wear) | MIT | Research into Xiaomi Watch 5 non-Wear-OS rotary haptics compatibility only; no source code copied or dependency introduced |
| [fovepig/QQmusic-API](https://github.com/fovepig/QQmusic-API) | Apache-2.0 | QQ Music request/module shapes informed the Kotlin client; no Node runtime code is bundled |
| [BeyondtheApex/ChillPatcher](https://github.com/BeyondtheApex/ChillPatcher) | No license declared | VIP endpoint behavior research only; no source code copied |
| [Hjdd14/Mconnect-Music_connect](https://github.com/Hjdd14/Mconnect-Music_connect) | MIT | VIP module/method compatibility research only; no source code copied |
| [L-1124/QQMusicApi](https://github.com/L-1124/QQMusicApi) | GPL-3.0 | QQ Music playlist writes, App QR-login protocol fields and response-shape research only; no source code copied or dependency introduced |
| [yakult-green-tea/qq-music-api](https://github.com/yakult-green-tea/qq-music-api/tree/6262cf0288a6e6934d5ca3f557cf4125090fc3b3) | MIT | Research into QQ Music App login and account identity, search pagination, favorite confirmation, recent plays, daily songs, credential lifetime and quality files. Community observations are not an official API contract; no source code copied or bundled |
| [SAWA-25/moro](https://github.com/SAWA-25/moro) | PolyForm Noncommercial 1.0.0 | Cross-checking current song-MID favorite behavior and the fixed legacy fallback endpoint only; no source code copied |
| [wangqr/QQMusicDES](https://github.com/wangqr/QQMusicDES) | MIT | The QQ DES-variant behavior and tables were adapted into Kotlin for QRC lyric decoding; copyright and license are retained in `third_party/wangqr-QQMusicDES-LICENSE.txt` |
| [lyswhut/lx-music-desktop](https://github.com/lyswhut/lx-music-desktop) | Apache-2.0 | QQ Music quality-tier and filename behavior research only; no source code copied |
| [power721/Harmony](https://github.com/power721/Harmony) | See upstream repository | Cross-checking QQ Music quality filename mappings only; no source code copied |
| [MiChongs/karpov-gateway](https://github.com/MiChongs/karpov-gateway) | MIT | Research into current QQ/WeChat QR state and QQ Music OAuth exchange behavior; no source code copied |

Runtime dependencies keep their original licenses. Gradle and npm lock files
are the authoritative dependency lists for a particular release.
