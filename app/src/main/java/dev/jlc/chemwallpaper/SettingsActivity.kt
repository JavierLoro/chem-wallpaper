package dev.jlc.chemwallpaper

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class SettingsActivity : Activity() {

    private companion object {
        const val REQ_PICK_IMAGE = 1001
    }

    private var bgStatus: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val prefs = Prefs.get(this)
        val radioCircles = findViewById<RadioButton>(R.id.radioCircles)
        val radioBonds = findViewById<RadioButton>(R.id.radioBonds)
        val switchDrag = findViewById<Switch>(R.id.switchDragReacts)
        val btnApply = findViewById<Button>(R.id.btnApply)

        // Estado inicial desde preferencias
        val bonds = prefs.getString(Prefs.KEY_STYLE, Prefs.STYLE_CIRCLES) ==
                Prefs.STYLE_BONDS
        radioBonds.isChecked = bonds
        radioCircles.isChecked = !bonds
        switchDrag.isChecked = prefs.getBoolean(Prefs.KEY_DRAG_REACTS, true)

        // Guardar al cambiar (el servicio escucha y aplica en vivo,
        // incluida la preview del selector de wallpapers)
        radioCircles.setOnCheckedChangeListener { _, checked ->
            if (checked) prefs.edit()
                .putString(Prefs.KEY_STYLE, Prefs.STYLE_CIRCLES).apply()
        }
        radioBonds.setOnCheckedChangeListener { _, checked ->
            if (checked) prefs.edit()
                .putString(Prefs.KEY_STYLE, Prefs.STYLE_BONDS).apply()
        }
        switchDrag.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.KEY_DRAG_REACTS, checked).apply()
        }

        // ── Imagen de fondo ─────────────────────────────────────────
        bgStatus = findViewById(R.id.txtBgStatus)
        updateBgStatus()

        findViewById<Button>(R.id.btnPickBg).setOnClickListener {
            // SAF: no necesitamos permisos de almacenamiento en el manifiesto.
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/*")
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            try {
                startActivityForResult(pick, REQ_PICK_IMAGE)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.bg_pick_error, Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.btnClearBg).setOnClickListener { setBackground(null) }

        // Lanza el flujo del sistema: preview del wallpaper + botón "Establecer"
        btnApply.setOnClickListener {
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                .putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(this, ChemWallpaperService::class.java)
                )
            try {
                startActivity(intent)
            } catch (_: Exception) {
                // Algún fabricante sin el chooser directo: abrir el selector genérico
                try {
                    startActivity(
                        Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
                    )
                } catch (_: Exception) {
                    Toast.makeText(
                        this, R.string.apply_error, Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    @Deprecated("startActivityForResult: no hay AndroidX en el proyecto")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            // Sin esto la URI deja de valer al reiniciar el móvil.
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.bg_no_persist, Toast.LENGTH_LONG).show()
        }
        setBackground(uri.toString())
    }

    /** Guarda la imagen elegida (o null para volver al color) y suelta la anterior. */
    private fun setBackground(uri: String?) {
        val prefs = Prefs.get(this)
        val previous = prefs.getString(Prefs.KEY_BG_IMAGE, null)
        if (previous != null && previous != uri) {
            // Los permisos persistentes se acumulan y tienen tope por app.
            try {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(previous), Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { /* ya no lo teníamos */ }
        }
        prefs.edit().apply {
            if (uri == null) remove(Prefs.KEY_BG_IMAGE)
            else putString(Prefs.KEY_BG_IMAGE, uri)
        }.apply()
        updateBgStatus()
    }

    private fun updateBgStatus() {
        val uri = Prefs.get(this).getString(Prefs.KEY_BG_IMAGE, null)
        bgStatus?.text = when {
            uri == null -> getString(R.string.setting_bg_none)
            else -> {
                val name = displayName(Uri.parse(uri))
                if (name != null) getString(R.string.setting_bg_selected, name)
                else getString(R.string.setting_bg_selected_generic)
            }
        }
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    } catch (_: Exception) { null }
}
