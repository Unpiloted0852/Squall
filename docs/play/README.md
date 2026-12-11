# Publishing the paid Squall Radar on Google Play

The `play` build flavor is the Google Play version. It differs from the free GitHub build in these ways:

- **Application ID:** `io.github.unpiloted0852.squall.play`, so it installs beside the GitHub build.
- **Updates:** no built-in updater. Google Play handles updates.
- **Android Auto:** it needs no setup or built-in adb client, because Android Auto trusts apps installed from Play.
- **Donate button:** none, because Play's payments policy doesn't allow pointing users to another way of paying.
- **Widget place search:** it uses the phone's own geocoder, because Open-Meteo's free API is for non-commercial use only.

The `github` and `fdroid` builds are unchanged.

Build the bundle with `./release-play.sh`, then upload `app/build/Squall-play-vX.Y.Z.aab` in Play Console.

## Steps only the account owner can do

1. **Developer account:** create a personal developer account in Play Console, pay the registration fee, verify your identity and accept the Developer Distribution Agreement.
2. **Payments profile:** set up the payments profile in Play Console, which is required for paid apps. A US-based seller submits IRS Form W-9 there.
3. **Local rules:** if you live in Germany, the developer page also needs an Impressum under §5 DDG, whatever your citizenship.
4. **App setup:** create the app as a paid app and turn on Play App Signing. Then fill in the store listing, Data safety, the background location and foreground service declarations, content rating, target audience and the privacy policy link, using the answers below.
5. **Android Auto:** add Android Auto as a form factor under Advanced settings. Play reviews car apps against its car app quality guidelines.
6. **Closed test:** new personal accounts need a closed test with at least 12 testers who stay opted in for 14 days in a row before production access is granted.
7. **Price and release:** set the price, then publish to production.

## Store listing

- **App name:** Squall Radar
- **Short description:** Weather radar and live lightning: NEXRAD, Canadian and European radars
- **Full description:** use `fastlane/metadata/android/en-US/full_description.txt`, and add this paragraph at the end:

> The radar widget can follow your location. To do that, Squall Radar uses your location even when the app is closed or not in use, only to show the radar and warnings where you are. Your location isn't sent to the developer.

- **Screenshots:** `fastlane/metadata/android/en-US/images` and `docs/screenshots`.
- **Category:** Weather.
- **Privacy policy URL:** `https://github.com/Unpiloted0852/Squall/blob/main/docs/privacy-policy.md`, once this branch is merged.

## Data safety answers

- **Does the app collect or share user data?** Yes.
- **Location, precise location:** collected and shared, for app functionality, optional.
  - It is sent to the US National Weather Service only when warning alerts are turned on.
  - It is processed ephemerally and not stored by the developer.
- **Other data types:** none.
- **Encrypted in transit:** yes. All requests use HTTPS.
- **Way to request data deletion:** not applicable. There are no accounts, and the developer keeps no data.

## Background location declaration

- **Feature:** the home-screen radar widget's "follow my location" option.
- **Why it needs background location:** the widget updates on a schedule while the app is closed. To show the radar and warnings where the user is now, it has to read the location at those times.
- **In-app disclosure:** shown before the system prompt when the user sets a widget to follow them. It reads: "Squall uses your location to keep this widget on where you are, even when the app is closed or not in use."
- **Video, 30 seconds or less:**
  1. Add the Squall widget to the home screen.
  2. Choose "Where I am".
  3. The disclosure card appears.
  4. Tap it, and choose "Allow all the time" in the system prompt.
  5. The widget shows the radar at the current location.
  6. Move or wait for an update, and show it change.

## Foreground service declaration

- **Service:** `WarningService`, foreground service type `location`.
- **Feature:** optional alerts for NWS warnings at the user's location, in the US.
- **What it does:** while the user has alerts turned on, it checks once a minute which warnings cover the current location, and notifies the user of new ones.
- **What the user sees:** a persistent notification while it runs.
- **Why it can't be deferred:** tornado and severe thunderstorm warnings are time-critical.
