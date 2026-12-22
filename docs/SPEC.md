# Spec: YouTube-lydafspiller til Android

Dec 21, 2026 · @Niklas

## Formål og afgrænsning

Appen tager imod et YouTube-link og afspiller kun lyden. Lyden fortsætter, når skærmen slukkes, eller når en anden app er i brug. Arbejdstitlen er LinkLyd, og appen installeres direkte på egen telefon uden om Google Play.

**Med i version 1**

- Links via Del-knappen i YouTube eller ved at indsætte dem
- Almindelige videoer, playlister og livestreams
- Styring fra låseskærm, notifikation og headset
- Liste over seneste links, hvor afspilningen fortsætter, hvor den slap

**Ikke med**

- Video, søgning, anbefalinger og kommentarer
- Login, og dermed private videoer og playlister som Se senere
- Download og offline-afspilning
- En kø, man selv bygger
- Reklamer, statistik og sporing

## Sådan opfører appen sig

### Link ind

- **Del-knap:** Appen står i Androids delemenu for tekst. Den finder det første YouTube-link i teksten og starter afspilningen med det samme.
- **Indsæt:** En knap læser udklipsholderen, når man trykker på den. Appen læser den aldrig af sig selv.
- **Nyt link under afspilning:** Det nye link tager over. Positionen i det gamle gemmes først.

### Linktyper

| Link | Adfærd |
| --- | --- |
| `watch?v=`, `youtu.be/`, `/shorts/` | Afspiller videoens lyd. Virker også med `m.` og `music.` foran youtube.com. |
| `playlist?list=` | Afspiller listen fra første video i rækkefølge og stopper efter den sidste. |
| `watch?v=…&list=…` | Starter ved den delte video og fortsætter gennem resten af listen. |
| `list=RD…` (automatiske mix) | Afspiller kun den delte video, fordi et mix ingen ende har. |
| `/live/` eller en igangværende livestream | Afspiller direkte lyd fra nu. Kan ikke spoles. |
| Tidsstempel, `t=` eller `start=` | Starter på det tidspunkt, også hvis der findes en gemt position. |

Er en livestream slut, behandles den som en almindelig video. En livestream inde i en playliste springes over.

### Afspilning med slukket skærm

- Lyden fortsætter med låst telefon, indtil man selv stopper den, eller indholdet er slut.
- Swiper man appen væk, mens den spiller, fortsætter lyden. Er den på pause, lukker appen helt.
- Appen holder pause ved opkald og fortsætter bagefter. Den holder også pause, når headsettet tages ud eller Bluetooth afbrydes, og starter ikke selv igen.

### Hukommelse

- Appen gemmer de seneste 50 links med titel, kanal, varighed og position. En playliste fylder én linje.
- Positionen gemmes hvert 10. sekund og ved pause, skift og stop. For playlister gemmes både video og position i den.
- Et tryk på en linje fortsætter, hvor man slap. Er mere end 95 % afspillet, starter den forfra.
- Åbner man samme link igen, flyttes linjen øverst i stedet for at blive oprettet to gange.
- Livestreams står på listen uden position.

## Skærmbillede og notifikation

Appen har ét skærmbillede med engelsk tekst. Det følger telefonens lyse eller mørke tema.

1. **Øverst:** Knappen “Paste link”.
2. **Midten:** Titel, kanal, tidslinje og play/pause. Ved playlister vises også forrige, næste og nummer, fx “3 / 12”. Ved livestreams står der “Live” i stedet for tidslinjen.
3. **Nederst:** Seneste links. Et swipe fjerner en linje, og “Clear all” tømmer listen efter en bekræftelse.

Notifikationen og låseskærmen viser titel, kanal, play/pause og tidslinje samt forrige og næste ved playlister. Knapper på headset og i bilen styrer det samme.

Videoens miniaturebillede vises kun i notifikationen og på låseskærmen. Der vises aldrig video.

## Teknik

Appen skrives i Kotlin og Compose, finder lydstrømmen med NewPipeExtractor og afspiller den med Media3. Alt foregår på telefonen uden egen server og uden API-nøgle.

| Del | Ansvar |
| --- | --- |
| `LinkParser` | Gør delt tekst til video-id, playliste-id og starttid. Ren Kotlin uden Android-afhængigheder. |
| `AudioResolver` | Interface, der gør et video-id til en lydstrøm og en playliste til en liste af videoer. |
| `NewPipeResolver` | Den eneste klasse, der kender NewPipeExtractor, så motoren kan skiftes ét sted. |
| `PlaybackService` | `MediaSessionService` med ExoPlayer. Ejer afspilning, notifikation og gemte positioner. |
| `HistoryStore` | Seneste links i én JSON-fil, skrevet med `AtomicFile`. Ingen database. |
| `MainActivity` | Skærmbilledet og modtagelse af delte links. Styrer servicen via `MediaController`. |

### Fra link til lyd

1. `LinkParser` læser linket og afviser alt, der ikke er YouTube.
2. Hver video lægges i ExoPlayer som en pladsholder med sit video-id. Playlister får dermed forrige og næste uden ekstra kode.
3. En `ResolvingDataSource` kalder `AudioResolver`, først når afspilleren åbner videoen. En lang playliste henter derfor ikke alle adresser på forhånd.
4. Resolveren vælger en ren lydstrøm på originalsproget med højeste bitrate, enten M4A eller Opus.
5. Strømmen hentes med den user agent, som biblioteket angiver for den. Adressen gemmes kun i hukommelsen, fordi den udløber.

En livestream går uden om trin 3–5 og afspilles som HLS med videosporet slået fra. Den kan bruge mere data, hvis YouTube ikke tilbyder et separat lydspor.

### Slukket skærm

- Servicen har `foregroundServiceType="mediaPlayback"` og [de to tilladelser, Media3 kræver](https://developer.android.com/media/media3/session/background-playback): `FOREGROUND_SERVICE` og `FOREGROUND_SERVICE_MEDIA_PLAYBACK`.
- `setWakeMode(C.WAKE_MODE_NETWORK)` holder processor og wifi vågne under afspilning. Det kræver `WAKE_LOCK`.
- ExoPlayer håndterer selv lydfokus og `setHandleAudioBecomingNoisy(true)`.
- Derudover bruges kun `INTERNET`. Appen beder ikke om adgang til filer, kontakter eller notifikationer.

### Versioner og opsætning

- `minSdk` 33 (Android 13), så desugaring kan udelades, og nyeste stabile `targetSdk`.
- Media3 1.11.1 eller nyere stabil version.
- NewPipeExtractor v0.27.2 via JitPack, låst til en præcis version. Fra v0.27.0 [kræver biblioteket Java 17](https://github.com/TeamNewPipe/NewPipeExtractor/releases).
- [Kendt opsætning fra et lignende projekt](https://github.com/RudolfHK/yt-dwnl-app): R8-regler for Rhino og protobuf samt `setConsentAccepted(true)` af hensyn til EU’s samtykkeside.
- R8 er slået til i release. Målet er en APK under 10 MB.
- `allowBackup="false"`, så listen over links bliver på telefonen.

## Fejlhåndtering

Appen siger altid, hvad der gik galt, og prøver kun igen, når det kan hjælpe. Den må aldrig gå ned eller blive stille uden en besked.

| Situation | Reaktion |
| --- | --- |
| Teksten indeholder intet YouTube-link | “No YouTube link found”. Det, der spiller, fortsætter. |
| Netværket forsvinder | Spiller bufferen færdig og prøver igen i op til 2 minutter. Holder derefter pause på samme position. |
| Adressen er udløbet (HTTP 403) | Henter en ny adresse og fortsætter samme sted. Efter 2 forsøg i træk vises en fejl. |
| Videoen er privat, slettet, aldersbegrænset eller spærret i landet | Viser årsagen. I en playliste springes videoen over. |
| 3 videoer i træk fejler i en playliste | Stopper, så appen ikke løber hele listen igennem. |
| YouTube har ændret noget, så udtrækket fejler | “YouTube changed something – the app needs an update”, med en knap der kopierer fejldetaljerne. |
| Historikfilen er ødelagt | Starter med en tom liste. |

## Installation, vedligehold og risici

Appen installeres med `adb install -r`, som også opdaterer den uden at slette historikken. Det kræver, at hver version signeres med samme nøgle, så nøglen skal sikkerhedskopieres uden for git.

Google udvider kravet om [verificerede udviklere](https://developer.android.com/blog/posts/android-developer-verification-rolling-out-to-all-developers-on-play-console-and-android-developer-console) til hele verden fra 2027. Installation via ADB er stadig tilladt for apps, der ikke er registreret.

**Risici**

- **Udtrækket går i stykker.** YouTube ændrer jævnligt, hvordan lydstrømme hentes. Rettelsen er normalt en nyere NewPipeExtractor, et nyt build og en ny installation.
- **Den nyeste version er ny.** v0.27.2 kom omkring den 20. december 2026, og andre projekter melder både om [succes](https://github.com/captentv1/Tunedrift/issues/130) og [fejl](https://github.com/Clrk/reveil-playlist/issues/50). Trin 1 nedenfor afprøver den derfor først, med v0.27.1 som reserve.
- **Ikke alt kan afspilles.** Uden login fejler aldersbegrænsede videoer, og [videoer lavet til børn kan også fejle](https://github.com/RudolfHK/yt-dwnl-app).
- **YouTubes vilkår.** De tillader ikke afspilning uden om YouTubes egne afspillere. Appen er tænkt til privat brug.
- **Licens.** NewPipeExtractor er GPL-3.0. Gives APK’en videre til andre, skal kildekoden følge med under samme licens.

## Byggerækkefølge

Det mest usikre bygges først. Hvert trin skal virke på telefonen, som kører Android 15 (API 35), før det næste begynder.

1. **Bevis for udtræk:** En skrabet app, der afspiller lyden fra én fast video, én playliste og én livestream. Fejler det, vælges en anden version eller motor, før resten bygges.
2. **Service og slukket skærm:** `PlaybackService`, notifikation, låseskærm, lydfokus og headset.
3. **Links:** `LinkParser` med unit tests, Del-knap og “Paste link”.
4. **Playlister og livestreams:** Forrige, næste og overspringning af fejl.
5. **Hukommelse:** Seneste links og gemte positioner.
6. **Fejl og finpudsning:** Alle rækker i fejltabellen, R8 og en signeret release.

## Acceptkriterier

- [ ] Et link delt fra YouTube-appen giver lyd inden for 5 sekunder på wifi.
- [ ] Lyden spiller 60 minutter i træk med slukket skærm og uden oplader, både på wifi og mobildata.
- [ ] En video på over 8 timer spiller videre, efter at dens adresse er udløbet.
- [ ] En playliste med 10 videoer, hvor én er privat, spiller de 9 andre med slukket skærm.
- [ ] En livestream spiller 30 minutter og viser “Live”.
- [ ] Efter tvungen lukning midt i en video starter den højst 10 sekunder fra, hvor den slap.
- [ ] Et nyt link under afspilning tager over, og det gamle kan genoptages fra listen.
- [ ] Et opkald sætter lyden på pause, og den fortsætter bagefter.
- [ ] Flytilstand i 30 sekunder stopper ikke afspilningen permanent.
- [ ] Alle linktyper i tabellen er dækket af unit tests for `LinkParser`.
- [ ] Release-APK’en er under 10 MB og beder ikke om tilladelser under brug.
