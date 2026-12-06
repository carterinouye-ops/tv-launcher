# Install Malino Glass

Malino Glass is available for Android TV and Fire TV. It requires Android 9 (API 28) or later and OpenGL ES 3.0. It was tested on a Hisense Fire TV. Check your TV's underlying Android version before installing.

## Install

Download the signed APK from the GitHub release assets.

With Android Platform Tools installed on your computer, enable developer options and ADB debugging on the TV. Use the TV's own address and accept its debugging prompt:

```sh
adb connect TV_ADDRESS:5555
adb install -r PATH_TO_APK
adb shell am start -n com.carter.glasslauncher/.ui.MainActivity
```

Some devices use wireless debugging with pairing and a different port; follow the address and pairing details shown on that device.

If installation reports `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, an older copy was signed with a different key. Uninstall it first, then install the release. Uninstalling clears the launcher's settings, app order, and watch history:

```sh
adb uninstall com.carter.glasslauncher
```

## Home button and optional features

On Android TV, choose Malino Glass as the Home app if the device offers that setting.

On Fire TV, open the device's Accessibility settings and enable **Malino Glass Home Redirect** if available. Fire OS restrictions vary; installing the APK alone does not guarantee Home-button replacement. The stock launcher stays installed.

For optional automatic repair if Fire OS clears the Home Redirect service, grant:

```sh
adb shell pm grant com.carter.glasslauncher android.permission.WRITE_SECURE_SETTINGS
```

This allows the launcher to re-enable its accessibility service. To stop using Home Redirect, revoke this permission before disabling the service in Accessibility settings:

```sh
adb shell pm revoke com.carter.glasslauncher android.permission.WRITE_SECURE_SETTINGS
```

Enable **Malino Glass Watch History** in notification access settings for Continue Watching. Supported apps must expose media metadata. HDMI discovery, labels, and switching depend on the TV.

## The entertainment browser needs your own TMDB key

Published APKs ship without a TMDB API key, because a key embedded in an
Android app can be read out of the APK by anyone who inspects it. Without one
the browser still opens and still shows Continue Watching from your own watch
history, but the featured title and the Popular picks rows stay empty.

To enable them, get a free API key from https://www.themoviedb.org/settings/api,
then build from source with it set in `local.properties`:

```properties
tmdb.api.key=YOUR_KEY_HERE
```

The README's build instructions cover the rest.

## Privacy and permissions

The launcher lists installed apps to populate the dock. Notification access reads media metadata for local watch history. Home Redirect uses accessibility events and window content to recognize Fire TV Home and TV input labels. The optional secure-settings permission restores its own accessibility service. Builds configured with a TMDB key send title queries to TMDB. Wi-Fi and location permissions support network information where permitted by the OS.

## Return to your previous launcher

Revoke the repair permission above if granted, then disable Malino Glass Home Redirect. On Android TV, select your previous Home app. You can remove Malino Glass through device settings or `adb uninstall com.carter.glasslauncher`.

## Report a problem

Open an issue at https://github.com/carterinouye-ops/tv-launcher/issues with your TV model, Android or Fire OS version, launcher version, steps to reproduce the problem, and whether Home Redirect or notification access was enabled. Remove personal information before attaching logs.
