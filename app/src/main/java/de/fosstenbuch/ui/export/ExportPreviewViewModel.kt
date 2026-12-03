package de.fosstenbuch.ui.export

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import de.fosstenbuch.R
import de.fosstenbuch.data.dao
import de.fosstenbuch.data.db
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Vorschau einer fertigen Exportdatei mit Speichern und Teilen. Die Argumente (Datei, MIME-Typ, zu markierende
 * Fahrten) kommen aus dem Bundle des Bildschirms; die offene Rückfrage liegt im [SavedStateHandle], damit sie
 * auch einen Prozess-Tod übersteht (z.B. während der Nutzer in der Ziel-App des Teilen-Dialogs ist).
 */
class ExportPreviewViewModel(private val app: Application, private val state: SavedStateHandle) : AndroidViewModel(app) {

    val file = File(state.get<String>(ARG_PATH).orEmpty())
    val mime: String = state[ARG_MIME] ?: "application/pdf"
    val isPdf: Boolean get() = mime == "application/pdf"

    /**
     * Fahrten, die noch als exportiert markiert werden sollen (leer = keine, z.B. bei PDF): nach dem Speichern
     * sofort, nach dem Teilen auf Nachfrage – der Teilen-Dialog meldet nicht, ob wirklich etwas versendet wurde.
     */
    private var toMark: LongArray
        get() = state[KEY_TO_MARK] ?: state[ARG_MARK] ?: LongArray(0)
        set(value) {
            state[KEY_TO_MARK] = value
        }

    /** Fahrten, für die die Rückfrage "Als exportiert markieren?" gerade offen ist (leer = keine) */
    val pendingMark: StateFlow<LongArray> = state.getStateFlow(KEY_PENDING, LongArray(0))

    /** Kurze Meldung für den Bildschirm; er zeigt sie an und setzt sie wieder auf null */
    val message = MutableStateFlow<String?>(null)

    /** Zeilen der CSV-Ansicht (nur bei CSV; null = wird noch gelesen) */
    val csvLines = MutableStateFlow<List<String>?>(null)

    init {
        if (!isPdf) viewModelScope.launch {
            csvLines.value = withContext(Dispatchers.IO) {
                try {
                    CsvPreview.lines(CsvPreview.parse(file.readText()))
                } catch (e: Exception) {
                    listOf(app.getString(R.string.export_preview_failed, e.message.orEmpty()))
                }
            }
        }
    }

    /** Kopiert die Datei nach [uri] (aus "Speichern unter") und markiert danach die Fahrten */
    fun save(uri: Uri) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                val resolver = app.contentResolver
                // "wt" kürzt eine vorhandene Datei; nicht jeder Speicheranbieter kennt den Modus
                val out = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull() ?: resolver.openOutputStream(uri, "w")
                checkNotNull(out) { app.getString(R.string.export_save_no_target) }.use { o -> file.inputStream().use { it.copyTo(o) } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message.value = app.getString(R.string.export_save_failed, e.message.orEmpty())
            return@launch
        }
        val ids = toMark
        message.value = when {
            ids.isEmpty() -> app.getString(R.string.export_saved)
            mark(ids) -> app.resources.getQuantityString(R.plurals.export_saved_marked, ids.size, ids.size)
            else -> app.getString(R.string.export_mark_failed)
        }
    }

    /** Nach dem Öffnen des Teilen-Dialogs: Rückfrage vormerken, falls noch Fahrten zu markieren sind */
    fun shared() {
        val ids = toMark
        if (ids.isNotEmpty()) state[KEY_PENDING] = ids
    }

    /** Beantwortet die Rückfrage: bei [mark] die vorgemerkten Fahrten als exportiert markieren */
    fun answerMark(mark: Boolean) {
        val ids = pendingMark.value
        state[KEY_PENDING] = LongArray(0)
        if (!mark || ids.isEmpty()) return
        viewModelScope.launch {
            if (!mark(ids)) {
                state[KEY_PENDING] = ids // Rückfrage erneut zeigen, so lässt sich das Markieren nachholen
                message.value = app.getString(R.string.export_mark_failed)
            }
        }
    }

    /** Markiert [ids] als exportiert; true bei Erfolg */
    private suspend fun mark(ids: LongArray): Boolean =
        // NonCancellable: Verlässt der Nutzer direkt danach den Bildschirm, würde die Transaktion
        // sonst abgebrochen (Rollback) und die Fahrten blieben unmarkiert
        withContext(NonCancellable) {
            try {
                // In Blöcken, weil SQLite bis Android 11 max. 999 Parameter erlaubt
                app.db.withTransaction { ids.asList().chunked(500).forEach { app.dao.markExported(it) } }
                toMark = LongArray(0)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }

    companion object {
        /** Bundle-Schlüssel: Pfad der Exportdatei im Cache */
        const val ARG_PATH = "path"

        /** Bundle-Schlüssel: MIME-Typ der Datei */
        const val ARG_MIME = "mime"

        /** Bundle-Schlüssel: IDs der Fahrten, die nach dem Speichern/Teilen als exportiert markiert werden (LongArray) */
        const val ARG_MARK = "mark"

        private const val KEY_TO_MARK = "toMark"
        private const val KEY_PENDING = "pendingMark"
    }
}
