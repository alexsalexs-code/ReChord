<div align="center">
  <img src="app/src/main/res/drawable/ic_logo.xml" alt="RedRex" width="220" />
  <h1>RedRex</h1>
  <p>by <a href="https://github.com/alexsalexs-code">Alexs (@alexsalexs-code)</a></p>
  <p>
    <a href="https://github.com/alexsalexs-code/ReChord/releases"><img src="https://img.shields.io/github/v/release/alexsalexs-code/ReChord?style=flat-square&color=8B5CF6" alt="Latest Release" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F43F5E?style=flat-square" alt="License GPL-3.0" /></a>
    <img src="https://img.shields.io/badge/Android-8.0%2B%20(Phone%20%7C%20TV)-1F2937?style=flat-square" alt="Android 8.0+ Phone and TV" />
    <a href="https://github.com/alexsalexs-code/ReChord/actions/workflows/preview-apk.yml"><img src="https://img.shields.io/badge/Preview-APK-374151?style=flat-square" alt="Preview APK" /></a>
  </p>
  <p><a href="#highlights">Highlights</a> · <a href="#download">Download</a> · <a href="#credits">Credits</a> · <a href="#contributors">Contributors</a> · <a href="#license">License</a> · <a href="#build-from-source">Build</a> · <a href="#support">Support</a></p>
</div>

> [!IMPORTANT]
> **RedRex** is maintained by [Alexs (`@alexsalexs-code`)](https://github.com/alexsalexs-code). It is based on the open-source projects credited below; their credits and the GPL-3.0 license are preserved in [Credits](#credits) and [NOTICE](NOTICE).

## Screenshots

<table width="100%">
  <tr><th align="center" width="25%">Default</th><th align="center" width="25%">Vinyl</th><th align="center" width="25%">Poster</th><th align="center" width="25%">Tape deck</th></tr>
  <tr>
    <td align="center"><img src="docs/screenshots/now-playing-default.jpg" alt="Now Playing Default skin" width="195" /></td>
    <td align="center"><img src="docs/screenshots/now-playing-vinyl.jpg" alt="Now Playing Vinyl skin" width="195" /></td>
    <td align="center"><img src="docs/screenshots/now-playing-poster.jpg" alt="Now Playing Poster skin" width="195" /></td>
    <td align="center"><img src="docs/screenshots/now-playing-tapedeck.jpg" alt="Now Playing Tape deck skin" width="195" /></td>
  </tr>
</table>

<sub>Vinyl (black) and Poster skin concepts inspired by <a href="https://github.com/realidkroo/Mochy-Music">Mochy Music</a> (<a href="https://github.com/realidkroo">@realidkroo</a>); Tape deck skin contributed by <a href="https://github.com/jomzxc">@jomzxc</a>.</sub>

<details><summary>More screenshots — Landscape, Android TV, Home, Vinyl Studio &amp; Audio Pipeline</summary>

<table width="100%">
  <tr><th align="center" width="25%">Landscape Default</th><th align="center" width="25%">Landscape Vinyl</th><th align="center" width="25%">Landscape Poster</th><th align="center" width="25%">Landscape Tape deck</th></tr>
  <tr><td align="center"><img src="docs/screenshots/landscape-default.jpg" alt="Now Playing Default Landscape" width="210" /></td><td align="center"><img src="docs/screenshots/landscape-vinyl.jpg" alt="Now Playing Vinyl Landscape" width="210" /></td><td align="center"><img src="docs/screenshots/landscape-poster.jpg" alt="Now Playing Poster Landscape" width="210" /></td><td align="center"><img src="docs/screenshots/landscape-tapedeck.jpg" alt="Now Playing Tape deck Landscape" width="210" /></td></tr>
</table>
<table width="100%">
  <tr><th align="center" width="33%">Android TV — Vinyl</th><th align="center" width="33%">Android TV — Poster</th><th align="center" width="33%">Android TV — Tape deck</th></tr>
  <tr><td align="center"><img src="docs/screenshots/tv-vinyl.jpg" alt="Android TV Vinyl skin" width="260" /></td><td align="center"><img src="docs/screenshots/tv-poster.jpg" alt="Android TV Poster skin with Interactive Lyrics" width="260" /></td><td align="center"><img src="docs/screenshots/tv-tapedeck.jpg" alt="Android TV Tape deck skin" width="260" /></td></tr>
  <tr><th align="center">Home</th><th align="center">Queue (Familiar / Discovery)</th><th align="center">Vinyl Studio</th></tr>
  <tr><td align="center"><img src="docs/screenshots/home.jpg" alt="RedRex Home screen" width="220" /></td><td align="center"><img src="docs/screenshots/queue-autoplay.jpg" alt="Queue with Familiar and Discovery Autoplay" width="220" /></td><td align="center"><img src="docs/screenshots/vinyl-studio.jpg" alt="Vinyl Studio 16 finishes" width="220" /></td></tr>
  <tr><th align="center">Fidelity Score</th><th align="center">USB DAC Pipeline</th><th align="center">Local Music</th></tr>
  <tr><td align="center"><img src="docs/screenshots/audio-pipeline-fidelity.jpg" alt="Audio Pipeline Fidelity Score" width="220" /></td><td align="center"><img src="docs/screenshots/audio-pipeline-dac.jpg" alt="Audio Pipeline USB DAC Output" width="220" /></td><td align="center"><img src="docs/screenshots/local-music.jpg" alt="Local Music Hi-Res library" width="220" /></td></tr>
</table>

<sub>Audio Fidelity UI &amp; score inspired by <a href="https://github.com/OreoMuncher45/Auris">Auris</a> by <a href="https://github.com/OreoMuncher45">@OreoMuncher45</a>.</sub>
</details>

## Highlights

RedRex includes:

- **Bit-Perfect & USB DAC Audio** — Direct USB (own USB driver with vendored libusb) with PCM up to 32-bit/384 kHz, Native DSD & DoP passthrough, LG Quad DAC / DAP hi-res Direct PCM, gapless rate switching, quick-access 12-band EQ, ReplayGain, and live Fidelity Score.
- **Now Playing Skins (Phone & TV)** — **Default**, **Vinyl** (16 finishes + tonearm), **Poster** (interactive multi-line lyrics + motion artwork + rim visualizer), **Tape deck** (reel-to-reel deck with 5 metallic finishes), and **Speaker**, plus audio-first music videos.
- **Local Hi-Res, Jellyfin & Downloads** — Multi-folder indexing (internal/SD/USB), **Jellyfin** personal server streaming, AIFF/MKA/ALAC/FLAC/DSD support, `.cue` splitting, multi-value genre splitting, `.m3u8`/`.pls` playlists, safe atomic tag editing, and custom download templates.
- **Lyrics & Discovery** — Distinct Lyrics Styles, Auto-translate, Auto-romanize, Swap translated lyrics, unlocked share cards & videos, global & per-song offset, Auto-Sync, and Familiar / Discovery Autoplay.
- **Smooth Everywhere** — Adaptive phone, tablet, **Android TV**, DAP, and car layouts with 22 liquid glass/chrome app icons and fast cold startup.
- **Free & Open** — No ads, no paywalls, and local cross-fork backups.

## Download

Get signed APKs from [Releases](https://github.com/alexsalexs-code/ReChord/releases) or testing builds from [Phone Preview](https://github.com/alexsalexs-code/ReChord/actions/workflows/preview-apk.yml) / [TV Preview](https://github.com/alexsalexs-code/ReChord/actions/workflows/tv.yml).

| Build | Package | Notes |
| --- | --- | --- |
| **Phone Release** (`prodRelease`) | `com.music.rechord` | Signed production builds for phones, tablets, DAPs & cars |
| **Phone Preview** (`devRelease`) | `com.rechord.preview` | Testing builds; installs side-by-side with Release |
| **Android TV Release** (`prodRelease`) | `com.music.rechord.tv` | Signed universal APK (`RedRexTV-*.apk`) for 32/64-bit TVs |
| **Android TV Preview** (`devRelease`) | `com.rechord.preview.tv` | TV testing builds; installs side-by-side with TV Release |

**Which APK should I download? (Android 8.0+ required)**
- **Modern Android phones & tablets:** `RedRex-vX.Y.Z_arm64-v8a.apk`
- **Older 32-bit Android phones:** `RedRex-vX.Y.Z_armeabi-v7a.apk`
- **Not sure which CPU you have:** `RedRex-vX.Y.Z.apk` (Universal)
- **Android TV / Google TV:** `RedRexTV-vX.Y.Z.apk`

Every APK is built from this repository, where complete **Corresponding Source** is freely available under **GNU GPL-3.0**.

## Build from Source

Requires Android Studio, Android SDK, NDK 27, and JDK 17 ([CONTRIBUTING.md](CONTRIBUTING.md) · [RECHORD-STANDARDS.md](docs/RECHORD-STANDARDS.md)).

```bash
./gradlew :app:assembleDevDebug      # Phone preview debug build
./gradlew :app:assembleProdRelease   # Signed phone release build (needs keystore.properties)
./gradlew :tv:assembleProdRelease    # Signed Android TV universal release build
```

## Credits

- **[BitChord](https://github.com/kushagrasinghx/BitChord)** by **[Kushagra Singh (`@kushagrasinghx`)](https://github.com/kushagrasinghx)** and [contributors](MAINTAINERS.md) *(GPL-3.0)* — **Code foundation** (core architecture, playback, lyrics, AutoMix, Listen Together, Android TV base, and upstream releases).
- **[Mochy Music](https://github.com/realidkroo/Mochy-Music)** by **[@realidkroo](https://github.com/realidkroo)** *(GPL-3.0)* — **Original design inspiration** for the **Vinyl (black)** and **Poster** skin concepts. Full credit is kept intact.
- **[Auris](https://github.com/OreoMuncher45/Auris)** by **[@OreoMuncher45](https://github.com/OreoMuncher45)** *(GPL-3.0)* — **Behavioral inspiration & adapted components** for the **Audio Fidelity UI & score**, **skeleton loading**, and **startup optimization**.
- **[ReChord](https://github.com/dabestakoh/ReChord)** by **[@dabestakoh](https://github.com/dabestakoh)** and contributors *(GPL-3.0)* — Upstream project RedRex is based on; credits preserved.
- **[libusb](https://github.com/libusb/libusb)** *(LGPL-2.1-or-later)* — Userspace USB access for the own Direct USB DAC driver, vendored and dynamically linked; full license notices in [NOTICE](NOTICE).
- **Community Contributors** — **[@jomzxc](https://github.com/jomzxc)** (**Tape deck** skin, Speaker optimization & Wear OS packaging), **[@OwPor](https://github.com/OwPor)** (safe atomic tag writes, playlist recovery & Default layout polish), and **[@MaeSantos](https://github.com/MaeSantos)** (Global Lyrics Offset).
- **Third-Party Components** — Full third-party copyrights and licenses live in **[NOTICE](NOTICE)**.

## Contributors

<a href="https://github.com/alexsalexs-code/ReChord/graphs/contributors"><img src="https://raw.githubusercontent.com/alexsalexs-code/ReChord/contributors/contributors.svg" alt="RedRex Contributors" /></a>

<sub>RedRex contributors (auto-updated). Full list including upstream BitChord contributors: <a href="MAINTAINERS.md">MAINTAINERS.md</a>.</sub>

## License

Licensed as a whole under **GNU General Public License v3.0 (GPL-3.0)** — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

- **Derivative Work:** RedRex is a modified derivative of ReChord (© [@dabestakoh](https://github.com/dabestakoh) & contributors) and BitChord (© Kushagra Singh & contributors); RedRex changes © 2026 [Alexs (@alexsalexs-code)](https://github.com/alexsalexs-code) & contributors.
- **Copyleft:** Free to use, study, share, and modify under GPL-3.0 while preserving credits, marking changes, and sharing Corresponding Source under GPL-3.0.
- **No Warranty:** Provided **"as is"**, without warranty of any kind.
- **Independence & Trademarks:** RedRex is an independent, unofficial client and is not affiliated with, endorsed by, or sponsored by YouTube, Google, Spotify, Apple, Qobuz, TIDAL, or any other music service. All service and product names (including Qobuz and TIDAL) are trademarks of their respective owners and are used solely to identify supported or referenced services. RedRex hosts no copyrighted media; users are responsible for local laws and each service's terms.

## Support

RedRex is free and open-source. If you enjoy it, you can support its maintainer, [Alexs (@alexsalexs-code)](https://github.com/alexsalexs-code):

<!-- TODO(Alexs): replace this placeholder with the real Buy Me a Coffee URL. -->
**Donar para un café** — donation link coming soon.

Please also consider starring or supporting the upstream projects credited above.
