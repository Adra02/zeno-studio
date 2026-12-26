# Zeno REC Android

App Android nativa Kotlin + Jetpack Compose. La versione di partenza è 0.33; questa consegna porta il codice a **0.34.0** per aggiungere account Zeno e sincronizzazione.

La registrazione, le tracce vocali, le lane, i tagli, undo/redo, i mix e gli export restano nel modello locale già esistente. Non sono stati aggiunti plugin audio, VST, Auto-Tune o correzione dell'intonazione.

## Build

- JDK 17
- Gradle 8.9
- Android SDK Platform 35 e Build Tools 35.0.0
- `minSdk 26`, `targetSdk 34`

Da questa cartella, con Gradle 8.9 disponibile nel PATH:

```bash
gradle :app:testDebugUnitTest :app:assembleDebug --console=plain
```

L'APK debug viene creato in `app/build/outputs/apk/debug/app-debug.apk`.

## Supabase

Copia `local.properties.example` in `local.properties` e compila `SUPABASE_URL` e `SUPABASE_ANON_KEY`. Il file locale è ignorato da Git. Usa soltanto la chiave pubblica anon/publishable; mai `service_role`.

Redirect OAuth: `app.zeno.studio://auth-callback`.
