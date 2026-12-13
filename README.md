# Squall Radar

Weather radar and live lightning for Android.

**[Download the latest APK](https://github.com/Unpiloted0852/Squall/releases/latest)** · Android 10 or newer

☕ [Buy me a coffee on Ko-fi](https://ko-fi.com/unpiloted0852)

<p>
  <img src="docs/screenshots/reflectivity.jpg" width="32%" alt="Reflectivity from a single radar, with warning polygons">
  <img src="docs/screenshots/velocity.jpg" width="32%" alt="Velocity from the same radar">
  <img src="docs/screenshots/us-composite.jpg" width="32%" alt="US composite of all radars with warnings">
</p>
<p>
  <img src="docs/screenshots/europe.jpg" width="32%" alt="European composite">
  <img src="docs/screenshots/scotland.jpg" width="32%" alt="European composite zoomed in on Scotland">
  <img src="docs/screenshots/local-radar.jpg" width="32%" alt="Zoomed-in composite offering to switch to the local radar">
</p>

- NEXRAD radar at full resolution, with a live sweep a few seconds behind the radar
- Reflectivity, velocity, dual-pol, VIL and echo tops at every tilt
- Canadian radars, and European radars from more than 20 countries, including Germany, France, the Netherlands, Spain, Poland and the Nordic countries
- Composite of all radars in one map, picked by where you look: the US, Alaska, Hawaii, the Caribbean, Guam and Europe
- Live lightning with real-time thunder fronts
- Official warnings: NWS warning polygons in the US, and warnings across Europe from the Deutscher Wetterdienst and [MeteoAlarm](https://www.meteoalarm.org), with optional alerts for the kinds of warning you choose at your location
- Tornado and severe thunderstorm watches, the SPC day 1 outlook and today's storm reports
- Storm tracks with 15-minute forecast positions, plus hail, mesocyclone and TVS markers from the radar's storm algorithms
- Loops, a point inspector and a distance tool
- Home screen widget: the nearest radar around your location or a chosen place, at state, county or city scale, with the most pressing warning, watch or outlook there and the nearest tracked storm
- Follow-me mode, north up or track up, and full screen
- Android Auto: the radar map on your car's screen, with follow-me, a radar picker and a panel that folds away
- The GitHub build updates itself from this page's releases

## Android Auto

On a real car, Android Auto only lists apps whose install record names the Play Store. The GitHub build of Squall Radar can set this up for itself through Android's Wireless debugging (Android 11 or newer, on Wi-Fi). It takes a couple of minutes, once:

1. In Squall Radar, open **Layers** and scroll to **Android Auto**.
2. Turn on Developer options if you haven't (Settings → About phone → tap **Build number** 7 times). Squall shows a check mark when it's done.
3. Tap **Start**. Turn on **Wireless debugging**, open it, and tap **Pair device with pairing code**.
4. Type the 6-digit code into Squall's notification, then tap **Update** on the screen that pops up.

After that, Squall installs its own updates the same way, so it stays on the car screen. It switches Wireless debugging on only for the moment it needs it, and back off only while USB debugging is on (turning both off would stop other apps that use debugging). **Keep Squall paired** (on by default) turns off Android's 7-day limit on debugging pairings for the whole phone; without it you'd pair again every week. If an update was installed some other way, **Fix car access** in the same place puts it back. The connection is made with [libadb-android](https://github.com/MuntashirAkon/libadb-android) and only ever goes to your own phone.

Data: NOAA NEXRAD, MRMS and GOES (via the NOAA Open Data program), National Weather Service, NOAA Storm Prediction Center, Deutscher Wetterdienst, EUMETNET – MeteoAlarm and its member weather services, EUMETSAT (Meteosat lightning), Finnish Meteorological Institute, SMHI, Danish Meteorological Institute, Czech Hydrometeorological Institute, EUMETNET OPERA, Environment and Climate Change Canada, Natural Earth, US Census Bureau, OpenStreetMap contributors (tiles by OpenFreeMap), Open-Meteo geocoding (GeoNames).

Not for navigation or life-safety decisions. Follow official warnings from your national weather service.

## License

Squall Radar is free software under the [GNU General Public License v3.0](LICENSE).
