package de.fosstenbuch.ui.export

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.MenuProvider
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import de.fosstenbuch.R
import de.fosstenbuch.databinding.FragmentExportPreviewBinding
import de.fosstenbuch.ui.common.collect
import de.fosstenbuch.ui.common.launch
import de.fosstenbuch.ui.common.shareFile
import de.fosstenbuch.ui.common.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/**
 * Vorschau der fertigen Exportdatei, bevor sie gespeichert oder geteilt wird: PDF seitenweise
 * (blättern, zoomen), CSV als Tabelle. Oben rechts "Speichern" (Android-Dialog "Speichern unter") und "Teilen".
 */
class ExportPreviewFragment : Fragment(R.layout.fragment_export_preview) {

    private val vm: ExportPreviewViewModel by viewModels()

    private var binding: FragmentExportPreviewBinding? = null
    private var pages: PdfPages? = null

    /** Die offene Rückfrage "Als exportiert markieren?" – nur, um sie nicht doppelt zu zeigen */
    private var markDialog: Dialog? = null

    /** "Speichern unter" mit dem MIME-Typ der Datei (steht erst zur Laufzeit fest, daher hier statt im Konstruktor) */
    private val saveAs = registerForActivityResult(object : ActivityResultContracts.CreateDocument("application/octet-stream") {
        override fun createIntent(context: Context, input: String): Intent = super.createIntent(context, input).setType(vm.mime)
    }) { uri -> if (uri != null) vm.save(uri) }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentExportPreviewBinding.bind(view)
        binding = b

        requireActivity().addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, inflater: MenuInflater) = inflater.inflate(R.menu.export_preview, menu)

            override fun onMenuItemSelected(item: MenuItem): Boolean {
                when (item.itemId) {
                    R.id.action_save -> if (checkFile()) saveAs.launch(vm.file.name)
                    R.id.action_share -> if (checkFile()) {
                        requireContext().shareFile(vm.file, vm.mime, getString(R.string.export_share_title))
                        vm.shared()
                    }
                    else -> return false
                }
                return true
            }
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)

        if (!vm.file.exists()) {
            showError(b, getString(R.string.export_file_missing))
        } else if (vm.isPdf) {
            showPdf(b)
        } else {
            collect(vm.csvLines) { lines -> if (lines != null) showCsv(b, lines) }
        }

        collect(vm.message) { text ->
            if (text == null) return@collect
            vm.message.value = null
            toast(text)
        }

        // Die Rückfrage hängt am Zustand im ViewModel, nicht am Dialog: Wird die Activity neu erzeugt,
        // während der Nutzer in der Ziel-App ist (Drehen, Dunkelmodus, Prozess-Tod), erscheint sie wieder
        collect(vm.pendingMark) { ids ->
            if (ids.isEmpty() || markDialog?.isShowing == true) return@collect
            markDialog = MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.export_mark_title)
                .setMessage(resources.getQuantityString(R.plurals.export_mark_message, ids.size, ids.size))
                .setPositiveButton(R.string.export_mark_yes) { _, _ -> vm.answerMark(true) }
                .setNegativeButton(R.string.export_mark_no) { _, _ -> vm.answerMark(false) }
                .setOnCancelListener { vm.answerMark(false) } // Zurück-Taste oder Tippen daneben = Nein
                .show()
        }
    }

    /** Der Cache kann geleert worden sein (Systemeinstellungen, Speichermangel) */
    private fun checkFile(): Boolean = vm.file.exists().also { if (!it) toast(R.string.export_file_missing) }

    private fun showPdf(b: FragmentExportPreviewBinding) {
        b.pdfView.onPageChanged = { page, count -> b.textPage.text = getString(R.string.export_preview_page, page + 1, count) }
        launch {
            var opened: PdfPages? = null
            try {
                // Über die lokale Variable: Endet die Ansicht während des Öffnens, wird im finally geschlossen
                withContext(Dispatchers.IO) { opened = PdfPages.open(vm.file) }
                val p = checkNotNull(opened)
                opened = null
                pages = p
                b.pdfView.setDocument(p, viewLifecycleOwner.lifecycleScope)
                b.pdfView.isVisible = true
                b.textPage.isVisible = p.sizes.isNotEmpty()
                b.progress.isVisible = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(b, getString(R.string.export_preview_failed, e.message.orEmpty()))
            } finally {
                opened?.close()
            }
        }
    }

    private fun showCsv(b: FragmentExportPreviewBinding, lines: List<String>) {
        val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        val paint = Paint().apply {
            typeface = Typeface.MONOSPACE
            textSize = size
        }
        // Feste Breite für die längste Zeile: Die Liste scrollt senkrecht, der HorizontalScrollView waagerecht
        val longest = lines.maxOfOrNull { it.length } ?: 0
        val padding = b.csvLines.paddingLeft + b.csvLines.paddingRight
        b.csvLines.updateLayoutParams<ViewGroup.LayoutParams> {
            width = maxOf(ceil(paint.measureText("0") * longest).toInt() + padding, b.csvScroll.width)
        }
        b.csvLines.layoutManager = LinearLayoutManager(requireContext())
        b.csvLines.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = lines.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(
                TextView(parent.context).apply {
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
                    setTextIsSelectable(false)
                    isSingleLine = true
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            ) {}

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                (holder.itemView as TextView).text = lines[position]
            }
        }
        b.csvScroll.isVisible = true
        b.progress.isVisible = false
    }

    private fun showError(b: FragmentExportPreviewBinding, text: String) {
        b.progress.isVisible = false
        b.pdfView.isVisible = false
        b.csvScroll.isVisible = false
        b.textPage.isVisible = false
        b.textError.text = text
        b.textError.isVisible = true
    }

    override fun onDestroyView() {
        binding?.pdfView?.release()
        binding = null
        pages?.close()
        pages = null
        // Nur das Fenster schließen (löst keinen Abbruch aus): Die Rückfrage bleibt offen und
        // wird von der neuen Ansicht erneut gezeigt
        markDialog?.dismiss()
        markDialog = null
        super.onDestroyView()
    }
}
