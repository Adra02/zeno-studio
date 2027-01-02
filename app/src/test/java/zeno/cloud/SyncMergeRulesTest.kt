package zeno.cloud

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Merge rules (local 0.37.0 + Claude 0.36.1/3.1.31): empty cloud shell,
 * unpaired storage pointers, local-beat clearing and held-branch re-keying.
 * Pure decisions only: no Android, network or Supabase involved.
 */
class SyncMergeRulesTest {

    @Test fun nullServerNonDiventanoStringaNull() {
        assertEquals("", cleanNullableSyncText(null))
        assertEquals("", cleanNullableSyncText("null"))
        assertEquals("", cleanNullableSyncText("  "))
        assertEquals("testo", cleanNullableSyncText(" testo "))
    }

    @Test fun puntatoreSpaiatoNormalizzatoPerRpc() {
        assertEquals("u/p/shared/beat-a.bin" to "abc", pairedStoragePointer("u/p/shared/beat-a.bin", "abc"))
        // The RPC rejects path-without-hash and hash-without-path alike.
        assertEquals(null to null, pairedStoragePointer("u/p/shared/beat-a.bin", null))
        assertEquals(null to null, pairedStoragePointer(null, "abc"))
        assertEquals(null to null, pairedStoragePointer("", "abc"))
        assertEquals(null to null, pairedStoragePointer("u/p/shared/beat-a.bin", " "))
        assertEquals(null to null, pairedStoragePointer(null, null))
    }

    @Test fun cloudVuotoSenzaBaseNonEConflitto() {
        // Claude base case: blank text, no beat pointer.
        assertTrue(isEmptyRemoteWithoutBase(false, "", null, null, "local", false))
        assertTrue(isEmptyRemoteWithoutBase(false, "  ", null, "abc", null, false))
        // Extended: beat object disappeared from Storage.
        assertTrue(isEmptyRemoteWithoutBase(false, "", "u/p/shared/beat-a.bin", "abc", "local", true))
        // Extended: cloud beat byte-identical to the local beat.
        assertTrue(isEmptyRemoteWithoutBase(false, "", "u/p/shared/beat-a.bin", "abc", "abc", false))
        // Real competing content stays a conflict.
        assertFalse(isEmptyRemoteWithoutBase(false, "testo cloud", null, null, "local", false))
        assertFalse(isEmptyRemoteWithoutBase(false, "", "u/p/shared/beat-a.bin", "abc", "local", false))
        assertFalse(isEmptyRemoteWithoutBase(false, "", "u/p/shared/beat-a.bin", "abc", null, false))
        // With an acknowledged base the normal lane comparison decides.
        assertFalse(isEmptyRemoteWithoutBase(true, "", null, null, "local", false))
    }

    @Test fun beatLocaleCancellatoSoloSeCloudSenzaBeat() {
        assertTrue(shouldClearLocalBeat(null, "", null))
        assertTrue(shouldClearLocalBeat(null, "  ", null))
        // Pointer missing but beat expected: local bytes are the repair copy.
        assertFalse(shouldClearLocalBeat(null, "beat.mp3", null))
        assertFalse(shouldClearLocalBeat(null, "", "abc"))
        assertFalse(shouldClearLocalBeat("u/p/shared/beat-a.bin", "", null))
    }

    @Test fun puntatoreNullConHashRichiedeRiparazione() {
        assertTrue(storagePointerNeedsRepair(null, "abc", false))
        assertTrue(storagePointerNeedsRepair("u/p/shared/beat-a.bin", "abc", false))
        assertFalse(storagePointerNeedsRepair("u/p/shared/beat-a.bin", "abc", true))
        assertFalse(storagePointerNeedsRepair(null, null, false))
        assertFalse(storagePointerNeedsRepair("u/p/shared/beat-a.bin", null, false))
    }

    @Test fun hashHeldRichiavatoDopoApplyAntiPromozione() {
        val winnerHash = SupabaseProjectSync.sha256(
            listOf("Titolo", "testo cloud", "beat.mp3", "winnerbeat").joinToString("\u001F")
        )
        val heldBefore = SupabaseProjectSync.sha256(
            listOf("Titolo locale", "testo locale", "beat-locale.mp3", "heldbeat").joinToString("\u001F")
        )
        // Winner applied, held beat preserved (cloud object missing): the
        // held key must follow the post-apply local hash, not the old one.
        val rekeyed = rekeyedHeldSharedHash(
            priorHeldHash = heldBefore,
            preApplyLocalHash = heldBefore,
            appliedRemote = true,
            preservedBeatHash = "heldbeat",
            remoteTitle = "Titolo",
            remoteText = "testo cloud",
            remoteBeatName = "beat.mp3",
            effectiveSharedHash = winnerHash,
        )
        assertEquals(
            SupabaseProjectSync.sha256(
                listOf("Titolo", "testo cloud", "beat.mp3", "heldbeat").joinToString("\u001F")
            ),
            rekeyed,
        )
        // Beat applied/cleared/identical: nothing held remains locally.
        assertNull(
            rekeyedHeldSharedHash(heldBefore, heldBefore, true, null, "Titolo", "testo cloud", "beat.mp3", winnerHash)
        )
        assertNull(
            rekeyedHeldSharedHash(heldBefore, heldBefore, true, "winnerbeat", "Titolo", "testo cloud", "beat.mp3", winnerHash)
        )
        // No apply happened: the held key stays as it was.
        assertEquals(
            heldBefore,
            rekeyedHeldSharedHash(heldBefore, heldBefore, false, null, "Titolo", "testo cloud", "beat.mp3", winnerHash),
        )
        // A fresh edit (hash no longer the held one) is not held back.
        assertNull(
            rekeyedHeldSharedHash(heldBefore, "hash-nuova-modifica", true, "heldbeat", "Titolo", "testo cloud", "beat.mp3", winnerHash)
        )
        assertNull(
            rekeyedHeldSharedHash(null, heldBefore, true, "heldbeat", "Titolo", "testo cloud", "beat.mp3", winnerHash)
        )
    }

    @Test fun hashHeldSnapshotAntiPromozione() {
        assertEquals("held", rekeyedHeldSnapshotHash("held", "held", snapshotApplied = false, effectiveSnapshotHash = "winner"))
        assertNull(rekeyedHeldSnapshotHash("held", "held", snapshotApplied = true, effectiveSnapshotHash = "winner"))
        assertNull(rekeyedHeldSnapshotHash("held", "held", snapshotApplied = false, effectiveSnapshotHash = "held"))
        assertNull(rekeyedHeldSnapshotHash("held", "nuova-modifica", snapshotApplied = false, effectiveSnapshotHash = "winner"))
        assertNull(rekeyedHeldSnapshotHash(null, "held", snapshotApplied = false, effectiveSnapshotHash = "winner"))
    }
}
