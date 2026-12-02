package pt.jorge.trilho

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import pt.jorge.trilho.core.Geo
import pt.jorge.trilho.core.Navigator
import pt.jorge.trilho.core.Route
import pt.jorge.trilho.core.Track
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/** Estado partilhado entre o ecrã e o serviço de navegação. */
object Nav {
    @Volatile var track: Track? = null
    @Volatile var route: Route? = null
    @Volatile var navigator: Navigator? = null
    @Volatile var running = false
    @Volatile var loading = false
    @Volatile var info: String = "Abra um ficheiro GPX para começar."
    @Volatile var lastLat = Double.NaN
    @Volatile var lastLon = Double.NaN
    @Volatile var lastHeading = Double.NaN
    @Volatile var lastFixTime = 0L

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(l: () -> Unit) { synchronized(listeners) { listeners.add(l) } }
    fun removeListener(l: () -> Unit) { synchronized(listeners) { listeners.remove(l) } }

    fun changed() {
        main.post {
            val copy = synchronized(listeners) { listeners.toList() }
            copy.forEach { it() }
        }
    }

    private fun gpxFile(ctx: Context) = File(ctx.filesDir, "atual.gpx")
    private fun mapFile(ctx: Context) = File(ctx.filesDir, "cruzamentos.json")
    private fun mapHashFile(ctx: Context) = File(ctx.filesDir, "cruzamentos.hash")

    fun hasSaved(ctx: Context) = gpxFile(ctx).exists()

    /** Velocidade da voz (1.0 = normal do telemóvel). Por defeito um pouco mais lenta. */
    val rates = floatArrayOf(0.6f, 0.7f, 0.8f, 0.9f, 1.0f)
    val rateNames = arrayOf("Muito lenta", "Lenta", "Um pouco lenta", "Quase normal", "Normal")
    fun speechRate(ctx: Context): Float =
        ctx.getSharedPreferences("app", Context.MODE_PRIVATE).getFloat("rate", 0.8f)
    fun setSpeechRate(ctx: Context, r: Float) =
        ctx.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putFloat("rate", r).apply()

    /** Apaga o percurso atual, os cruzamentos guardados e o mapa guardado no telemóvel. */
    fun clear(ctx: Context) {
        val app = ctx.applicationContext
        track = null
        route = null
        navigator = null
        lastLat = Double.NaN
        lastLon = Double.NaN
        lastHeading = Double.NaN
        gpxFile(app).delete()
        mapFile(app).delete()
        mapHashFile(app).delete()
        File(app.cacheDir, "osmdroid").deleteRecursively()
        info = "Percurso apagado. Abra um ficheiro GPX para começar."
        changed()
    }

    /** Carrega um GPX novo (de um Uri) ou o último guardado (uri = null). Corre numa thread própria. */
    fun load(ctx: Context, uri: Uri?) {
        if (loading) return
        loading = true
        info = "A abrir o percurso…"
        changed()
        val app = ctx.applicationContext
        Thread {
            try {
                val bytes: ByteArray = if (uri != null) {
                    app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw Exception("Não foi possível ler o ficheiro.")
                } else gpxFile(app).readBytes()

                val tr = Track.parseGpx(ByteArrayInputStream(bytes))
                if (uri != null) gpxFile(app).writeBytes(bytes)
                track = tr
                route = null
                navigator = null
                info = "A procurar os cruzamentos no mapa…"
                changed()

                val hash = sha(bytes)
                var junctions: List<Route.JunctionIn>? = null
                var mapNote = ""
                try {
                    val json = if (mapFile(app).exists() && mapHashFile(app).exists()
                        && mapHashFile(app).readText() == hash) {
                        mapFile(app).readText()
                    } else {
                        val j = Overpass.fetch(tr)
                        mapFile(app).writeText(j)
                        mapHashFile(app).writeText(hash)
                        j
                    }
                    junctions = Overpass.junctions(json)
                } catch (e: Exception) {
                    mapNote = "\nSem dados dos cruzamentos (${e.message}). As viragens são calculadas só pela forma do trilho."
                }
                val r = Route(tr, junctions)
                route = r
                val subidas = r.climbs.count { it.up() }
                val descidas = r.climbs.size - subidas
                info = buildString {
                    append(tr.name).append("\n")
                    append(Navigator.fmtShort(r.length())).append(" · ")
                    append(r.events.size).append(" indicações · ")
                    append(r.junctions.size).append(" cruzamentos")
                    if (tr.hasEle) append(" · ").append(subidas).append(" subidas, ").append(descidas).append(" descidas")
                    else append(" · sem altitudes")
                    append(mapNote)
                }
            } catch (e: Exception) {
                info = "Erro ao abrir o percurso: ${e.message}"
            } finally {
                loading = false
                changed()
            }
        }.start()
    }

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }
}

/** Caminhos do OpenStreetMap à volta do percurso, para saber onde há cruzamentos. */
object Overpass {
    private val servers = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
    )

    fun fetch(tr: Track): String {
        // pontos do percurso a cada ~60 m para o filtro "around"
        val pts = StringBuilder()
        var lastD = -1e9
        for (i in 0 until tr.size()) {
            if (tr.cum[i] - lastD >= 60 || i == tr.size() - 1) {
                if (pts.isNotEmpty()) pts.append(',')
                pts.append("%.6f,%.6f".format(java.util.Locale.ROOT, tr.lat[i], tr.lon[i]))
                lastD = tr.cum[i]
            }
        }
        val q = "[out:json][timeout:90];way(around:30,$pts)[\"highway\"];(._;>;);out skel qt;"
        var last: Exception? = null
        for (s in servers) {
            try {
                val c = URL(s).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 20000
                c.readTimeout = 120000
                c.doOutput = true
                c.setRequestProperty("User-Agent", "TrilhoEmVoz/1.0 (Android)")
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use { it.write(("data=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
                val code = c.responseCode
                if (code != 200) throw Exception("servidor respondeu $code")
                val txt = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                if (!txt.trimStart().startsWith("{")) throw Exception("resposta inválida")
                return txt
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("sem resposta")
    }

    /** Nós onde se juntam 3 ou mais caminhos, com um ponto ~15 m ao longo de cada saída. */
    fun junctions(json: String): List<Route.JunctionIn> {
        val els = JSONObject(json).getJSONArray("elements")
        val lat = HashMap<Long, Double>()
        val lon = HashMap<Long, Double>()
        val ways = ArrayList<LongArray>()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            when (e.optString("type")) {
                "node" -> { val id = e.getLong("id"); lat[id] = e.getDouble("lat"); lon[id] = e.getDouble("lon") }
                "way" -> {
                    val ns = e.optJSONArray("nodes") ?: continue
                    ways.add(LongArray(ns.length()) { ns.getLong(it) })
                }
            }
        }
        val neighbours = HashMap<Long, MutableSet<Long>>()
        for (w in ways) for (k in w.indices) {
            val set = neighbours.getOrPut(w[k]) { HashSet() }
            if (k > 0 && w[k - 1] != w[k]) set.add(w[k - 1])
            if (k < w.size - 1 && w[k + 1] != w[k]) set.add(w[k + 1])
        }
        val junctionIds = neighbours.filter { it.value.size >= 3 }.keys
        val branches = HashMap<Long, MutableList<DoubleArray>>()
        for (w in ways) for (k in w.indices) {
            val id = w[k]
            if (id !in junctionIds) continue
            val la0 = lat[id] ?: continue
            val lo0 = lon[id] ?: continue
            for (dir in intArrayOf(-1, 1)) {
                var j = k + dir
                var end: DoubleArray? = null
                while (j in w.indices) {
                    val la = lat[w[j]]; val lo = lon[w[j]]
                    if (la != null && lo != null) {
                        end = doubleArrayOf(la, lo)
                        if (Geo.dist(la0, lo0, la, lo) >= 15) break
                    }
                    j += dir
                }
                if (end != null) branches.getOrPut(id) { ArrayList() }.add(end)
            }
        }
        val out = ArrayList<Route.JunctionIn>()
        for ((id, b) in branches) {
            if (b.size < 3) continue
            out.add(Route.JunctionIn(lat[id]!!, lon[id]!!, b))
        }
        return out
    }
}
