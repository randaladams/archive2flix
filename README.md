# archive2flix

An Android app (built for a Samsung phone) that:

1. Searches archive.org for movies your Firestick app can play (MP4 / H.264, which Media3 ExoPlayer plays reliably)
2. Downloads the movie to the phone (downloads resume if interrupted)
3. Pulls the poster, fan art and full details from TMDB (or archive.org if TMDB has no match)
4. Writes a Kodi-style `.nfo`
5. Copies everything to your Raspberry Pi's SMB share when you're on home Wi-Fi

All the work happens on the phone, so the Pi only receives files.

## Install / update on your phone

**Download link (always the newest build):**
https://github.com/randaladams/archive2flix/releases/latest/download/archive2flix.apk

Open it on the phone and tap Install. The first time, Android asks you to allow installs from your browser:
*Settings → Apps → (your browser) → Install unknown apps → Allow*.
Updates install over the old version and keep your settings.

Every push to `main` builds a new APK with GitHub Actions and publishes it at that link (takes about 5 minutes).

## What lands on the NAS

```
<share>/<folder>/
  Night of the Living Dead (1968)/
    Night of the Living Dead (1968).mp4
    Night of the Living Dead (1968).nfo
    Night of the Living Dead (1968)-fanart.jpg
    Night of the Living Dead (1968)-poster.jpg
```

The movie is copied as `….mp4.part` and renamed when it's complete, so your Firestick app never sees a half-copied file.

## First-time setup in the app

**Settings tab**
- **NAS address:** the Pi's IP, e.g. `192.168.1.50`
- **Share name:** the `[name]` from the Pi's `smb.conf`, e.g. `media`
- **Folder inside the share:** e.g. `Movies` (created if it doesn't exist)
- **Username / password:** your Samba user (leave blank for a guest share)
- Tap **Test connection**. It writes and deletes a tiny test file to confirm access.
- **TMDB key** (optional, recommended): free from themoviedb.org → Settings → API. Either the "API Key" or the "API Read Access Token" works.

**Samsung battery tip:** Settings → Apps → archive2flix → Battery → **Unrestricted**, so long downloads aren't paused.

## How it behaves

- **Share from Chrome:** on any archive.org page, tap Share → archive2flix. A movie page opens that movie. A search page (or a collection page with a search) runs the same search the website ran, with its filters and sort order, limited to videos.
- **Paste link:** copy an archive.org link and tap **Paste link** on the Search tab, or paste it into the search box.
- Search results are sorted by **Most viewed** by default (also: Best match, Newest uploads). Going back from a movie returns you to the same spot in the list.
- **Open on archive.org ↗** opens the item's page (or your current search) in your phone's browser.
- When an item holds several different videos (parts or episodes), the movie page lists them separately, with each version's resolution, length, size, bitrate and file name.
- The Downloads tab and each movie page show how much free space the NAS has. Away from home, they show the last value seen.

- On a movie's page, **Preview** streams that file straight from archive.org so you can check it before downloading. It uses Media3 ExoPlayer, like your Firestick app, and shows the video/audio codecs and resolution. Turn the phone sideways for full screen. The title bar and controls hide after about 3 seconds of playback; tap the video to bring them back.

- Downloads use Wi-Fi only by default (you can change this in Settings).
- Copies wait for Wi-Fi, then check whether the Pi answers. If you're away from home, the app retries automatically (after 10 min, then 20, 40… up to every 5 hours). Tap **Copy now** in Downloads to try right away.
- The phone copy is deleted after a successful copy (can be turned off).
- Search covers **All videos** on archive.org by default. Chips narrow it to **Public domain / CC** or the **Feature Films** collection. Results are always limited to items with an MP4/H.264 file your Firestick app can play. Not everything on archive.org is public domain; check an item's license on its page if that matters to you.

## Building

- Android Gradle Plugin 9.5 · Gradle 9.9.3 · Kotlin 2.4.21 · JDK 25 · Compose BOM 2026.11.01
- `./gradlew assembleRelease`, or open the folder in Android Studio

The APK is signed with `app/archive2flix.jks` (password `archive2flix`), so every build installs as an update. It lives in this public repo, which is fine for a personal sideloaded app. To keep it private, move it to GitHub Actions secrets.
