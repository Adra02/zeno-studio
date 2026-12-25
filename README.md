# Zeno Baby Studio

App Android **nativa** (Kotlin + Jetpack Compose, niente WebView), separata
da ZENO, **senza plugin e senza Auto-Tune** (decisione definitiva di
Alessandro, 2026-12-25). Design semplice tipo Voloco solo nel
posizionamento: barra Lyrics/Wave in alto, lane al centro, record rosso
tondo in basso. Nessun cerchio plugin, nessun effetto sulla voce.
Nessun account, nessuna rete.

## Cosa fa

- **Import automatico da ZENO**: in ZENO, "Apri in Studio" manda testo +
  beat (SEND_MULTIPLE mirato a `app.zeno.studio`); Studio crea il progetto
  e lo apre da solo, anche se era già aperta. Scelta progetto: pulsante Studio apre lista dentro ZENO, scelta lì, ritorno automatico testo+beat. Zip solo ripiego tecnico,
  pulsanti Beat/Testo separati, ricezione da Condividi.
- **Registrazione a pezzi (spezzata comoda)**: scheda **Pezzi** (aperta di
  default), testo diviso chiaro in pezzi toccabili — Barra / 4 barre /
  Sezione — con tempi sul beat e spunta ✓ sui pezzi fatti. Tocca un
  pezzo → conto 3·2·1 sempre → registra solo quel pezzo → si ferma da
  solo a fine pezzo (o Stop grande) → passa al prossimo da solo.
  **Ascolta** suona solo il pezzo, **Rifai** lo sostituisce pulito senza
  code vecchie, unione con micro-fade 5 ms: niente click/tagli strani.
  Senza testo: pezzi da ~8 s sul beat. Vale per Lead/Doppia/Sporche,
  tutto manuale.
- **Registrazione manuale** su 3 layer: Lead, Doppia, Sporche. Punch-in
  dalla posizione scelta sulla waveform, conto iniziale 3·2·1 (parte 3 s
  prima o silenzio contato a inizio traccia), take, annulla take,
  elimina take, mute per layer. Niente doppie/sporche automatiche.
- **Mix**: solo volume beat, volume layer, mute. Beat e voce mai
  processati.
- **Monitor cuffie cablate**: voce pulita a bassa latenza
  (AudioRecord `VOICE_PERFORMANCE` → AudioTrack low-latency, buffer
  minimi), solo con cuffie cablate/USB per evitare feedback e latenza
  Bluetooth. Latenza stimata e underrun mostrati in app: zero ritardo
  assoluto non esiste e non viene dichiarato.
- **Autosave**: testo, titolo, volumi, mute, monitor, conto salvati da
  soli (debounce + executor, mai sul main thread).
- **Export**: traccia completa e stem solo voce, in **MP3** (192 kbps,
  encoder jump3r, port Java di LAME, LGPL, con progresso) e **WAV**,
  in streaming su file, rispettando volumi/mute scelti.

## Fluidità (priorità assoluta, Xiaomi Mi 10 Pro)

- Niente lavoro pesante sul main thread: import/decode/merge/salvataggi
  su IO, export su Default con progresso, UI leggera.
- Loop audio senza allocazioni, decode beat senza boxing, picchi
  waveform precalcolati fuori UI, tick UI solo mentre suona/registra,
  stop non bloccanti (niente join in UI = niente ANR da lì).
- **UNKNOWN finché non provata sul telefono vero**: lag, ANR, dropout,
  latenza monitor reale, allineamento punch-in, velocità export MP3.
  Senza quella prova l'app **non è pronta** e non va consegnata come tale.

## Audit 0.8.0-prova (vc8)

Correzioni da audit severo sul codice: race take/import/progetto nuovo,
indietro durante caricamento, seek waveform, rifai allineato, vecchio
take muto mentre registri, monitor che si spegne se stacchi le cuffie,
beat WAV diretto, zip-bomb, undo sicuro, pezzi mai sovrapposti.
Verifica locale: logica pura compilata ed eseguita (harness), file
non-Compose compilati contro android.jar; Gradle/Compose e telefono
vero restano da verificare in CI/sul Mi 10 Pro.

## Build

GitHub Actions (`.github/workflows/android.yml`): unit test logica/MP3 +
APK debug. Locale VM: JDK 17 + SDK in `~/workspace/tools/mouse-toolchain/`,
Gradle 8.9 in `~/workspace/tools/gradle-8.9`, compileSdk 34, minSdk 26,
solo arm64-v8a. Blocco noto VM: il proxy egress resetta le connessioni
TLS Java verso dl.google.com/plugins.gradle.org, quindi Gradle non
risolve i plugin in locale (dettaglio nel report); in CI la rete è libera.
