# Murmur (was Drive mode) for Android

The app's name on the phone is Murmur since 1.10 (9 Dec 2026); the package id
stays com.thewishingstream.drive so it updates in place.

The native app: listens in the background (a foreground service), plays
Spotify through Spotify's App Remote without bringing Spotify to the front,
opens Google Maps directions, and shows only a voice wave while driving
(the Wave design language, `../design/DESIGN.md`; Sora is bundled in
`res/font/` under the SIL Open Font License).

Build (on the Mac whose debug key is registered with Spotify):

    mkdir -p app/libs && curl -L -o app/libs/spotify-app-remote-release-0.8.0.aar \
      https://github.com/spotify/android-sdk/releases/download/v0.8.0-appremote_v2.1.0-auth/spotify-app-remote-release-0.8.0.aar
    JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew assembleDebug

The APK is app/build/outputs/apk/debug/app-debug.apk.

## Steps for Health (1.8)

Reads the phone's daily step totals from Health Connect (the last 7 days, steps
only) and sends them to the Health app's function (`/health/steps`) with Health's
own key. The key arrives as `drivemode://health?k=…` from Health's Settings on the
phone. It sends when the app opens and every 3 hours where Android allows
background reads (Settings → Steps for Health → Allow steps). `Steps.kt` holds it all;
`StepsRationaleActivity` is the "why" screen Health Connect requires.

Built with Health Connect client 1.1.0, WorkManager 2.10.0 and coroutines 1.9.0.
Health Connect 1.1.0 needs compileSdk 36 (targetSdk stays 35, so nothing changes at
run time); Gradle installs the SDK 36 platform itself the first time.

## Workouts for Health (1.11)

Also reads Health Connect exercise sessions from the last 7 days (id, local date,
start, end, type, title, the app that wrote it) and sends them to `/health/exercise`
whenever it sends steps, and from Settings → "Send workouts now". Health decides
which apps count (iFit and Garmin) and writes each new one into the Journal once.
Needs the Exercise permission (`READ_EXERCISE`), asked for with Steps.

## Sleep for Health (1.34)

Reads the last week's sleep sessions (the Garmin watch writes them through Garmin Connect) and sends
minutes asleep, bedtime and waking time to `/health/sleep`, with the steps and from Settings →
"Send sleep now". Needs the Sleep permission (`READ_SLEEP`). Time awake in the night is left out.

## More from Garmin for Health (1.36)

With each Garmin send, also fetches the last 3 days' heart rate (`dailyHeartRate`), sleep with its stages
(`dailySleep`) and Body Battery through the day, and forwards them untouched to `/health/garmin` as `detail`.
Health reads them, so a shape change is a server fix. Nine more calls a send.

1.37: `dailyStress` isn't part of Garmin's personal API (refused on the first 1.36 send, 17 Dec 2026), so stress
through the day isn't available. Body Battery comes instead from `bodyBattery/reports/daily` for that one day with
`chunks=96` (15-minute readings), forwarded as `battery`.

## Everything Garmin offers, for Health (1.43)

Health now keeps every day's answers for good, so each send also asks for HRV through the night, blood oxygen and fitness age
(last 3 days), VO2 max, workouts Garmin noticed by itself and heart rate zones, and the original file of every workout
from the last 2 days (was outdoor swims, walks and runs only). These new kinds are optional: if Garmin refuses or drops
one, the rest still goes. `asked` tells Health the answer code for each kind.

Older days are caught up after the normal send: from 17 Dec 2026, 3 days at a time and at most 4 sends an hour, with
`catch_up: true`. `garminKeptTo` remembers how far it got, so a phone that was off for a week fills its own gap. It
waits while Health answers without `kept` (the older server), and stops for the hour when Garmin says 429.

## Listening limits (1.44)

Listening for the name always stops by itself: 20 minutes after Stewart last talked to it, or an hour after he
started or last tapped it (`ListenLimit.kt`; both can be changed in Settings → Listening). Overheard speech doesn't
count as talking to it. The hour waits up to 10 more minutes for a conversation or dictation to finish. The mic
closes, Pocket mode switches off, and the notification says so and keeps its Talk button. Each stop is logged as
`listen-limit` with `why` (`quiet` or `total`).
