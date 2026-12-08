<h1 align="center">CleanXiaomiTV</h1>

<p align="center">My Xiaomi TV, minus the ads: a clean home screen, a richer screensaver and live channels.</p>

![The home screen: today's photo, the next prayer under the clock, the song playing under the glass buttons, and the dock](docs/screenshot-home.png)

<table>
  <tr>
    <td width="50%"><img src="docs/screenshot-grid.png" alt="All apps in smaller tiles, five to a row"></td>
    <td width="50%"><img src="docs/screenshot-move.png" alt="Move mode: hold OK on a tile and move it with the arrows"></td>
  </tr>
  <tr>
    <td align="center">All apps, five to a row</td>
    <td align="center">Hold OK to move an app with the remote</td>
  </tr>
</table>

![The screensaver: photo of the day, time and weather top left, the song playing bottom left](docs/screenshot-screensaver.jpg)

**Built and tested on** a Xiaomi MiTV-MOOR2 (venom), Google TV / Android 11, MediaTek, 1080p.

## What it does

- **Debloat**: [`debloat.txt`](debloat.txt) disables 36 packages: Xiaomi and Google telemetry, PatchWall and the ad rows, demo mode, duplicate cast services, preloaded apps and unused system leftovers. Nothing is uninstalled, and one command restores everything. [`debloat-ANSP0.txt`](debloat-ANSP0.txt) is a shorter list for the China ROM (ANSP0) variant, and [`debloat-user.txt`](debloat-user.txt) is the same list that keeps Mi Cast — swap either in for `debloat.txt` in the commands below when it matches your TV.
- **Ad-blocking DNS**: the installer points the TV's Private DNS at [AdGuard](https://adguard-dns.io), so ads and trackers are blocked in every app.
- **Home screen**: today's photo of the day behind everything, with liquid glass buttons, dock and menus over it; the weather next to the clock and the next prayer with a countdown under it; a dock of four apps and five smaller tiles per row below it, out of sight until you press Down. Hold OK on a tile to move it. English and Chinese throughout; the home screen is also translated into Arabic, Russian, Thai, German, Spanish, French and Catalan.
- **Now playing**: while Spotify or another music app plays, a slim glass pill under the top buttons with the cover, song, artist and previous / play-pause / next, tinted in the cover's colour. Hold OK on it to open the app.
- **Screensaver**: photos of the day with a slow zoom, the time, weather and today's prayer times top left, the song playing bottom left, and a thikr with its source bottom right, a new one every minute.
- **Your choice**: prayer times on Home, prayer times on the screensaver and athkar can each be switched On or Off from the Settings button, no rebuild needed.
- **Apps** in [`modules/`](modules/): **Weather** (7-day forecast, city search), **Prayer Times** (Morocco method, countdown to the next prayer) and **Channels** (35 live Moroccan and Arab channels from free streams the broadcasters publish). They show up on the home screen as cards.

## Install

There are no prebuilt APKs here — the steps below build everything from source (about 353 KB for the launcher, similar for each module).

On the TV: Settings → Device Preferences → About → press OK on **Build** seven times, then Developer options → **USB debugging** on.

**On macOS or Linux**, with JDK 17 and the Android SDK (`brew install openjdk@17 android-commandlinetools`, then `sdkmanager "platforms;android-34" "build-tools;34.0.0"`):

```bash
python3 -m venv tools/venv && tools/venv/bin/pip install -r tools/requirements.txt
export TV_HOST=192.168.1.50                     # your TV's IP; accept "Allow USB debugging?" on the TV

tools/disable.sh debloat.txt                     # debloat
INPUT_KEY_SERVICE=1 launcher/build-and-install.sh   # the launcher, made the default home

cd modules && ./gradlew assembleRelease && cd ..   # the apps
for m in weather prayer channels; do
  tools/venv/bin/python -I tools/b64push.py modules/$m/build/outputs/apk/release/$m-release.apk /data/local/tmp/$m.apk
  tools/venv/bin/python -I tools/tv.py "pm install -r /data/local/tmp/$m.apk; rm -f /data/local/tmp/$m.apk"
done

# the screensaver
tools/venv/bin/python -I tools/tv.py 'settings put secure screensaver_components com.majnioui.cleanxiaomitv/com.gathin.tvhome.ClockDream; settings put secure screensaver_enabled 1'
```

**On Windows**, the same steps with the PowerShell scripts (`restore.ps1` and `theme.ps1` undo and restyle the same way). The JDK must be a full one that ships `jlink` — a trimmed JBR fails the build; `build-and-install.ps1` finds Android Studio's JDK and the default SDK location on its own:

```powershell
python -m venv tools\venv
tools\venv\Scripts\python.exe -m pip install -r tools\requirements.txt
$env:TV_HOST = "192.168.1.50"                    # your TV's IP; accept "Allow USB debugging?" on the TV

powershell -ExecutionPolicy Bypass -File tools\disable.ps1 debloat.txt            # debloat
powershell -ExecutionPolicy Bypass -File launcher\build-and-install.ps1 -InputKeyService
                                                                                  # the launcher, made the default home

cd modules; .\gradlew assembleRelease; cd ..     # the apps
foreach ($m in "weather", "prayer", "channels") {
  tools\venv\Scripts\python.exe -I tools\b64push.py "modules\$m\build\outputs\apk\release\$m-release.apk" /data/local/tmp/$m.apk
  tools\venv\Scripts\python.exe -I tools\tv.py "pm install -r /data/local/tmp/$m.apk; rm -f /data/local/tmp/$m.apk"
}

# the screensaver
tools\venv\Scripts\python.exe -I tools\tv.py 'settings put secure screensaver_components com.majnioui.cleanxiaomitv/com.gathin.tvhome.ClockDream; settings put secure screensaver_enabled 1'
```

`INPUT_KEY_SERVICE=1` keeps the remote's Input button working once the stock home is gone, and on Xiaomi remotes the YouTube and Apps buttons too; Android switches it off on every reinstall, so pass it each time. `PRIVATE_DNS=off` skips the AdGuard DNS.

## Configure

Everything is in [`launcher/app/src/main/res/values/config.xml`](launcher/app/src/main/res/values/config.xml): the dock apps, hidden apps, the weather city (Casablanca by default), `columns`, `grid_columns`, and switches for each feature (`home_photo`, `dream_photos`, `dream_athkar`, `home_prayer`, `dream_prayer`, `now_playing`, `include_phone_apps`, `icon_tile_banners`, `icon_tile_fill`). The athkar and prayer-time switches can also be flipped on the TV: Settings pill, then the On/Off rows at the bottom; that choice wins over `config.xml` and a theme. Rebuild with `launcher/build-and-install.sh`, or push a theme from [`themes/`](themes/) without rebuilding.

## Maintain from a phone, without adb

The launcher can host a small maintenance page itself: Settings → theme → **Maintenance** → turn the
service on, and a QR code shows the address (`http://<tv-ip>:8355/`). Scanning it with a phone (or
opening the URL from any browser on the LAN) opens a page that installs APKs (the TV shows the
system confirmation dialog for the remote), lists, launches and uninstalls apps, edits the same
theme file the settings screen writes, uploads or deletes the wallpaper, and applies changes in
place — the home screen reloads without a restart, and every change is snapshotted into a
restorable change history (see the Maintenance category). LAN access requires no pairing token; the
service is off until switched on, and dies with the launcher process it lives in. What it
deliberately cannot do is the shell-only work — per-user uninstalling of system apps, `pm clear`,
restoring uninstalled system apps — which stays with adb and the debloat scripts.

See [`docs/tv-apps.md`](docs/tv-apps.md) for companion TV app links (e.g. TVBox).

## Undo

```bash
TV_HOST=192.168.1.50 tools/restore.sh debloat.txt com.google.android.apps.tv.launcherx
```

This re-enables every package in the list, gives Home back to the stock Google TV launcher and switches the AdGuard DNS off. Remove the launcher afterwards in Settings → Apps if you like.

## Network

No analytics and no accounts. The only requests the TV makes for these features go to:
[Open-Meteo](https://open-meteo.com) for the weather (only the city's coordinates), Bing's photo of the day
archive for the home screen and the screensaver, [Aladhan](https://aladhan.com) for prayer times, [iptv-org](https://github.com/iptv-org/iptv)'s
public lists and the broadcasters' own streams for Channels, and AdGuard as the DNS resolver. Each can be
switched off in `config.xml` (or by not installing that app).

## Credits

Built on [CleanYourTV](https://github.com/Gathin23/cleanyourtv) by [Gathin](https://github.com/Gathin23). MIT licensed, see [`LICENSE`](LICENSE). Font: Outfit (OFL). Icons: Material (Apache 2.0), Feather (MIT), Lucide (ISC).
