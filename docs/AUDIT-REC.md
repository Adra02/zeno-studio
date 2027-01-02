# Audit REC 15-45 - stato implementazione

| Punto | Stato | Evidenza | Limite telefono |
|---|---|---|---|
| 15 Offset/latency | Fatto | `Logic.compensatedRecordingStartFrame`, offset UI/merge take | Calibrazione reale deve essere confermata sul dispositivo |
| 16 Beat/count-in | Fatto parziale | flush/pre-roll AudioTrack e conto al deadline | AudioTrack Bluetooth può avere latenze maggiori |
| 17 Calibrazione | Fatto parziale | slider compensazione + avviso Bluetooth/cuffie | Nessun loopback automatico affidabile sul telefono |
| 18 Testo per revisione | Fatto | merge per ID/revisione; intent preferisce TESTO esplicito | Senza revisione parte di vecchie app, confronto conservativo |
| 19 Conferma Beat/Testo | In parte | logica `shouldConfirmReplacement` | La UI deve confermare sulle scelte interattive |
| 20 Scroll/tap timeline | Fatto | slop/touch, gesto singolo | Dopo drag non viene emesso tap |
| 21 Selezione no snap | Fatto | tolleranza 200 ms | Inizio clip resta vicino ma non agganciato |
| 22 Isteresi segmenti | Fatto | soglia entra/esce e silenzio minimo | Segnale rumoroso può richiedere calibrazione |
| 23 Dialoghi piccoli | Fatto in parte | LazyColumn/scroll e fonti esistenti | Alcuni dialoghi dipendono dal layout Android |
| 24 TalkBack | Fatto in parte | semantiche pulsanti/tempo | Verifica reale TalkBack mancante |
| 25 beat.pcm copie | Fatto | copie progetto eliminano cache PCM | Decodifica cache ricostruita dal beat |
| 26 Take lunghi | Fatto parziale | checkpoint ogni 15 s, nessun limite 15 min, stop in background | FGS notificato non ancora dichiarato; memoria verifica hardware |
| 27 Copie UI/etichette | Fatto in parte | etichette Beat, REC, errore memoria | Revisione UX finale |
| 28 Chiave Supabase | Fatto | BuildConfig da `local.properties`/env, solo pubblica | Non contiene secret |
| 29 401 | Fatto parziale | 401 refresh elimina solo refresh non valido; sessione valida resta | Corpo 401 server-specifico |
| 30 CI variabili | Fatto | CI rifiuta URL/key placeholder e build release | Variabili GitHub obbligatorie |
| 31 Null server | Fatto | pulizia `null`/NULL/blank | Compatibilita vecchi head |
| 32 Sync durante scrittura | Fatto in parte | flush autosave/checkpoint e worker skip foreground | Corsa editor elevata solo su snapshot finale |
| 33 Cancellazione sicura | Fatto | backup cestino prima di cancellare | Backup locale privato può essere pieno |
| 34 Avviso/cestino | Fatto in parte | warning UI progetto e backup cestino | Avviso voce singola già dialogo |
| 35 Conflitti ripristinabili | Fatto | ZIP locale noBackup/hash | Nessuna UI dedicata al cestino dei conflitti |
| 36 Sync modificati | Fatto | hash/revision/operation id | Controllo reale server |
| 37 Spazio cloud | Fatto parziale | messaggi quota/manca spazio | Nessun totale Supabase generale esposto |
| 38 Import Start per ID | Fatto | `SYNC_ID`/identità locale | Start deve condividere la stessa userId |
| 39 Import offline | Fatto | import locale, messaggio correzione | ShareProvider deve consentire URI al telefono |
| 40 Modalità selettore | Fatto | `SCEGLI_PROGETTO_PER_STUDIO` | Richiede ZENO aggiornato |
| 41 Fluidità/stato | Fatto in parte | autosave, checklist home lazy | Verifica frame su hardware reale |
| 42 ABI | Fatto | arm64-v8a + armeabi-v7a nello stesso APK | APK più grande |
| 43 Firma release | Fatto | release firma con chiave stabile ci/debug.keystore | Chiave resta da repository; non cambiare |
| 44 Rischio chiave | Fatto documentazione | solo a chiave non segreta? | La chiave è pubblica nel repo: nessun segreto/nota privata |
| 45 Nota sviluppatori | Fatto | README/CI/Audit | Developer e Play Console devono verificare il certificato |
