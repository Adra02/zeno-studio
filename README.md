# Studio separata (nome interno provvisorio)

App Android **nativa** (Kotlin + Jetpack Compose, niente WebView), separata da
ZENO. Design/posizionamento tipo Voloco Pro: nero piatto, pillola Lyrics/Wave,
timeline lane Voce 1-4 + Beat, catena 5 cerchi FX/Comp/EQ/Echo/Reverb,
record rosso tondo centrale, monitor cuffie a sinistra, chiave tonalità in
alto a destra. Nessun logo/testo Voloco copiato.

## Import da ZENO (limite vero)

ZENO 3.1.19 tiene i progetti privati:
`filesDir/zeno-data/projects/<id>/blocco-note.txt`, beat in
`filesDir/beat/<id>/` + preferenze `zeno-beat-<id>`. Android vieta a un'altra
app di leggerli: **import diretto automatico impossibile senza modificare
ZENO** (es. aggiungere in ZENO un pulsante "Apri in Studio" che condivide
testo+beat). Qui funziona:
- import zip con testo (.txt / blocco-note.txt) + beat audio;
- dentro il progetto: pulsanti Beat e Testo separati;
- ricezione da Condividi (SEND / SEND_MULTIPLE / VIEW zip).

## Registrazione e plugin (tutto manuale)

- Lead/doppie/sporche/armonia: 4 layer, registra lui sul layer scelto,
  punch-in dalla posizione, mute, FX on/off per layer, volume, elimina take,
  annulla take. Niente doppie/sporche automatiche.
- Effetti **solo sulla voce**, beat intatto (solo volume scelto da lui):
  Auto-Tune (YIN + pitch shift granulare, tonalità/scala/forza/retune),
  gate, saturazione, compressore, EQ 3 bande, de-esser, echo, riverbero.
  Preset semplici + slider manuali (il manuale vince sempre).
- Export WAV traccia completa e WAV solo voce (stem).

## Auto-Tune realtime e latenza (onesto)

- Monitor: AudioRecord `VOICE_PERFORMANCE` (API 29+) -> catena voce ->
  AudioTrack `PERFORMANCE_MODE_LOW_LATENCY`, buffer minimo, blocco 256.
- Latenza stimata mostrata in app (buffer + shifter ~1536 campioni quando
  Auto-Tune è on) + underrun reali. **Zero ritardo assoluto non esiste** e
  non viene dichiarato.
- Rubber Band LiveShifter scartato per il monitor: documentazione ufficiale
  dichiara 50 ms+ di ritardo proprio. aubio/JUCE non usati: YIN proprio.
  Oboe (Apache-2.0) resta il passo successivo se sul Mi 10 Pro il monitor
  Kotlin risulta in ritardo: serve NDK/CMake, qui non installati.
- **Gate**: latenza/CPU/dropout sul Xiaomi Mi 10 Pro di Alessandro sono
  UNKNOWN finché non misurati sul telefono vero con cuffie cablate.
  Se il ritardo si sente: bocciata, non pronta.

## Build locale (VM)

JDK 17 + SDK in `~/workspace/tools/mouse-toolchain/`, Gradle 8.9 in
`~/workspace/tools/gradle-8.9`. compileSdk 34 (SDK locale), minSdk 26,
solo arm64-v8a.
