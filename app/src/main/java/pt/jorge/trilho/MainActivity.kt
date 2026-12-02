package pt.jorge.trilho

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import pt.jorge.trilho.core.Navigator
import pt.jorge.trilho.core.Route
import pt.jorge.trilho.core.Track
import java.io.File

class MainActivity : Activity() {

    private lateinit var map: MapView
    private lateinit var tvNext: TextView
    private lateinit var tvInfo: TextView
    private lateinit var btStart: Button
    private lateinit var btMapType: Button

    private var drawnTrack: Track? = null
    private var drawnRoute: Route? = null
    private var line: Polyline? = null
    private val turnMarkers = mutableListOf<Marker>()
    private var posMarker: Marker? = null
    private var lastIconHeading = Double.NaN
    private var follow = true
    private var topo = false

    private val listener: () -> Unit = { refresh() }

    companion object {
        private const val REQ_OPEN = 10
        private const val REQ_PERM = 11
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val conf = Configuration.getInstance()
        conf.load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        conf.userAgentValue = packageName
        conf.osmdroidBasePath = File(cacheDir, "osmdroid")
        conf.osmdroidTileCache = File(cacheDir, "osmdroid/tiles")

        topo = getSharedPreferences("app", MODE_PRIVATE).getBoolean("topo", false)
        buildUi()

        if (!handleIntent(intent) && Nav.track == null && !Nav.loading && Nav.hasSaved(this)) {
            Nav.load(this, null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?): Boolean {
        if (i == null) return false
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri == null) return false
        i.action = null
        openGpx(uri)
        return true
    }

    // ------------------------------------------------------------------ ecrã

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        tvNext = TextView(this).apply {
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(Color.parseColor("#455A64"))
        }
        tvInfo = TextView(this).apply {
            textSize = 14f
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        root.addView(tvNext, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(tvInfo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        map = MapView(this).apply {
            setTileSource(if (topo) TileSourceFactory.OpenTopo else TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)
            controller.setZoom(7.0)
            controller.setCenter(GeoPoint(39.5, -8.0))
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_MOVE) follow = false
                false
            }
        }
        root.addView(map, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun button(text: String, action: () -> Unit): Button = Button(this).apply {
            this.text = text
            textSize = 13f
            isAllCaps = false
            setOnClickListener { action() }
            row.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        button("Menu") { pickGpx() }
        btStart = button("Iniciar") { toggleNav() }
        button("Onde estou?") { whereAmI() }
        button("Centrar") { center() }
        btMapType = button(if (topo) "Mapa" else "Topo") { toggleMapType() }
        root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
        Nav.addListener(listener)
        refresh()
    }

    override fun onPause() {
        Nav.removeListener(listener)
        map.onPause()
        super.onPause()
    }

    private fun refresh() {
        val tr = Nav.track
        if (tr !== drawnTrack) drawTrack(tr)
        val r = Nav.route
        if (r !== drawnRoute) drawTurns(r)

        val nav = Nav.navigator
        btStart.text = if (Nav.running) "Parar" else "Iniciar"
        btStart.isEnabled = Nav.route != null || Nav.running

        if (Nav.running && nav != null) {
            tvNext.text = nav.nextLine()
            val color = when {
                nav.state() == Navigator.State.OFF || nav.wrongWay() -> "#C62828"
                nav.state() == Navigator.State.ON -> "#2E7D32"
                nav.state() == Navigator.State.FINISHED -> "#1565C0"
                else -> "#455A64"
            }
            tvNext.setBackgroundColor(Color.parseColor(color))
            tvInfo.text = if (nav.state() == Navigator.State.ON || nav.state() == Navigator.State.FINISHED)
                "Feito ${Navigator.fmtShort(nav.progress())} de ${Navigator.fmtShort(nav.total())} · faltam ${Navigator.fmtShort(nav.total() - nav.progress())}"
            else Nav.track?.name ?: ""
        } else {
            tvNext.text = when {
                Nav.loading -> "A preparar o percurso…"
                Nav.route != null -> "Pronto. Carregue em Iniciar."
                else -> "Trilho em Voz"
            }
            tvNext.setBackgroundColor(Color.parseColor("#455A64"))
            tvInfo.text = Nav.info
        }

        drawPosition()
    }

    // ------------------------------------------------------------------ mapa

    private fun drawTrack(tr: Track?) {
        drawnTrack = tr
        map.overlays.clear()
        line = null
        posMarker = null
        turnMarkers.clear()
        drawnRoute = null
        if (tr == null) { map.invalidate(); return }

        val pts = ArrayList<GeoPoint>(tr.size())
        for (i in 0 until tr.size()) pts.add(GeoPoint(tr.lat[i], tr.lon[i]))
        val pl = Polyline(map).apply {
            setPoints(pts)
            outlinePaint.color = Color.parseColor("#D81B60")
            outlinePaint.strokeWidth = dp(5).toFloat()
            outlinePaint.alpha = 200
            infoWindow = null
        }
        map.overlays.add(pl)
        line = pl
        map.overlays.add(simpleMarker(pts.first(), R.drawable.dot_end).also { it.icon = ContextCompat.getDrawable(this, R.drawable.dot_start) })
        map.overlays.add(simpleMarker(pts.last(), R.drawable.dot_end))
        map.invalidate()
        map.post {
            try {
                map.zoomToBoundingBox(BoundingBox.fromGeoPoints(pts).increaseByScale(1.15f), false)
            } catch (_: Exception) {}
        }
    }

    private fun drawTurns(r: Route?) {
        drawnRoute = r
        turnMarkers.forEach { map.overlays.remove(it) }
        turnMarkers.clear()
        if (r != null) {
            for (e in r.events) {
                val m = simpleMarker(GeoPoint(e.lat, e.lon), R.drawable.dot_turn)
                turnMarkers.add(m)
                map.overlays.add(m)
            }
        }
        // a posição fica por cima
        posMarker?.let { map.overlays.remove(it); map.overlays.add(it) }
        map.invalidate()
    }

    private fun simpleMarker(p: GeoPoint, icon: Int): Marker = Marker(map).apply {
        position = p
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        this.icon = ContextCompat.getDrawable(this@MainActivity, icon)
        infoWindow = null
        setOnMarkerClickListener { _, _ -> true }
    }

    private fun drawPosition() {
        val la = Nav.lastLat
        val lo = Nav.lastLon
        if (!Nav.running || la.isNaN()) {
            posMarker?.let { map.overlays.remove(it); map.invalidate() }
            posMarker = null
            return
        }
        val p = GeoPoint(la, lo)
        val m = posMarker ?: simpleMarker(p, R.drawable.ic_pos_nodir).also {
            map.overlays.add(it)
            posMarker = it
            follow = true
            map.controller.setZoom(17.0)
        }
        m.position = p
        val hd = Nav.lastHeading
        if (!hd.isNaN() && (lastIconHeading.isNaN() || Math.abs(hd - lastIconHeading) > 5)) {
            m.icon = rotated(R.drawable.ic_pos, hd.toFloat())
            lastIconHeading = hd
        }
        if (follow) map.controller.animateTo(p)
        map.invalidate()
    }

    private fun rotated(res: Int, deg: Float): BitmapDrawable {
        val d = ContextCompat.getDrawable(this, res)!!
        val w = d.intrinsicWidth
        val h = d.intrinsicHeight
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, w, h)
        d.draw(Canvas(src))
        val m = Matrix().apply { postRotate(deg, w / 2f, h / 2f) }
        val out = Bitmap.createBitmap(src, 0, 0, w, h, m, true)
        return BitmapDrawable(resources, out)
    }

    private fun center() {
        follow = true
        val la = Nav.lastLat
        if (Nav.running && !la.isNaN()) {
            map.controller.animateTo(GeoPoint(la, Nav.lastLon))
        } else {
            val tr = Nav.track ?: return
            val pts = (0 until tr.size()).map { GeoPoint(tr.lat[it], tr.lon[it]) }
            map.zoomToBoundingBox(BoundingBox.fromGeoPoints(pts).increaseByScale(1.15f), true)
        }
    }

    private fun toggleMapType() {
        topo = !topo
        getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("topo", topo).apply()
        map.setTileSource(if (topo) TileSourceFactory.OpenTopo else TileSourceFactory.MAPNIK)
        btMapType.text = if (topo) "Mapa" else "Topo"
    }

    // ------------------------------------------------------------ ações

    private fun pickGpx() {
        val items = mutableListOf("Abrir um ficheiro GPX", "Velocidade da voz")
        if (Nav.track != null && !Nav.loading) items.add("Apagar o percurso e limpar a memória")
        AlertDialog.Builder(this)
            .setTitle(Nav.track?.name ?: "Trilho em Voz")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> openPicker()
                    1 -> chooseRate()
                    else -> confirmClear()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private var testTts: android.speech.tts.TextToSpeech? = null

    private fun chooseRate() {
        val cur = Nav.speechRate(this)
        var sel = Nav.rates.indexOfFirst { Math.abs(it - cur) < 0.01f }.let { if (it < 0) 2 else it }
        AlertDialog.Builder(this)
            .setTitle("Velocidade da voz")
            .setSingleChoiceItems(Nav.rateNames, sel) { _, which ->
                sel = which
                Nav.setSpeechRate(this, Nav.rates[which])
                testVoice(Nav.rates[which])
            }
            .setPositiveButton("OK", null)
            .show()
    }

    private fun testVoice(rate: Float) {
        val text = "Daqui a 50 metros, vire na próxima à direita."
        val t = testTts
        if (t != null) {
            t.stop(); t.setSpeechRate(rate)
            t.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "teste")
            return
        }
        testTts = android.speech.tts.TextToSpeech(this) { st ->
            val tt = testTts ?: return@TextToSpeech
            if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                tt.setLanguage(java.util.Locale("pt", "PT"))
                tt.setSpeechRate(rate)
                tt.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "teste")
            }
        }
    }

    override fun onDestroy() {
        testTts?.shutdown()
        testTts = null
        super.onDestroy()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setMessage("Apagar o percurso atual, os cruzamentos e o mapa guardados no telemóvel?")
            .setPositiveButton("Apagar") { _, _ ->
                if (Nav.running) startService(Intent(this, NavService::class.java).setAction(NavService.ACTION_STOP))
                Nav.clear(this)
                map.tileProvider.clearTileCache()
                map.controller.setZoom(7.0)
                map.controller.setCenter(GeoPoint(39.5, -8.0))
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun openPicker() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_OPEN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OPEN && resultCode == RESULT_OK) data?.data?.let { openGpx(it) }
    }

    private fun openGpx(uri: Uri) {
        if (Nav.running) startService(Intent(this, NavService::class.java).setAction(NavService.ACTION_STOP))
        Nav.lastLat = Double.NaN
        Nav.lastLon = Double.NaN
        Nav.load(this, uri)
    }

    private fun toggleNav() {
        if (Nav.running) {
            startService(Intent(this, NavService::class.java).setAction(NavService.ACTION_STOP))
            return
        }
        if (Nav.route == null) {
            Toast.makeText(this, "Abra primeiro um ficheiro GPX.", Toast.LENGTH_SHORT).show()
            return
        }
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), REQ_PERM)
            return
        }
        checkBatteryThenStart()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERM) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            AlertDialog.Builder(this)
                .setMessage("A app precisa da localização exata para o guiar no percurso.")
                .setPositiveButton("OK", null).show()
            return
        }
        checkBatteryThenStart()
    }

    private fun checkBatteryThenStart() {
        val pm = getSystemService(PowerManager::class.java)
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("askedBattery", false)) {
            prefs.edit().putBoolean("askedBattery", true).apply()
            AlertDialog.Builder(this)
                .setTitle("Bateria")
                .setMessage("Para a voz e o GPS continuarem com o ecrã desligado no bolso, a app não pode ser " +
                        "travada pela poupança de bateria. Na janela seguinte escolha \"Permitir\".\n\n" +
                        "No Xiaomi/Redmi, veja também: Definições > Apps > Trilho em Voz > Poupança de bateria > Sem restrições.")
                .setPositiveButton("Continuar") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {}
                    startNav()
                }
                .setNegativeButton("Agora não") { _, _ -> startNav() }
                .show()
            return
        }
        startNav()
    }

    private fun startNav() {
        ContextCompat.startForegroundService(this, Intent(this, NavService::class.java).setAction(NavService.ACTION_START))
        follow = true
    }

    private fun whereAmI() {
        if (Nav.running) {
            startService(Intent(this, NavService::class.java).setAction(NavService.ACTION_SUMMARY))
        } else {
            Toast.makeText(this, "Inicie a navegação primeiro.", Toast.LENGTH_SHORT).show()
        }
    }
}
