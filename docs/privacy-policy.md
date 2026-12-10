# Squall Radar privacy policy

Last updated: 10 December 2026

Squall Radar has no accounts, no ads, no analytics and no tracking. It doesn't send data to its developer, and the developer doesn't receive or keep any data about you.

## What the app does with your location

Squall Radar asks for your location so it can show where you are on the map, keep the map on you in follow mode, and pick the nearest radar. Your location stays on your phone, with these exceptions:

- **Warning alerts (optional, US only):** when you turn on alerts for warnings at your location, the app sends your coordinates to the US National Weather Service (api.weather.gov) once a minute to ask which warnings cover that point. This runs as a foreground service with a notification, and stops when you turn alerts off.
- **Radar widget that follows you (optional):** when you set a widget to follow your location, the app reads your location even when the app is closed or not in use, so the widget shows the radar and warnings where you are. Your location itself isn't sent anywhere, but the map and radar images for that area are downloaded from the sources listed below.
- **Map and radar downloads:** to draw the map, the app downloads map tiles and radar data for the area you are looking at. The services that provide them can see which area was requested, as any website can see what is asked of it.

## Widget place search

When you search for a place for a widget, the text you type is sent to a geocoding service to find it. The Google Play version uses your phone's built-in geocoder, which is provided by your phone's system (on most phones, Google). The GitHub and F-Droid versions use Open-Meteo's geocoding service.

## Data sources the app contacts

The app downloads public data directly from these services, which have their own privacy policies: NOAA and the National Weather Service (including the Storm Prediction Center), Environment and Climate Change Canada, the EUMETNET OPERA radar network and its hosts, Deutscher Wetterdienst, the Finnish Meteorological Institute, the Swedish Meteorological and Hydrological Institute, the Danish Meteorological Institute, the Czech Hydrometeorological Institute, and OpenFreeMap for map tiles. All requests use encrypted connections (HTTPS).

## What is stored on your phone

Your settings, widget places and the last known location used by a widget are kept on your phone only. Uninstalling the app removes them.

## Children

The app isn't directed at children and doesn't knowingly collect any data from anyone.

## Changes and contact

Changes to this policy are published at this page. For questions, open an issue at https://github.com/Unpiloted0852/Squall/issues.
