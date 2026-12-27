package zeno.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMessageTest {

    @Test fun messaggiSempliciSenzaDettagliTecnici() {
        val casi = listOf(
            IllegalStateException("Upload Supabase HTTP 500: {\"error\":\"boom\"}"),
            IllegalStateException("Supabase HTTP 400: invalid beat storage path"),
            IllegalStateException("Download Supabase HTTP 503: upstream"),
            IllegalStateException("Upload Supabase HTTP 409: {\"error\":\"Duplicate\"}"),
            IllegalStateException("Upload Supabase HTTP 400: {\"error\":\"InvalidMimeType\"}"),
            IllegalStateException(
                "Upload Supabase HTTP 400: {\"statusCode\":\"403\"," +
                    "\"message\":\"new row violates row-level security policy\"}",
            ),
            IllegalStateException(""),
        )
        for (e in casi) {
            val msg = friendlySyncError(e)
            assertFalse(msg, msg.contains("HTTP"))
            assertFalse(msg, msg.contains("Supabase"))
            assertFalse(msg, msg.contains("{"))
            assertFalse(msg, msg.contains("row-level"))
        }
    }

    @Test fun causeNoteDetteInItalianoSemplice() {
        assertEquals(
            "Accedi di nuovo con Google.",
            friendlySyncError(IllegalStateException("Supabase HTTP 401: jwt expired")),
        )
        assertEquals(
            "Nessuna connessione: riprova quando internet torna.",
            friendlySyncError(IllegalStateException("Unable to resolve host x.supabase.co")),
        )
        assertEquals(
            "Un file manca nel cloud. Il testo è salvo sul telefono.",
            friendlySyncError(MissingStorageObjectException("u/p/shared/beat-x.bin")),
        )
        // The 0.37 screenshot causes must no longer collapse into the generic line.
        assertEquals(
            "Era già nel cloud: controllo e riprovo da solo.",
            friendlySyncError(IllegalStateException("Upload Supabase HTTP 409: Duplicate")),
        )
        assertEquals(
            "Il cloud non dà il permesso di salvare questo progetto.",
            friendlySyncError(
                IllegalStateException(
                    "Upload Supabase HTTP 400: new row violates row-level security policy",
                ),
            ),
        )
        assertEquals(
            "Il cloud non accetta questo tipo di file: riprovo in un altro modo.",
            friendlySyncError(IllegalStateException("Upload Supabase HTTP 400: InvalidMimeType")),
        )
        assertEquals(
            "Un file è troppo grande per il cloud gratuito.",
            friendlySyncError(IllegalStateException("File troppo grande per la quota di sincronizzazione supportata.")),
        )
        assertEquals(
            "Troppe richieste al cloud: riprovo da solo tra poco.",
            friendlySyncError(IllegalStateException("Supabase HTTP 429: rate limit")),
        )
    }

    @Test fun classificazioneERetryPerProgetto() {
        assertEquals(
            SyncErrorKind.DUPLICATE,
            classifySyncError(IllegalStateException("Supabase HTTP 409: Duplicate")),
        )
        // RLS denial arrives as HTTP 400 with a 403 body: permission, not auth.
        assertEquals(
            SyncErrorKind.PERMISSION,
            classifySyncError(
                IllegalStateException(
                    "Upload Supabase HTTP 400: {\"statusCode\":\"403\"," +
                        "\"message\":\"new row violates row-level security policy\"}",
                ),
            ),
        )
        assertEquals(
            SyncErrorKind.VALIDATION,
            classifySyncError(IllegalStateException("Supabase HTTP 400: invalid snapshot storage path")),
        )
        assertEquals(3, syncProjectMaxAttempts(IllegalStateException("Upload Supabase HTTP 409: Duplicate")))
        assertEquals(3, syncProjectMaxAttempts(IllegalStateException("Supabase HTTP 503: upstream")))
        assertEquals(2, syncProjectMaxAttempts(IllegalStateException("Supabase HTTP 400: invalid beat storage path")))
        assertEquals(1, syncProjectMaxAttempts(IllegalStateException("Supabase HTTP 413: Payload too large")))
        assertEquals(1, syncProjectMaxAttempts(IllegalStateException("Supabase HTTP 401: jwt expired")))
        // PostgREST auth errors carry a PGRST code: still auth, not validation.
        assertEquals(
            SyncErrorKind.AUTH,
            classifySyncError(IllegalStateException("Supabase HTTP 401: {\"code\":\"PGRST301\"}")),
        )
    }

    @Test fun puntatoreFuoriPrefissoNonAvvelenaIlCommit() {
        val prefix = "user-1/project-1/shared/"
        assertEquals(
            "user-1/project-1/shared/beat-abc.bin" to "abc",
            sanitizedStoragePointer("user-1/project-1/shared/beat-abc.bin", "abc", prefix),
        )
        // Legacy/foreign pointer: send nothing, the server keeps the head lane.
        assertEquals(null to null, sanitizedStoragePointer("vecchio/beat.bin", "abc", prefix))
        assertEquals(null to null, sanitizedStoragePointer("user-1/project-1/rec/snapshot-abc.zip", "abc", prefix))
        assertEquals(null to null, sanitizedStoragePointer(null, "abc", prefix))
    }

    @Test fun fallbackMimeEPathContentAddressed() {
        assertEquals(
            listOf("application/zip", "application/octet-stream"),
            storageMimeFallbacks("application/zip"),
        )
        assertEquals(
            listOf("application/octet-stream", "application/zip"),
            storageMimeFallbacks("application/octet-stream"),
        )
        assertTrue(isContentAddressedPath("u/p/rec/snapshot-abc123.zip", "abc123"))
        assertFalse(isContentAddressedPath("u/p/rec/snapshot-abc123.zip", "altro"))
        assertFalse(isContentAddressedPath("u/p/rec/snapshot-abc123.zip", ""))
    }

    @Test fun esitoParzialeVerdeEAmbraNonTuttoRosso() {
        // Screenshot 0.37: 0 salvati, 2 aggiornati, copia di sicurezza, 1 in attesa.
        val lines = syncResultLines(
            uploaded = 0, downloaded = 2, conflicts = 1, tombstones = 0,
            infoMessages = emptyList(),
            warningMessages = listOf(
                "“Nuova traccia” non è ancora salvato nel cloud. Sul telefono è salvo. " +
                    "Era già nel cloud: controllo e riprovo da solo.",
            ),
        )
        assertEquals(SyncSeverity.SUCCESS, lines[0].severity)
        assertTrue(lines[0].text, lines[0].text.startsWith("Fatto: 0 salvati nel cloud, 2 aggiornati."))
        assertTrue(lines[0].text, lines[0].text.contains("Copia di sicurezza conservata"))
        assertTrue(lines[0].text, lines[0].text.contains("Riprovo da solo tra poco."))
        assertEquals(SyncSeverity.WARNING, lines[1].severity)
        assertEquals(SyncSeverity.WARNING, syncLinesSeverity(lines))
    }

    @Test fun esitoCompletoVerdeESingolare() {
        val lines = syncResultLines(1, 1, 0, 0, listOf("Beat di “X” rimesso nel cloud."), emptyList())
        assertEquals("Fatto: 1 salvato nel cloud, 1 aggiornato.", lines[0].text)
        assertTrue(lines.all { it.severity == SyncSeverity.SUCCESS })
        assertEquals(SyncSeverity.SUCCESS, syncLinesSeverity(lines))
        val idle = syncResultLines(0, 0, 0, 0, emptyList(), emptyList())
        assertEquals("Fatto: tutto già aggiornato.", idle[0].text)
        assertEquals(SyncSeverity.SUCCESS, idle[0].severity)
    }

    @Test fun esitoSoloAvvisiAmbra() {
        val lines = syncResultLines(0, 0, 0, 0, emptyList(), listOf("“X” non è ancora salvato nel cloud."))
        assertEquals(SyncSeverity.WARNING, lines[0].severity)
        assertEquals(SyncSeverity.WARNING, syncLinesSeverity(lines))
    }

    @Test fun hashCondivisoStabile() {
        // Same input the server hashes: title, US, text, US, beat name, US, beat hash.
        val input = listOf("Nuova traccia", "testo", "beat.mp3", "abc").joinToString("")
        assertEquals(SupabaseProjectSync.sha256(input), SupabaseProjectSync.sha256(input))
        assertEquals(64, SupabaseProjectSync.sha256(input).length)
    }
}
