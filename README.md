# Zeno REC

App Android **nativa** (Kotlin + Jetpack Compose, niente WebView), separata
da ZENO, **senza plugin e senza Auto-Tune** (decisione definitiva di
Alessandro, 2026-12-25). Design semplice tipo Voloco solo nel
posizionamento: barra Lyrics/Wave in alto, lane al centro, record rosso
tondo in basso. Nessun cerchio plugin, nessun effetto sulla voce.
Nessun account. Rete solo per l'aggiornamento automatico GitHub.

## Cosa fa

- **Import automatico da ZENO**: in ZENO, "Apri in Zeno REC" manda testo +
  beat (SEND_MULTIPLE mirato a `app.zeno.studio`); Studio crea il progetto
  e lo apre da solo, anche se era già aperta. Scelta progetto: pulsante Studio apre lista dentro ZENO, scelta lì, ritorno automatico testo+beat. Zip solo ripiego tecnico,
  pulsanti Beat/Testo separati, ricezione da Condividi.
- **Registrazione manuale spezzata**: timeline grande beat + Voce 1/Voce 2, muovi la linea al punto preciso, registra/stop/rifai tu senza aiuti.
  tutto manuale.
- **Registrazione manuale** su Voce 1, Voce 2 e voci aggiunte. Punch-in
  dalla posizione scelta sulla waveform, conto iniziale 3·2·1 in silenzio
  (beat e registrazione partono insieme a fine conto, dal punto scelto), take, annulla take,
  elimina take, mute per layer. Niente doppie/sporche automatiche.
- **Mix**: solo volume beat, volume layer, mute (anche beat), solo
  per voce. Beat e voce mai processati.
- **Lucchetto per voce** 🔒: bloccata non si tocca, non si elimina,
  non si registra sopra e non si sposta; zoom timeline libero in
  sicurezza. Stato salvato nel progetto, sblocca per modificare.
- **Monitor cuffie cablate**: voce pulita a bassa latenza
  (AudioRecord `MIC` sul microfono integrato del telefono → AudioTrack low-latency, buffer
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
beat WAV diretto, zip-bomb, undo sicuro, timeline manuale precisa.
Verifica locale: logica pura compilata ed eseguita (harness), file
non-Compose compilati contro android.jar; Gradle/Compose e telefono
vero restano da verificare in CI/sul Mi 10 Pro.

## Firma stabile 0.9.0-prova (vc9)

Debug e release firmati con `ci/debug.keystore`, la stessa chiave stabile
di ZENO (certificato SHA-256
`a91f75e6ddc445f5ee322d58fc8d4ce37e3010f7ef4ef73ec1e23715035b3c8f`).
La CI verifica il certificato con apksigner e fallisce se cambia.
Le build precedenti (chiave temporanea del runner GitHub) non si
aggiornano sopra: disinstallare la vecchia versione (allora Zeno Baby Studio) una sola
volta, poi gli aggiornamenti futuri si installano sopra senza perdere dati.

## Build

GitHub Actions (`.github/workflows/android.yml`): unit test logica/MP3 +
APK debug. Locale VM: JDK 17 + SDK in `~/workspace/tools/mouse-toolchain/`,
Gradle 8.9 in `~/workspace/tools/gradle-8.9`, compileSdk 34, minSdk 26,
solo arm64-v8a. Blocco noto VM: il proxy egress resetta le connessioni
TLS Java verso dl.google.com/plugins.gradle.org, quindi Gradle non
risolve i plugin in locale (dettaglio nel report); in CI la rete è libera.


0.10.0-prova: aggiornamento automatico GitHub, apre sul Testo, waveform voce sempre visibile/in diretta, Voce 1/Voce 2 + Aggiungi voce (max 8).

0.11.0-prova: niente Pezzi/Barra/4 barre/Sezione; timeline manuale
beat + Voce 1/Voce 2 scorribile al punto preciso, registra/stop/rifai tu.
0.12.0-prova: eliminata la barra rossa livello in registrazione;
waveform voce sempre visibile in lime, anche in diretta.

0.14.0-prova: testo importato scorribile e non modificabile, grande e chiaro.

0.15.0-prova: fix testo da ZENO perso (beat presente, placeholder vuoto): classificazione testo/beat separata, EXTRA_TEXT e testo.txt uniti tenendo la copia piu completa, lettura testo con secondo tentativo, import che fallisce a voce alta se il testo dichiarato non arriva, salvataggio vuoto che non azzera lyrics.txt, estrazione intent con ripieghi.

0.22.0-prova (vc22): audit maniacale completo. Import: reimportare lo
stesso progetto da ZENO ricarica editor/testo/beat a schermo, beat
senza estensione non scartato, primo beat vince, zip con .txt vuoto
non chiude la ricerca, accenti UTF-8/UTF-16/Windows-1252. Registra:
beat allo zero esatto del conto (flush silenzio accodato), take
silenzioso scartato senza sovrascrivere la voce buona, stop nel conto
= annullato, callback catturata (take mai nel progetto sbagliato),
checkpoint ogni 15 s con recupero dopo crash/chiamata, tetto 15 min,
focus audio (chiamata/altra app ferma e salva), cuffie staccate
fermano e salvano, background/schermo spento ferma e salva, schermo
acceso in play/record. Timeline: seek in play non rimbalza, pinch non
apre elimina-pezzo, segmenti/picchi in cache (fluidita'), tempi a
densita' vera, "Vai a questo pezzo", chips voci scorribili, rimuovi
voce vuota, solo per voce, mute beat, landscape compatto col record
sempre visibile, tocchi grandi e descrizioni accessibilita'.
Salvataggi: indietro aspetta il salvataggio vero (errore = resti con
messaggio), tmp unici, errori autosave visibili, memoria piena
controllata prima di registra/import/export/aggiornamento con errori
in italiano. Home: rinomina, lista vuota guidata, versione e
controllo aggiornamenti manuale; aggiornamento con progresso ed
errori visibili, CI pubblica anche studio.apk.sha256. Via inputLevel
(nessuna barra livello in nessuna forma). Le versioni 0.16-0.21 non
erano documentate in questo README.
Fix compilazione: setPreferredDevice stava sul Builder (non esiste,
la build non compilava), ora sull'AudioRecord costruito (API 28+).
Verifica 0.22: compilazione completa Kotlin 2.0.21 + plugin Compose
contro dipendenze vere 0 errori/0 warning (android-34 locale,
compileSdk 35 in CI), 26/26 unit test JVM eseguiti (MP3 vero incluso),
simulazione import testo+beat/punch/segmento/export OK. Gradle daemon
bloccato nella VM: APK vero solo da CI/telefono.

0.29.0-prova (vc29): integrazione selettiva revisione ChatGPT del
codice 0.26. Presi: WAV beat PCM 8/16/24/32-bit/float e multicanale,
limiti memoria decode, WAV voce rigoroso, scritture atomiche, pan per
voce, limiter morbido solo bus mix/export, clip dividi/duplica,
undo/redo con confini clip, duplicazione progetto, condivisione export
MP3/WAV via FileProvider limitato, import ZIP con testo extra, pause in
background e dispose audio. Scartati perché contrari alle decisioni:
rimozione updater/firma stabile/peressi, loop A-B/punch-out automatico,
wrapper Gradle non ufficiale e shim JAR. Package, firma, dati e
aggiornamento automatico restano quelli 0.26; testo vuoto non azzera
mai lyrics.txt. Niente plugin/Auto-Tune.

0.30.0-prova (vc30): in Timeline "Copia tutta Voce 1 → Voce 2"
(doppia completa allo stesso punto, conferma se Voce 2 è occupata,
annullabile); Esporta per FL Studio ZIP con stem WAV puliti e
allineati dall'inizio (beat stereo, voci mono stessa lunghezza),
testo e scheda BPM/tonalità; home con progetto recente in alto e
"Continua", gli altri progetti sotto senza doppione.

0.31.0-prova (vc31): cambio nome visibile in **Zeno REC** (icona/home,
manifest, messaggi aggiornamento/backup, scheda FL Studio). Package
`app.zeno.studio`, firma stabile e dati/progetti invariati: si aggiorna
sopra senza disinstallare. Backup nuovi con marker `zeno-rec-backup.txt`;
i backup vecchi (`zeno-baby-studio-backup.txt`) restano ripristinabili.

0.32.0-prova (vc32): nuova copertina/icona **Zeno REC** approvata da
Alessandro (Z argento + microfono, nero/lime, fatta da ChatGPT)
integrata come ic_launcher e ic_launcher_round in tutte le densità
(mdpi 48, hdpi 72, xhdpi 96, xxhdpi 144, xxxhdpi 192; round con
maschera circolare e leggero rientro per non tagliare l'onda).
Sorgente in `branding/zeno-rec-icon.png`. Package, firma stabile e
dati/progetti invariati: si aggiorna sopra senza disinstallare.

0.33.0-prova (vc33): barra bassa uniforme stile Zeno Start, lettere intere, REC distinto.
