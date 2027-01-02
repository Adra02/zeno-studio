# Zeno REC Android

App Android nativa Kotlin + Jetpack Compose. Versione corrente **0.40.0** (versionCode 40), con account Zeno e sincronizzazione.

La registrazione, le tracce vocali, le lane, i tagli, undo/redo, i mix e gli export restano nel modello locale già esistente. Non sono stati aggiunti plugin audio, VST, Auto-Tune o correzione dell'intonazione.

## Build

- JDK 17
- Gradle 8.9
- Android SDK Platform 35 e Build Tools 35.0.0
- `minSdk 26`, `targetSdk 34`

Da questa cartella, con Gradle 8.9 disponibile nel PATH:

```bash
gradle :app:testDebugUnitTest :app:assembleRelease --console=plain
```

La release viene creata in `app/build/outputs/apk/release/app-release.apk`.
La build universalizza `arm64-v8a` e `armeabi-v7a` nello stesso APK; non genera
split APK diversi. La build release è firmata dalla stessa chiave stabile
tracciata da CI, non usa una chiave debug o una rotazione della chiave esistente.

## Supabase

Copia `local.properties.example` in `local.properties` e compila `SUPABASE_URL` e `SUPABASE_ANON_KEY`. Il file locale è ignorato da Git. Usa soltanto la chiave pubblica anon/publishable; mai `service_role`.

Redirect OAuth: `app.zeno.studio://auth-callback`.
