# Configurazione gratuita Google + Supabase (Zeno Start e Zeno REC)

Accesso nelle app: SOLO Google. Niente GitHub, niente password nelle app.

1. Supabase (gratis): crea UN progetto Free (regione UE). Copia Project URL e chiave pubblica anon/publishable. Mai service_role nelle app.
2. SQL Editor Supabase: esegui backend/supabase/migrations/202612260001_zeno_mobile_sync.sql (in questo ZIP, cartella docs/backend). Verifica tabelle zeno_projects, zeno_project_versions, zeno_assets con RLS attiva e bucket privato zeno-private.
3. Google Cloud Console: progetto dedicato, Google Auth Platform (Branding + Audience; se Testing aggiungi il tuo account Google come test user). Crea client OAuth tipo Web application. Redirect URI autorizzato: https://<PROJECT_REF>.supabase.co/auth/v1/callback (quello mostrato in Supabase Authentication > Providers > Google).
4. Supabase Authentication > Providers > Google: incolla Client ID e Client Secret Google SOLO li', abilita Google. Il secret non va in codice, chat o GitHub.
5. Supabase Authentication > URL Configuration > Additional Redirect URLs, aggiungi esattamente:
   app.zeno.studio://auth-callback
   app.sedici.rap://auth-callback
6. GitHub, in ENTRAMBI i repo (Adra02/sedici e Adra02/zeno-studio): Settings > Secrets and variables > Actions > Variables, crea SUPABASE_URL e SUPABASE_ANON_KEY con gli stessi valori (URL + chiave pubblica). Il workflow li passa alla build. In locale: copia local.properties.example in local.properties con gli stessi valori (mai committarlo).
7. Limiti Free da ricordare: circa 1 GB file totali, 50 MB per singolo file (le app caricano a blocchi), pausa progetto dopo circa 7 giorni senza attivita'. Beat e voci WAV riempiono presto lo spazio.
8. Prova: stesso account Google in entrambe le app, crea/modifica progetto in Zeno Start, sincronizza, apri Zeno REC e verifica testo+beat; poi registra in REC, sincronizza e verifica che Start non tocchi le voci. Logout pulito in entrambe.
