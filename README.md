# AceCyklo

A bike computer and mapping companion for the **Samsung Galaxy Ace (Android 2.3)** and similar old phones:
offline maps, ride recording to GPX, navigation along a GPX route with spoken turn-by-turn cues,
navigation to points (OSM notes, fixme), small StreetComplete-style tasks, voice notes, geotagged
photos and an anti-theft alarm. A set of PC tools (`tools/`) prepares trips, maps and cues and turns
the field data into a work list for JOSM.

The app is in English and Slovak (by the language of the phone). The spoken cues are pre-rendered on a PC
with [Piper](https://github.com/rhasspy/piper) in English or Slovak, because old phones have no usable TTS.

## Installation

[Download AceCyklo 1.18 for Android (APK)](https://github.com/jose1711/acecyklo/releases/download/v1.18/AceCyklo.apk) on your PC.

1. On the phone: Settings → Applications → tick "Unknown sources".
2. Copy `AceCyklo.apk` to the SD card (USB cable, USB storage mode).
3. Turn off USB storage, open the APK in a file manager and install it.

## Files and folders on the SD card

| folder | content |
|---|---|
| `AceCyklo/maps` | offline maps `*.mbtiles` |
| `AceCyklo/tracks` | recorded rides `*.gpx` (import into Strava, Garmin Connect…) |
| `AceCyklo/navigation` | GPX routes to follow, their `.cues` files and `_audio/` folders |
| `AceCyklo/notes` | voice notes and photos (`*.m4a`, `*.3gp`, `*.jpg`, `notes.txt`, `notes.gpx`) |
| `AceCyklo/wigle` | Wi-Fi observations with GPS positions (`WigleWifi_*.csv`) |
| `AceCyklo/points.txt` | log of done points, tasks and quick marks |
| `AceCyklo/marks.txt` | list of quick marks (walking mode) |

AceCyklo 1.16 renamed the Slovak folder and file names of older versions (`mapy`, `trasy`, `navigacia`,
`poznamky`, `body.txt`, `znacky.txt`); the app renames them on the first start, and it still reads
`.pokyny` cue files, `_zvuk/` folders and maps with `popisy`/`ikony` tables made by older tools.

## Map

Online maps do not work on Android 2.3 (servers require newer HTTPS), hence offline maps:

- Use Mobile Atlas Creator (MOBAC) on a PC, choose an area and zooms (e.g. 8–15) and the
  "MBTiles SQLite" format. Copy the resulting `.mbtiles` into `AceCyklo/maps`.
- Respect the terms of the map source (OSM tile servers do not like bulk downloads – take only the area you need).
- Size: a region at zooms up to 15 typically has tens of MB.
- You can zoom 3 levels beyond the highest zoom of the map (enlarged tiles).

### Map without labels + labels drawn by the app (`tools/map/`)

The OSM Bright base map without texts and POI icons; names of places, streets and water, POI icons
(from z15/z16, the name below the icon from z17) and house numbers (from z18) are drawn by the app
itself – always upright, even on a rotated map. The labels live in the same `.mbtiles` (table `labels`),
so the map is a single file. The icons are characters of a subset of the
[Material Design Icons](https://pictogrammers.com/library/mdi/) font stored in the map (table `icons`,
`tools/map/icons.py` – the mapping of POI classes to icons and colours is there too).

`tools/prepare.py` uses Tilemaker to build vector tiles locally from the trip's Geofabrik extract,
then renders them with the bundled OSM Bright style and adds the labels. To build a map manually
from downloaded vector tiles, use the scripts in `tools/map/`:

1. `fetch_vec.py URL vec.mbtiles west,south,east,north` – OpenMapTiles vector tiles
   (URL from https://tiles.openfreemap.org/planet, the "tiles" field) up to z14
2. `style.py style-local.json style.json` – OSM Bright without labels (style: openmaptiles/osm-bright-gl-style,
   branch gh-pages; copy the `sprite*` files next to style.json)
3. tileserver-gl: `podman run --rm --userns=keep-id -v SRV:/data:Z -p 127.0.0.1:8089:8080
   docker.io/maptiler/tileserver-gl -c /data/config.json` (template: `tileserver-config.json`)
4. `render.py map.mbtiles west,south,east,north 12-16` – raster tiles
5. `labels.py vec.mbtiles map.mbtiles` – adds the labels table

Maps without a labels table (e.g. Freemap) work as well.

Tile formats (`render.py … jpg|565z|p4z`, `prepare.py --format`):

- **p4z** (default in `prepare.py`, AceCyklo 1.15+) = `'P4Z1'` + zlib(16-colour palette + 4 bits per pixel). One palette for
  the whole map (from a sample of tiles), so colours covering a small area (main road) stay. The base map has
  no text and icons, 16 colours hardly hurt it; the one-way arrows fade slightly. On the Ace ~2.3× smaller
  than 565z, faster to read from the SD card, decoding as fast or faster.
- **565z** (1.14+) = `'Z565'` + zlib(RGB565): exact colours, ~2× faster than JPEG, but big.
- **jpg** is the default when you run `render.py` directly. Other MBTiles viewers can read it too.

Benchmark on the phone: `adb shell am start -e bench "map1.mbtiles,map2.mbtiles" --ei benchz 16
-n sk.acecyklo/.MainActivity` → `AceCyklo/bench.txt` (close the app with BACK first).
Drawing time is logged every 10 s: `adb logcat -s AceDraw`.

## Controls

- **Start** – starts recording. During a ride it becomes **Pause** (during a pause **Resume**); a tap opens a
  menu: Pause/Resume, Save and end, Discard ride… (discarding asks again; it deletes the GPX and the statistics,
  voice notes, `points.txt` and done points stay). A ride without points can only be ended.
  MENU → Exit during a ride offers to save, discard or keep recording in the background.
- **Zoom** – volume buttons, +/– or pinch.
- **Navigate to a place** – hold a finger on the map and choose **Navigate here**. A red marker shows
  the destination and the bottom panel gives its direction and straight-line distance. Tap the panel
  to cancel. On arrival or cancellation, guidance returns to the current GPX waypoint if there is one.
- **Centre** – double-tap the map to return to your position; it returns by itself after 20 s without a touch
  (MENU → Auto centre: off/10 s/20 s/30 s/1 min/2 min).
- **Note** – voice note (see below).
- **MENU** – Mode (bicycle/on foot), Data only/Map, Choose map, Route (GPX), Night style, Layout, Display, Exit…
- **BACK** – during a ride only hides the app, the recording keeps running.

### Editing the cells

Hold a finger on any cell → change the value, add a cell next to it (max 4 in a row), add a row (max 8),
move the row, remove. The layout above the map and in the "Data only" mode is saved separately.

### Values

Speed, Average (moving time only), Overall avg., Max. speed, Distance, Riding time, Total time, Clock, Altitude,
Ascent, Descent, Gradient, Heading, GPS accuracy, Satellites, Battery, To finish (remaining length of the loaded
route), To point (straight-line distance to the current target point), Pace and Avg. pace (min/km).

- **Battery left** estimates the time until the ride stops at 3% charge. The app learns from battery
  drain during recording and keeps separate estimates for rides with and without WiGLE scanning.
  The cell shows `+` while charging and `--` while it is still learning.
- **Wi-Fi networks** counts unique access points saved during the ride. It shows `--` when WiGLE is off.

### Wi-Fi logging

Turn on **MENU → WiGLE (Wi-Fi)** to log nearby networks during a ride. The option is off by default.
While recording with a GPS fix, the app saves observations locally in `AceCyklo/wigle/WigleWifi_*.csv`.
Each row includes the network name, BSSID, signal strength, time and location. Pausing the ride,
ending it or turning logging off stops scanning and switches Wi-Fi off if the app enabled it.
To share a recording with WiGLE, upload the CSV yourself.

## Walking mode (MENU → Mode: bicycle / on foot) – mapping on foot

- Thresholds for walking (bicycle → on foot): moving from ~1.3 km/h (not 3), arriving at a point 12 m (30),
  "approaching" 40 m (150), skipped point after 40 m (150), optional point over 80 m from the route (150),
  off route 25 m (40), "now" cue 15 m (40), task within 20 m ahead / 10 m anywhere (45/20), power-saving
  display from 400 m straight on, wakes 120 m before a change (1.5 km/500 m).
- Direction from the compass (phone in hand): position arrow, arrow to the point and map rotation.
- Its own cell layout (by default Pace, Distance, Time, To point); the GPX has the type `walking`.
- **Quick marks** – the Mark button (on foot only): a grid of objects (Bench, Bin, Lamp, Tree, Hydrant,
  Bike parking, Containers, Bollard, Entrance, House number…). A tap saves the object with the current
  position into `points.txt` (line `mark`, tags, GPS accuracy) and a turquoise diamond stays on the map
  (from z15) so you do not map it twice. **Holding** Mark = the same again (a row of lamps, benches).
  "Other (by voice)" starts a voice note. Nothing is saved without GPS.
- The list of marks is in `AceCyklo/marks.txt` (created automatically): a line `Name<TAB>tag=value;tag=…`;
  value `?` = the app asks (e.g. `addr:housenumber=?`). Changes apply after restarting the app.
- Stand next to the object when marking – the position is your position (the accuracy is recorded, refine it in JOSM).

## Voice notes and photos (the Note button, bottom right)

- **Holding** Note = camera preview over the map (rear camera, ~3 Mpx, no camera app). Tap the preview,
  Take photo or a volume button = photo; With flash = this one photo with the flash (the button is shown only
  for a camera with a flash). The photo is focused and taken (position in EXIF and in `notes.txt`/`notes.gpx`);
  the preview stays for the next photo. Close or BACK = back to the map. At the top: GPS accuracy and the number
  of saved photos. On the map: a green circle. `tools/to_josm.py` adds them to the work list.
- Tap Note → short vibration, recording (the button shows ■ 0:05 in red). Tap again → stop, double vibration and
  "Note no. N saved". Max. 2 min.
- Hands-free: **wave twice** over the top edge of the phone (the proximity sensor, each cover under 0.7 s)
  = start / stop a voice note. Works only with the display on and in the bicycle mode; a long cover
  (pocket, bag) does nothing. One beep = recording, a double beep = saved.
- **Headset button** (a headset with a microphone) = start / stop a voice note, also with the display off,
  while AceCyklo is on screen or a ride is recorded; otherwise the button stays with the music player.
  The phone must detect the headset microphone, or the button does nothing.
- A voice note uses the current GPS fix when recording starts. If there is no fresh fix yet, the app uses one at the end if available.
- Works without a ride being recorded too. Notes are blue squares on the map.
- Voice notes are saved in `AceCyklo/notes/YYYY-MM-DD_HH-MM-SS.m4a` using AAC at 32 kbit/s
  (about 4 kB/s). If AAC recording fails to start, the app tries AMR-NB in a `.3gp` file.
  `notes.txt` records the time, coordinates, duration and filename. `notes.gpx` links to the recordings.

## Processing in JOSM (on a PC, `tools/`)

```
python3 tools/to_josm.py data/field --adb [--from YYYY-MM-DD] [--to YYYY-MM-DD] [--tz Europe/Bratislava]
```

- pulls `points.txt`, `notes/`, `tracks/` and the GPX from `navigation/` from the phone into `data/field/phone/`
- `review.html`: list by time (point/task done, recording), the task from the GPX, a player, links JOSM
  (remote control: loads the surroundings and selects the object), OSM, map; check-off; quick marks as
  "new object" with tags and a "JOSM: add node" link (first "JOSM" to load the surroundings, then add the node –
  the tags are filled in automatically)
- `review.joz`: a JOSM session (File → Open or drag into JOSM), everything at once in layers:
  - Photos – the JOSM photo viewer with arrows and map centring (photos without GPS get the position
    from the ride track by time),
  - Recordings and records – audio markers (Audio → Next/Previous Marker, Play/Pause) and done points,
  - Route targets – notes and fixme, Tasks (hidden, switch on in the layer list),
  - OSM notes – a real notes layer (comment/close and upload right from JOSM; 1 OSM API request, `--no-api` skips it),
  - Ride … (ridden tracks within `--from`/`--to`) and Plan … (navigation routes the rides/records belong to).
  Photos and recordings are referenced as files in this folder – do not move it.
- The viewer in `review.html`: click an item, then →/J next, ←/K previous. The photo shows at the top, the
  recording plays and JOSM zooms to the place (each can be switched off; option "skip done items").
  Space = play/pause, R = recording from the start, H = done, O = JOSM again, U = add node (mark), F = full-size photo.
- `review.gpx`: a layer for JOSM; recordings are audio markers (`audio/*.wav`)
- A recording can match a task if it starts within 30 s after the **Voice note** action. For other
  records, the window runs from 1 min before to 3 min after the record, with a 60 m limit when the
  recording has a position. The tool uses the ride track to fill in missing positions when possible.

## Anti-theft alarm (MENU → Alarm)

- 15 s countdown (Cancel button at the bottom; Home or a call during the countdown cancels the alarm), then the
  display is black with dimmed backlight (the Ace switches off the accelerometer with the display off, so it must stay on).
- Touch: for 10 s an "ordinary lock screen" (wallpaper, clock) with cracked glass and a dead strip of the display
  appears; it does not react to anything.
- Moving the phone, switching the display off with the button or leaving the app (Home): 5 s of beeping, then a
  siren at the max. alarm volume + vibrations, at most 60 s, then it guards again. Further movement after the
  siren = another siren, at most 3, then only vibrations. The alarm stays silent during a call.
- **Disarm**: tap the corners in the order top left → top right → bottom right → bottom left (within 6 s).
  Works during the beeping and the siren too.
- **Emergency disarm** without touch: volume UP, DOWN, UP (within 4 s) and then hold DOWN for 5 s.
  (Holding "down" alone does not disarm – that is what a thief would do to silence the siren.)
- The system lock screen is off during the alarm and comes back after disarming. The original alarm volume is
  restored after the siren (even if the app crashed – on the next start or after the phone boots).
- Battery: the display runs at minimal backlight and the CPU is awake – expect a higher drain.

## Spoken cues (MENU → Voice)

The cues are prepared on a PC and the app only plays them (at the alarm volume). The route `X.gpx` in
`AceCyklo/navigation` comes with `X.cues` and the folder `X_audio/`.

- A cue sounds ~200 m before the place ("In 200 metres at the school turn left onto Main Street…") and again
  ~40 m before it; the text also shows in a strip on the map. Only when riding along the route in its direction.
- Content: turns with a landmark (school, church, bus stop, traffic lights), crossing a main road and pedestrian
  crossings, S-bends ("right and then left"), contraflow with an exception for cyclists, level crossings,
  going back the same way, "then X km straight on", roundabouts ("take the second exit"), end of the road.
- Off route (more than 40 m for longer than 6 s while recording): "Careful, you left the route", repeated every
  2 minutes; when back "You are back on the route". Riding against the route: "Careful, you are going against
  the direction of the route".
- Points are announced too ("Approaching point …", "You are at point …", "You skipped point …"), battery,
  charging and GPS.
- With cues the power-saving display wakes before the cues (not before every bend of the road).

## Preparing a trip with one script (`tools/prepare.py`)

```
python3 tools/prepare.py              # asks for everything (Enter = default/last value)
python3 tools/prepare.py --walk       # mapping on foot: walking route (BRouter hiking-mountain: footways,
                                      # steps, no one-way restrictions), 5 km and zoom 18 by default, tasks
                                      # for pedestrians, cues ~60 m ahead without one-way warnings
python3 tools/prepare.py --suggest    # first suggests an area: 2×2 km cells by the number of OSM notes,
                                      # fixme and estimated tasks; optionally asks AI (claude -p)
python3 tools/prepare.py --lang sk    # Slovak cues and tasks (default en)
python3 tools/prepare.py --region europe/czech-republic   # another Geofabrik extract (default europe/slovakia)
```

It asks for: the area (centre + radius or a box W,S,E,N), start/finish, max. km, safety (BRouter: 1 fastbike,
2 trekking, 3 safety), whether to route through fixme too, whether to add StreetComplete tasks, the highest map
zoom, and at the end whether to upload it to the phone via adb.

It does: a Geofabrik PBF excerpt (pyosmium) → targets (OSM notes = the only API request, fixme from the PBF) →
the shortest order (2-opt) with the length tuned by a local BRouter → tasks + sounds → cues from the PBF + Piper →
map (tilemaker + tileserver-gl in podman, OSM Bright without labels + the labels table) → adb push.
Output: `tools/data/trips/<name>/`.

Trip preparation uses Java with BRouter, profiles and routing segments in `tools/data/brouter`,
Piper and pyosmium in `tools/.venv`, and FFmpeg for audio. Map generation also uses Podman,
GDAL's `ogr2ogr` with MVT support, and a `python3` on PATH that can import Pillow, NumPy and
fontTools in isolated mode (`-I`). Uploading to the phone uses adb.

From the repository root, download the Piper voices with:

```
mkdir -p tools/voice && cd tools/voice
for v in en/en_US/lessac/medium/en_US-lessac-medium sk/sk_SK/lili/medium/sk_SK-lili-medium; do
  for e in onnx onnx.json; do curl -LO "https://huggingface.co/rhasspy/piper-voices/resolve/main/$v.$e"; done
done
```

## Preparing cues on a PC (`tools/`)

1. OSM data: `.venv/bin/python osm_from_pbf.py slovakia-latest.osm.pbf route.gpx osm.json`
   (Geofabrik extract), or `fetch_osm.py route.gpx osm.json` (Overpass, often overloaded)
2. `.venv/bin/python cues.py route.gpx osm.json output/ [--walk] [--lang en|sk]` (cue listing + Piper voice)
3. copy `output/route.cues` and `output/route_audio/` into `AceCyklo/navigation`

Generic prompts of the app: `.venv/bin/python speak.py` (→ `app/res/raw` and `app/res/raw-sk`).

## Small tasks – StreetComplete and fixme (MENU → Tasks, on by default)

Preparation on a PC (`tools/`, ~3 min for the whole of Slovakia):

1. `.venv/bin/python quests.py slovakia-latest.osm.pbf route.gpx output/route.gpx [--all] [--buildings] [--walk] [--lang en|sk]`
   - roads you ride along (overlap with the route within 3 m, at least 60 m): missing surface, smoothness,
     tracktype, max. speed, cycle lane, street name, segregated
   - objects within 25 m: bus stops (shelter, bench, bin, name), crossings (type), benches (backrest),
     bike parking, post boxes, boards, shops/businesses without opening hours/name
   - anything with fixme within 40 m (buildings too)
   - `--all` adds the mass questions (lighting, sidewalk, island, tactile paving, lanes), `--buildings` the building type

   Output: a copy of the GPX + points `<type>task</type>` (replaces old tasks) and `output/route.json`.
2. `.venv/bin/python quest_audio.py output/route.gpx [--lang en|sk]` → `output/route_audio/t_*.ogg` (Piper)
3. copy `output/route.gpx` and `route_audio/` into `AceCyklo/navigation`

In the field:

- Tasks are not navigation targets and do not count in "4/16". Yellow diamonds on the map (from zoom 14).
- Within 45 m ahead of you (within 20 m also to the side/behind): a beep, vibration, voice ("Task: bus stop. Bin.
  See fixme.") and a text. Several tasks at once = one text; tasks within 15 s of the previous one only as text
  (there are many in a town).
- Tapping a diamond: what to add, fixme, link to OSM; Done (grey mark, a tap undoes it) / Voice note (starts
  recording, dictate the answer) / Close.
- Log in `AceCyklo/points.txt` (`task done`, `task note` + OSM link and position); paired with the recordings
  in `notes/` by time.

## Navigation to points (wpt in the GPX)

Points are numbered by their position on the route. The app chooses the target itself: the nearest unvisited
point AHEAD of you in the direction of travel along the route. It finds the direction from your movement (after
150 m), so riding the route backwards or taking a shortcut works too; off the route (over 300 m) it takes the
nearest point in a straight line.

- Points farther than 150 m from the route are optional: a white circle with a purple edge on the map,
  "(X m from the route)" in the list. They are not navigated to automatically, only via "Navigate here".
- When you pass the target by 150 m without "Done", it beeps "Point N skipped – next …" and switches to the next
  one. A skipped point is grey on the map; go back to it via MENU → Points.
- For a point a bit off the route (e.g. behind a fence) reaching the nearest place of the route is enough.
- The bottom panel of the map: arrow to the point, distance and compass direction, number/count and name.
  The arrow is relative to the direction of travel (GPS), when standing by the compass. A small "N" in the circle =
  the direction is unknown, the arrow is relative to north (up on the map).
- On the map: orange = target (dashed line to it), purple = waiting, grey = done.
- **Zoom at point** (MENU → Zoom at point, on by default): from 150 m before a point (40 m on foot) the map
  gradually zooms in so that both you and the point are on the screen; after leaving (1.6× farther), Done or a
  target change the original zoom returns. When you zoom yourself at a point, the automatic zoom leaves it
  (and restores the original at the end). Does nothing on a panned map.
- 150 m before a point a short vibration, on arrival (~30 m) a long one, the display lights up and the detail
  opens: "What to do" (`<cmt>`), details (`<desc>`), link (`<link>`).
- Done, next point – marks the point and navigates to the next; Skip – the next one without marking.
- Tap the panel or a point on the map = detail; MENU → Points = list with distances, also "Navigate here" and
  clearing all markings.
- The "done" state is remembered by the name of the GPX file (survives a restart).
- Every Done is written to `AceCyklo/points.txt` (time from GPS, point, link) – for pairing photos from another phone.

## Colours on the map

- The route you follow (GPX): a black-and-white dashed line; the next 1.5 km ahead of you solid and thicker.
- Ridden track: magenta with a white casing.
- To the target point: orange dashed.

## Map rotation (MENU → Map rotation, on by default)

- The map rotates in 90° steps so that the direction of travel is up within ±45°.
- While following your position with a fresh GPS fix, the map turns when the heading differs by
  more than 65° for at least 6 s. Bicycle mode uses the GPS bearing while moving. Walking mode can
  use the compass even when standing still. Panning holds the current orientation until you recentre.
- When the map is not north up, a north indicator is shown at the top right.
- Labels baked into the tiles (Freemap) rotate with the map (sideways / upside down);
  a map with its own labels (OSM Bright, `tools/map`) has them always upright.

## Power-saving display (MENU → Power-saving display, on by default, only while recording)

- The app finds the changes along the route: turns (a bend of at least 35°), points and the end of the route.
- If you follow the route and the next change is farther than 1.5 km: two short vibrations, the message
  "Straight on for X km – saving the display", the display dims and goes off by the system timeout.
- 500 m before a change (or at a point within 500 m in a straight line, or when you leave the route by more
  than 50 m) it vibrates, turns the display on and shows the reason ("Turn in 490 m", "Off route").
- When you turn the display on yourself (button, touch), it stays lit for a minute and then decides by the route again.
- The app shows up right after the display turns on. A lock without a password unlocks by itself.

## Safeguards while recording

- Sounds (at the alarm volume – audible even in silent mode): a double beep at Start (sound check), a beep
  150 m before a point, a long tone on arrival, a short tone when the display goes off, a double beep on wake-up,
  a long high tone for warnings.
- App crash: the error is written to `AceCyklo/crash.txt` and the app restarts itself after ~3 s. The ride
  continues into a new GPX (`_2` for the same minute), distance and times are kept.
- Watchdog: every 3 minutes it checks that the recording runs; if the system killed the app, it starts it.
- Battery: warnings at 20 %, 10 % and 5 %; at 3 % the app saves the ride properly by itself.
- Old battery (MENU → Old battery): when the phone stops charging (cable unplugged or a power bank giving voltage
  without current), it warns "Not charging! Battery X %" right away and then every 5 minutes; when charging
  resumes it beeps "Charging". The Battery value shows "+" while charging.
- During recording the app saves ride statistics and flushes the GPX buffer about every 10 s.
  It requests a sync to the SD card about once a minute, so a sudden power loss can cost more than
  10 s of track data. On the next start with the card available, the app repairs the unfinished GPX
  and continues the ride in a new file using the saved statistics.
- GPS: if there is no position for a minute, the warning "GPS signal lost"; a beep when it comes back.

`tools/enrich_gpx.py` (on a PC) enriches OSM note points with the full text, exact coordinates and short
tasks from a JSON file; closed notes are skipped.

## Notes

- Automatic pause: below ~3 km/h neither the riding time nor the distance count.
- Altitude comes from GPS (the Ace has no barometer), so the ascent only counts changes above 4 m.
- Do not turn on USB storage during a ride – the data is on the SD card.
- If the app crashed, an unfinished GPX is closed automatically on the next start.
- Saving battery: MENU → Display → "goes off"; the recording continues with the display off.

## Building from source

Install a JDK and put `aapt`, `dalvik-exchange` (or `dx`), `zipalign` and `apksigner` on PATH.
Place the API 10 `android.jar` at `sdk10/android.jar`, or set `ANDROID_JAR` to its absolute path.
From the repository root, run:

```sh
sh app/build.sh
```

If your DEX tool is named `dx`, use `DX=dx sh app/build.sh`. The output is `app/AceCyklo.apk`.
Keep `app/acecyklo.keystore` for signing future updates with the same key.

## License

AceCyklo's original code is available under the [MIT License](LICENSE).

## Third-party data

Map data © OpenStreetMap contributors; the Material Design Icons font is under SIL OFL 1.1 (icons Apache 2.0).
