# Report tecnico — Zeno REC + Zeno Start: account unico e sincronizzazione

**Ambito di questa consegna:** esclusivamente le due applicazioni Android. La versione PC Windows è stata fermata su richiesta e non è stata sviluppata, né è presente nel codice consegnato. Le funzioni PC citate nella richiesta precedente restano una nota per un eventuale lavoro futuro, da avviare solo con una nuova autorizzazione esplicita.

## 1. Risultato e stato reale

| Componente | Base analizzata | Versione nel codice consegnato | Stato |
|---|---:|---:|---|
| Zeno REC Android | 0.33 | 0.34.0 / versionCode 34 | sorgente aggiornato; build non verificata in questo ambiente |
| Zeno Start Android | 3.1.27 | 3.1.28 / versionCode 56 | sorgente aggiornato; build non verificata in questo ambiente |
| Backend Supabase | pacchetto di preparazione account/sync | nuova migrazione mobile | sorgente SQL e configurazione documentati; migrazione non eseguita su un progetto Supabase reale |
| Zeno PC Windows | fuori ambito | non incluso | rinviato |

Ho ispezionato i tre archivi ricevuti. REC e Start sono due applicazioni Android native distinte, con formati e percorsi locali differenti. Il terzo archivio era una bozza web/SQL minimale: ho riutilizzato solo le informazioni rilevanti all'account e alla sincronizzazione, non il suo prototipo PC.

**Trasparenza sulla compilazione:** in questo ambiente non sono disponibili Gradle, Android SDK/`android.jar` né `ANDROID_HOME`; è presente JDK 21. I due moduli sono configurati con target Java/Kotlin 17 e la guida consiglia JDK 17 con Gradle 8.9. Senza Gradle e Android SDK non ho potuto eseguire `assembleDebug`, i test Android completi o una prova su telefono. Non allego APK e non dichiaro una build riuscita. Le istruzioni locali per compilare e lanciare i test sono nella sezione 9.

Non ho usato credenziali reali, chiavi OAuth, token Supabase o dati personali. I file di configurazione contengono esclusivamente placeholder.

## 2. Architettura

### Identità e autenticazione

Le due app usano Supabase Auth come autorità unica dell'identità. **L'unico metodo di accesso disponibile è Google**: non esistono pulsanti, chiamate o provider alternativi nella schermata account. Entrambe avviano l'OAuth Google nel browser con PKCE S256; il ritorno avviene tramite deep link distinti:

- REC: `app.zeno.studio://auth-callback`
- Start: `app.sedici.rap://auth-callback`

La callback contiene il codice OAuth; l'app lo scambia con il verifier PKCE tramite l'endpoint Supabase `auth/v1/token?grant_type=pkce`. Access token e refresh token sono conservati cifrati con AES-GCM e chiave AndroidKeyStore; i file della sessione sono in `noBackupFilesDir` e non vengono inclusi nel backup Android. Il refresh non cancella la sessione per un semplice errore di rete: la rimuove solo dopo una risposta che indica refresh token non valido/scaduto (HTTP 400/401).

**L'identità comune è il Supabase `user.id`, non l'indirizzo e-mail.** Entrambe le app usano lo stesso unico provider Google: l'identità Google viene risolta dallo stesso progetto Supabase e produce lo stesso utente quando viene usato lo stesso account Google. Due account Google differenti restano utenti distinti anche se un profilo mostra informazioni simili.

### Dati condivisi e dati specifici di REC

Il modello sincronizzato separa due livelli:

1. **Livello comune REC/Start:** titolo, testo/lyrics, nome del beat e file beat.
2. **Livello REC indipendente:** snapshot del progetto REC, contenente le tracce vocali, le lane, i tagli, lo stato di mix e gli altri file già presenti nel formato REC. Il livello Start non crea una seconda copia autonoma della voce: per Start il suo snapshot è una rappresentazione di note e beat condivisi.

Questa divisione evita che un salvataggio del testo in Start sovrascriva le registrazioni e le impostazioni audio di REC. REC resta senza plugin, VST, Auto-Tune o correzione dell'intonazione.

### Adattatori locali

- REC mantiene `ProjectStore` e la struttura esistente in `filesDir/projects/<id>`.
- Start mantiene `FileProjectsRepository`, note, backup e beat nei percorsi già usati dall'app.
- `RecProjectSyncPort` e `StartProjectSyncPort` traducono questi modelli nel record comune senza sostituire i repository locali.
- L'apertura da Start verso REC passa l'ID canonico e l'ID utente solo quando Start è autenticata. REC verifica che l'utente connesso sia lo stesso prima di associare il progetto; un mismatch viene rifiutato, non trasformato silenziosamente in un collegamento ad altro account.

## 3. Modifiche apportate

### Zeno REC

- Aggiunta la voce Account/Sync nella schermata principale.
- Aggiunto accesso esclusivamente Google, sincronizzazione manuale e logout.
- Aggiunti callback OAuth, sessione cifrata e pianificazione WorkManager.
- Aggiunta la barriera `flushPendingWrites()` prima di creare uno snapshot, per non caricare dati mentre un autosalvataggio o checkpoint è ancora in coda.
- Aggiunta l'applicazione esplicita del testo cloud anche quando il testo remoto è vuoto, senza affidarsi alla protezione degli autosalvataggi locali.
- Aggiunta la gestione degli ID condivisi nel passaggio Start → REC.
- Conservate le funzioni preesistenti di registrazione, editing, mix ed export; non sono stati aggiunti effetti vocali o plugin.

### Zeno Start

- Aggiunta la voce Account/Sync nella schermata iniziale, senza mostrarla nel picker richiamato da REC.
- Aggiunti lo stesso flusso OAuth Google, sessione cifrata, sincronizzazione manuale e WorkManager.
- Aggiunti `ensureProject`, flush e aggiornamento indice per le importazioni remote.
- Il passaggio “Apri in Zeno REC” invia l'ID canonico condiviso quando l'utente ha effettuato l'accesso; se il progetto locale è associato a un altro account, il passaggio viene bloccato con un messaggio esplicito.
- Conservate le funzioni esistenti di note, beat, picker, condivisione e aggiornamento app.

### Motore comune

- Mappatura stabile `localId → syncId` separata per ogni `user.id`.
- Hash SHA-256 per beat e snapshot, ZIP deterministici, percorsi Storage basati su contenuto e operazioni idempotenti.
- Upload di file grandi in blocchi da 16 MiB con manifest, sotto il limite per-oggetto di Supabase Free; il download verifica gli hash dei blocchi e del file ricostruito.
- Coda persistente delle cancellazioni (tombstone), retry WorkManager con backoff esponenziale e vincolo di rete disponibile.
- I worker periodici non leggono uno snapshot mentre l'app è in foreground: la sincronizzazione manuale/foreground possiede i dati vivi.
- Copia locale degli snapshot in conflitto e versione immutabile cloud per recuperare il ramo non vincente.
- Marcatore locale degli hash dei rami già archiviati: un riavvio tra l'archiviazione del conflitto e il pull del ramo cloud non ricarica automaticamente il ramo perdente.
- Progetti associati a un altro utente vengono nascosti nella lista dell'account corrente; i progetti non ancora associati restano locali e possono essere reclamati al primo login.

## 4. Schema database e sicurezza RLS

La migrazione è `backend/supabase/migrations/202612260001_zeno_mobile_sync.sql`.

### Tabelle

| Tabella | Scopo | Campi essenziali |
|---|---|---|
| `zeno_projects` | Testa canonica corrente del progetto | `id`, `owner_id`, `title`, `shared_text`, `beat_name`, `beat_path`, `beat_sha256`, riferimenti snapshot REC/Start, `shared_hash`, `revision`, `is_deleted`, date |
| `zeno_project_versions` | Storico append-only, inclusi rami perdenti/conflitti | `owner_id`, `project_id`, `revision`, `base_revision`, `operation_id`, `device_id`, `source_app`, campi condivisi, percorsi/hash asset, `is_deleted`, `is_conflict` |
| `zeno_assets` | Riferimenti agli asset di una versione | `owner_id`, `project_id`, `version_id`, `kind`, `storage_path`, `mime_type`, `size_bytes`, `sha256` |
| `storage.objects` / bucket `zeno-private` | File privati | beat, snapshot REC e snapshot Start sotto il prefisso UID/progetto |

La tabella `zeno_projects` contiene la testa aggiornata; `zeno_project_versions` è lo storico immutabile. Il vincolo univoco `(owner_id, operation_id)` impedisce che il retry della stessa operazione crei una seconda revisione. Il vincolo `(project_id, revision)` impedisce due versioni con lo stesso numero di revisione per il progetto.

### RLS e scrittura

RLS viene abilitata su `zeno_projects`, `zeno_project_versions`, `zeno_assets` e `storage.objects`.

- Le tre tabelle applicative hanno policy `SELECT` per utenti autenticati con `auth.uid() = owner_id`.
- Le operazioni dirette `INSERT/UPDATE/DELETE` sulle tabelle sono revocate a `anon` e `authenticated`.
- Le scritture passano dalla RPC `zeno_commit_project_version`, `SECURITY DEFINER`, che rilegge `auth.uid()`, verifica la proprietà, controlla il percorso degli asset, serializza la testa del progetto con `FOR UPDATE`, registra una versione immutabile e aggiorna la testa se l'operazione non è una versione `conflict_only`.
- Il bucket `zeno-private` è privato. Le policy di `storage.objects` consentono SELECT/INSERT/UPDATE/DELETE solo quando il bucket è quello previsto e il primo segmento del percorso coincide con `auth.uid()`.
- La migrazione non inserisce una `service_role` key nei client.

La funzione `zeno_sha256` risolve lo schema reale in cui è installato `pgcrypto` e usa un `search_path` fisso; l'esecuzione della funzione helper è revocata ai ruoli client.

### Percorsi Storage e limiti

I percorsi sono strutturati come:

```text
<user_id>/<project_id>/shared/...
<user_id>/<project_id>/rec/...
<user_id>/<project_id>/start/...
```

La migrazione imposta il limite per oggetto del bucket a **50 MB (50.000.000 byte)**, allineato al limite massimo globale del piano Free verificato il 26 dicembre 2026. Il client usa blocchi da 16 MiB e un manifest per file superiori a un blocco; il limite applicativo per singolo asset è 1 GiB. Il piano Free comprende attualmente 1 GB di file Storage, 5 GB di egress non in cache e 5 GB di egress in cache, 500 MB di database e può mettere in pausa i progetti dopo una settimana di inattività. Queste quote sono condivise a livello organizzazione e possono cambiare: controllare sempre la pagina Pricing e il pannello Usage prima di sincronizzare archivi audio grandi. Il chunking evita il limite per-oggetto, ma **non** evita il limite complessivo di 1 GB Storage né quello di egress.

## 5. Migrazione dei progetti e prevenzione duplicati

### Dati locali esistenti

La sincronizzazione non converte o riscrive in massa le cartelle originali. Prima di leggere un progetto, REC attende la coda dei salvataggi/checkpoint; Start esegue il flush delle note e aggiorna il proprio indice. Al primo sync autenticato:

1. ogni progetto locale riceve un `syncId` UUID canonico stabile;
2. la relazione `localId → syncId` è memorizzata per `user.id`;
3. REC/Start leggono e caricano gli stessi ID nelle sincronizzazioni successive;
4. i file locali restano intatti; gli snapshot vengono creati separatamente per il trasferimento;
5. le ripetizioni usano hash e operation ID deterministici, perciò un timeout dopo il commit non duplica la versione.

Nel passaggio Start → REC, lo stesso `syncId` viene trasferito assieme allo stesso `user.id`; REC rifiuta l'associazione se l'account attivo non corrisponde.

### Cosa viene deduplicato e cosa no

- Lo stesso progetto con lo stesso `syncId` non viene importato due volte sullo stesso dispositivo.
- Lo stesso file con lo stesso contenuto riusa il percorso content-addressed basato su SHA-256.
- Il retry della stessa modifica usa lo stesso `operation_id`.
- **Non viene eseguito un merge automatico fra due progetti indipendenti solo perché hanno testo o audio uguali.** Due copie intenzionali possono avere contenuti identici; unirle per hash rischierebbe di cancellare un progetto. Per avere un unico progetto REC/Start, usare “Apri in Zeno REC” con lo stesso account attivo.
- Di conseguenza, se prima dell'aggiornamento esistevano già due copie locali indipendenti dello stesso lavoro (una dentro REC e una dentro Start), il software non può dimostrare con certezza che siano lo stesso progetto: inizialmente possono ricevere due `syncId` distinti. Il collegamento esplicito Start → REC con login comune evita duplicati nelle condivisioni successive; l'identificazione automatica delle vecchie coppie è lasciata a una futura procedura di associazione assistita, non viene simulata con un confronto di titolo/testo.

### Compatibilità con il vecchio schema preparatorio

La migrazione aggiunge i campi condivisi e copia, quando presenti, `lyrics → shared_text` e `deleted_at → is_deleted`; mantiene le vecchie colonne e le vecchie righe `zeno_assets`. Non cancella la tabella né il bucket storico `zeno-audio`.

**Limite:** gli oggetti già caricati nel vecchio bucket `zeno-audio` e i riferimenti asset storici non vengono trasferiti automaticamente in `zeno-private`. I progetti testuali e i metadati vengono preservati; per recuperare i vecchi beat caricati nel vecchio bucket occorre una migrazione manuale/export-import degli oggetti e l'aggiornamento dei relativi riferimenti. La procedura automatica consegnata riguarda soprattutto i dati locali delle due app e i nuovi upload.

## 6. Conflitti offline, retry e cancellazioni

### Strategia

- Il client confronta hash delle lane locali e cloud con l'ultima revisione confermata.
- Testo/titolo/beat condivisi e snapshot REC sono confrontati separatamente.
- Se vengono rilevate modifiche concorrenti sulla stessa lane, il client salva una copia locale completa e carica una versione cloud `is_conflict=true` senza spostare la testa canonica (`conflict_only`). Il ramo cloud corrente viene poi applicato al progetto attivo.
- Se le modifiche sono su lane indipendenti, il commit aggiorna solo la lane interessata e conserva le altre dalla testa letta sotto lock.
- Se due richieste arrivano contemporaneamente senza che i client abbiano già rilevato il conflitto, la RPC le serializza con `FOR UPDATE`: l'ultima operazione accettata sulla testa diventa quella corrente, mentre le revisioni precedenti restano nello storico. In questo caso il criterio è l'ordine di serializzazione del server, non una fusione semantica dei contenuti.
- Gli hash dei rami perdenti già archiviati sono memorizzati localmente: dopo un crash il client non li ripubblica come modifiche nuove; recupera la testa cloud.
- Per la cancellazione viene salvato un tombstone locale. Rimane in coda finché il server conferma la versione; un tombstone remoto prevale su una copia locale non ancora sincronizzata.

### Limiti dei conflitti

Le versioni perdenti sono conservate nei record immutabili e negli archivi locali; **non è presente in questa consegna una schermata di cronologia/ripristino**. Per ora il recupero di una versione alternativa richiede estrarre l'archivio locale o scaricare la versione corrispondente dal backend. La risoluzione non esegue merge testuale intelligente.

La rimozione locale di un beat non è ancora distinta in ogni percorso da un beat mancante/non leggibile: il motore evita di interpretare l'assenza del file come comando di cancellazione cloud, così non elimina accidentalmente un beat valido. Un beat eliminato localmente può quindi essere ripristinato dal cloud al sync; la cancellazione esplicita dell'asset va completata in una revisione successiva con un tombstone dedicato.

## 7. Logout e separazione account

Al logout l'app elimina prima il file della sessione cifrata e la chiave AES AndroidKeyStore; la revoca remota è best-effort e non può impedire il logout locale. Non viene cancellato alcun dato cloud.

Per evitare mescolamenti:

- i progetti collegati a un altro `user.id` vengono nascosti dalla lista dell'account attivo;
- l'ID canonico resta associato al proprietario originario;
- un nuovo account non può reclamare un progetto già associato a un altro account;
- rientrando con il proprietario originale, la mappatura permette di riprendere la stessa identità cloud.

**Precisazione importante:** la consegna rimuove sessione/token e nasconde i progetti dell'account; non elimina fisicamente le cartelle locali dei progetti o gli archivi di conflitto al logout. Sono conservati per non perdere modifiche offline e vengono nascosti agli altri account. Quindi il requisito di cancellazione fisica di tutti i dati account dal dispositivo non è implementato: è stato privilegiato il recupero senza perdita. Per un dispositivo condiviso, usare account Android separati o cancellare i dati dell'app solo dopo aver verificato che tutto sia sincronizzato.

## 8. Configurazione passo per passo: Supabase Free e Google

Non inviare chiavi, secret OAuth o password in chat. Inseriscili solo nei rispettivi pannelli ufficiali e nei file locali esclusi da Git.

### A. Crea Supabase

1. Apri [Supabase](https://supabase.com/) e crea **un solo progetto** sul piano Free: entrambe le app devono usare la stessa istanza Supabase.
2. Scegli una regione adatta agli utenti (per l'uso in Italia, una regione UE disponibile).
3. Conserva la password DB in un password manager; non serve inserirla nelle app.
4. Dal progetto copia **Project URL** e la chiave client pubblica **anon** (o la publishable key supportata dal progetto).
5. Apri SQL Editor e incolla/esegui l'intero file `backend/supabase/migrations/202612260001_zeno_mobile_sync.sql`.
6. Controlla in Database → Tables che esistano `zeno_projects`, `zeno_project_versions`, `zeno_assets` e che RLS sia attiva. In Storage verifica che `zeno-private` sia privato.

### B. Configura Google OAuth (unico provider)

1. Apri [Google Cloud Console](https://console.cloud.google.com/) e seleziona o crea un progetto Google Cloud dedicato all'applicazione.
2. Apri Google Auth Platform → Branding e configura il nome app, l'e-mail di supporto e i contatti richiesti. Completa la configurazione dell'audience; se resta in modalità **Testing**, aggiungi gli account Google che useranno l'app come test user.
3. Apri Google Auth Platform → Clients → Create client (oppure APIs & Services → Credentials, secondo la vista del progetto) e crea un client OAuth di tipo **Web application**. Il flusso Android qui implementato apre il browser e usa Supabase come callback OAuth; non usa Google Sign-In SDK nativo.
4. In **Authorized redirect URIs** inserisci esattamente la callback mostrata nella pagina Authentication → Providers → Google di Supabase. Con il dominio predefinito è:

   ```text
   https://<PROJECT_REF>.supabase.co/auth/v1/callback
   ```

5. Crea il client, copia Client ID e Client Secret nel pannello Supabase → Authentication → Providers → Google e abilita Google.
6. Il Client Secret resta esclusivamente nel pannello Supabase. Non copiarlo in Android Studio, `local.properties`, `.env`, sorgenti o repository.

Guida ufficiale aggiornata: [Supabase Auth — Google](https://supabase.com/docs/guides/auth/social-sign-in/auth-google).

### C. Configura i redirect delle app

Nel dashboard Supabase → Authentication → URL Configuration (Additional Redirect URLs) aggiungi esattamente:

```text
app.zeno.studio://auth-callback
app.sedici.rap://auth-callback
```

I due URI devono corrispondere agli intent-filter dei manifest Android. La callback del provider Google resta quella HTTPS di Supabase; gli URI `app.*` sono il ritorno finale dal browser alle rispettive app.

Guida ufficiale: [Supabase Redirect URLs](https://supabase.com/docs/guides/auth/redirect-urls).

### D. Inserisci la configurazione locale

Nella cartella `rec/`, copia `local.properties.example` in `local.properties` e modifica:

```properties
SUPABASE_URL=https://<PROJECT_REF>.supabase.co
SUPABASE_ANON_KEY=<CHIAVE_ANON_O_PUBLISHABLE_PUBBLICA>
```

Ripeti separatamente nella cartella `start/`, inserendo **gli stessi valori identici** di URL e chiave pubblica in entrambe le app. Il file `.env.example` in radice è solo un promemoria/documentazione. I file `local.properties` sono esclusi dal controllo versione.

**Non inserire mai `service_role`, JWT di sessione, Client Secret Google o altri secret OAuth nei file Gradle, nel codice o in chat.** La chiave pubblica anon/publishable è una chiave client e resta subordinata alle policy RLS.

## 9. Compilazione e test

### Requisiti

- JDK 17
- Gradle 8.9
- Android SDK Platform 35 e Build Tools 35.0.0
- Android Studio compatibile con Android Gradle Plugin 8.7.3

### Build locale

Aprire `rec/` come progetto Gradle autonomo in Android Studio. Configurare il JDK Gradle su 17 e Gradle su 8.9, quindi eseguire:

```bash
gradle :app:testDebugUnitTest :app:assembleDebug --console=plain
```

Ripetere da `start/`. Per eseguire in sequenza test e build di entrambe le app si possono usare `scripts/build-and-test.sh` su Linux/macOS o `scripts/build-and-test.ps1` su Windows.

Percorsi APK attesi:

```text
rec/app/build/outputs/apk/debug/app-debug.apk
start/app/build/outputs/apk/debug/app-debug.apk
```

I repository di partenza non contenevano un Gradle Wrapper completo e il pacchetto non finge di includerne uno. Usare Gradle 8.9 installato oppure impostare la versione Gradle 8.9 tramite Android Studio. Le dipendenze Android Gradle Plugin e AndroidX vengono risolte da Maven durante la prima build, quindi è necessaria una connessione Internet.

### Verifiche manuali da eseguire su dispositivi

1. Installare REC e Start, conservando prima una copia dei dati locali.
2. Aprire Account in entrambe e accedere con lo stesso account Google e lo stesso utente Supabase.
3. In Start aprire un progetto e usare “Apri in Zeno REC”; verificare che REC apra il progetto già collegato, non una copia.
4. Modificare testo/titolo in Start e controllare il pull in REC.
5. Registrare una take in REC, sincronizzare, quindi verificare che la revisione REC sia conservata e che Start non alteri le lane audio.
6. Modificare lo stesso testo offline sui due dispositivi/app, riconnettere e verificare che la versione non vincente resti nello storico conflitti.
7. Eliminare un progetto mentre è offline, riconnettere e verificare la propagazione del tombstone senza resurrezione.
8. Disconnettere, accedere con un altro utente e verificare che i progetti del primo account non compaiano.
9. Tornare al primo utente e verificare che gli stessi ID cloud vengano riutilizzati.
10. In Supabase verificare le policy RLS con due utenti distinti e provare a leggere i progetti dell'altro utente: la query deve restituire zero righe.
11. Testare upload/download di beat e snapshot di dimensioni crescenti, compreso un file che richiede più blocchi.
12. Testare il solo OAuth Google su Android 26+ e versioni Android recenti, compresi browser diversi, annullamento della schermata login e ritorno via deep link.

## 10. Limiti e punti non dichiarati come completati

1. **Build non eseguita in questo ambiente.** Non erano presenti Gradle e Android SDK; il JDK disponibile era 21, ma senza Gradle e `android.jar` non è stato possibile verificare l'intera build. Nessun APK è stato prodotto o installato qui.
2. **Backend non collegato a un progetto reale.** SQL, RLS e RPC non sono stati eseguiti contro Supabase; OAuth non è stato provato perché non sono state fornite/messe credenziali (e non andavano condivise in chat).
3. **Firma APK.** Non sono incluse keystore o chiavi di firma. Una build debug non sostituisce un'app release già installata se il certificato di firma è diverso. Per aggiornare direttamente un'installazione esistente serve firmare con la stessa chiave release originale; se non è disponibile, una build debug richiederà disinstallazione e può comportare perdita dei dati locali se non esportati.
4. **Logout conservativo.** Token e chiave locale vengono rimossi; i file progetto e gli archivi conflitto restano su disco ma sono nascosti ad altri account per preservare le modifiche offline.
5. **Ripristino conflitti.** Le versioni alternative sono archiviate, ma non c'è ancora una UI per selezionarle/ripristinarle.
6. **Beat cancellato localmente.** L'assenza di un file non è ancora un comando di eliminazione cloud, per proteggere da file mancanti o non leggibili. La cancellazione esplicita del beat richiede una successiva revisione con tombstone asset.
7. **Vecchi asset remoti.** I file nel vecchio bucket `zeno-audio` non vengono spostati automaticamente nel nuovo `zeno-private`.
8. **Quote Free.** Il piano Free ha limiti complessivi di storage/egress; il chunking non li elimina. Alla data del 26 dicembre 2026 la pagina ufficiale indica 1 GB di file Storage, 5 GB di egress, 500 MB di database e pausa dei progetti dopo una settimana di inattività; la documentazione Storage indica un limite globale massimo di 50 MB per singolo file. Quote e regole possono cambiare: controllare il [pricing Supabase](https://supabase.com/pricing), i [limiti di upload](https://supabase.com/docs/guides/storage/uploads/file-limits) e la [pausa dei progetti Free](https://supabase.com/docs/guides/platform/free-project-pausing) prima di mettere in produzione.
9. **Identità Google.** L'identità condivisa è il `user.id` Supabase ottenuto dall'identità Google. Le app devono usare lo stesso account Google; e-mail simili o diverse non sostituiscono il controllo dell'ID utente Supabase.
10. **Compatibilità dati e deduplica legacy.** Non ho potuto testare il comportamento su tutti i progetti reali, specialmente cartelle danneggiate, file beat non raggiungibili, memoria insufficiente o importazioni legacy anomale. Due copie locali indipendenti già esistenti in REC e Start non vengono fuse automaticamente: senza un ID condiviso pregresso non è possibile distinguerle con certezza da due progetti intenzionalmente separati. Occorre collegare la copia corretta tramite il passaggio Start → REC con lo stesso account; l'associazione assistita delle coppie legacy non è inclusa.

## 11. Checklist finale

- [x] Ambito limitato a REC e Start Android; PC escluso e rinviato.
- [x] Codice originale delle due app incluso integralmente nel pacchetto.
- [x] Funzioni audio REC conservate; nessun plugin/Auto-Tune introdotto.
- [x] Funzioni Start conservate; account aggiunto nella schermata iniziale.
- [x] Login esclusivamente Google con Supabase OAuth PKCE e deep link distinti.
- [x] Sessione cifrata AndroidKeyStore; logout locale elimina token e chiave.
- [x] Identità di progetto canonica, mapping per utente, idempotenza e hash per progetti associati.
- [ ] Associazione assistita delle copie REC/Start già duplicate prima della migrazione: non inclusa; non viene effettuata una fusione rischiosa basata soltanto sul contenuto.
- [x] Tabelle di versioni, RPC di commit, tombstone, Storage privato e policy RLS nella migrazione.
- [x] Istruzioni di compilazione e test locale per entrambe le app.
- [x] Configurazioni di esempio senza chiavi reali.
- [ ] Build Gradle/Compose completa e test unitari: da eseguire in CI/Android Studio.
- [ ] Esecuzione migrazione su progetto Supabase Free reale: da eseguire.
- [ ] OAuth Google end-to-end: da configurare e testare.
- [ ] Test su dispositivi Android reali e verifica di upgrade firmato: da eseguire.
- [ ] UI per ripristino versioni di conflitto e tombstone esplicito per cancellazione beat: non incluse.

---

## Riferimenti ufficiali

- [Supabase Auth — Google](https://supabase.com/docs/guides/auth/social-sign-in/auth-google)
- [Supabase Redirect URLs](https://supabase.com/docs/guides/auth/redirect-urls)
- [Supabase Storage access control](https://supabase.com/docs/guides/storage/security/access-control)
- [Supabase Postgres Extensions](https://supabase.com/docs/guides/database/extensions)
- [Supabase pricing](https://supabase.com/pricing)
- [Supabase Storage upload limits](https://supabase.com/docs/guides/storage/uploads/file-limits)
- [Supabase Free plan quotas and project pausing](https://supabase.com/pricing)
- [Supabase Free project pausing](https://supabase.com/docs/guides/platform/free-project-pausing)
