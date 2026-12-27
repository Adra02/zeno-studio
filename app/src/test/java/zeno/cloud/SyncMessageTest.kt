package zeno.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SyncMessageTest {

    @Test fun messaggiSempliciSenzaDettagliTecnici() {
        val casi = listOf(
            IllegalStateException("Upload Supabase HTTP 500: {\"error\":\"boom\"}"),
            IllegalStateException("Supabase HTTP 400: invalid beat storage path"),
            IllegalStateException("Download Supabase HTTP 503: upstream"),
            IllegalStateException(""),
        )
        for (e in casi) {
            val msg = friendlySyncError(e)
            assertFalse(msg, msg.contains("HTTP"))
            assertFalse(msg, msg.contains("Supabase"))
            assertFalse(msg, msg.contains("{"))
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
    }

    @Test fun hashCondivisoStabile() {
        // Same input the server hashes: title, US, text, US, beat name, US, beat hash.
        val input = listOf("Nuova traccia", "testo", "beat.mp3", "abc").joinToString("\u001F")
        assertEquals(SupabaseProjectSync.sha256(input), SupabaseProjectSync.sha256(input))
        assertEquals(64, SupabaseProjectSync.sha256(input).length)
    }
}
