package br.tv.fire

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class Channel(val name: String, val group: String, val url: String)

class MainActivity : Activity() {

    // Fontes das listas (GitHub). A principal é o iptv-org (o 2º endereço é reserva);
    // as extras só acrescentam canais que a principal não tem (ex.: Pluto TV).
    private val mainSources = listOf(
        "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/br.m3u",
        "https://iptv-org.github.io/iptv/countries/br.m3u"
    )
    private val extraSources = listOf(
        "https://raw.githubusercontent.com/brito219/iptv-brasil/main/brasil.m3u"
    )

    // CNN Brasil: usadas se a lista não puder ser baixada e como fontes reserva uma da outra
    private val cnnFallbacks = listOf(
        Channel("CNN Brasil (1080p)", "News", "https://d25usgadhphvwi.cloudfront.net/hls/main.m3u8"),
        Channel("CNN Brasil (720p)", "News", "https://cdn-6.nxplay.com.br/CNN_BRASIL/index.m3u8")
    )

    private lateinit var panel: View
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var banner: TextView
    private lateinit var playerView: PlayerView
    private lateinit var adapter: ArrayAdapter<String>
    private var player: ExoPlayer? = null
    private val channels = mutableListOf<Channel>()
    private val names = mutableListOf<String>()
    private val handler = Handler(Looper.getMainLooper())

    private var current: Channel? = null
    private var cnnCandidates: List<Channel> = cnnFallbacks
    private var generation = 0
    @Volatile private var mainChannel: Channel? = null
    private var loadedOnce = false
    private var retry = 0
    private var restartPending = false
    private var lastPos = -1L
    private var lastProgressAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        panel = findViewById(R.id.panel)
        list = findViewById(R.id.list)
        status = findViewById(R.id.status)
        banner = findViewById(R.id.banner)
        playerView = findViewById(R.id.player)
        playerView.keepScreenOn = true

        adapter = ArrayAdapter(this, R.layout.item_channel, names)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> play(channels[pos]) }
        // Segurar OK num canal da lista o define como canal principal
        list.setOnItemLongClickListener { _, _, pos, _ -> setMain(channels[pos]); true }
        mainChannel = loadMain()

        player = ExoPlayer.Builder(this).build().also { p ->
            p.setWakeMode(C.WAKE_MODE_NETWORK)
            playerView.player = p
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) = scheduleRestart()

                override fun onPlaybackStateChanged(state: Int) {
                    when (state) {
                        Player.STATE_READY -> retry = 0
                        Player.STATE_ENDED -> scheduleRestart()
                    }
                }

                // Qualquer tentativa de pausar é revertida na hora
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady && current != null) p.playWhenReady = true
                }
            })
        }

        // Inicia imediatamente na CNN (sem esperar a verificação da lista inteira)
        // Abre direto no canal principal escolhido (padrão: CNN Brasil)
        play(mainChannel ?: cnnFallbacks.first())
        loadChannels()
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    // ---------- Canal principal (escolhido pelo usuário) ----------

    private fun loadMain(): Channel? {
        val sp = getSharedPreferences("tv", MODE_PRIVATE)
        val url = sp.getString("main_url", null) ?: return null
        return Channel(sp.getString("main_name", null) ?: "Canal principal", "", url)
    }

    // O canal marcado com ★: o escolhido pelo usuário ou, sem escolha (ou se for CNN), a CNN Brasil
    private fun mainUrl(): String =
        mainChannel?.takeIf { !isCnn(it) }?.url ?: cnnCandidates.first().url

    private fun display(ch: Channel) = if (ch.url == mainUrl()) "★ ${ch.name}" else ch.name

    private fun syncNames() {
        names.clear()
        channels.mapTo(names) { display(it) }
        adapter.notifyDataSetChanged()
    }

    private fun setMain(ch: Channel) {
        mainChannel = ch
        getSharedPreferences("tv", MODE_PRIVATE).edit()
            .putString("main_name", ch.name).putString("main_url", ch.url).apply()
        channels.removeAll { it.url == ch.url }
        channels.add(0, ch)
        syncNames()
        list.setSelection(0)
        Toast.makeText(this, "★ ${ch.name} agora é o canal principal", Toast.LENGTH_LONG).show()
    }

    // Topo da lista: o principal primeiro; depois CNN e GloboNews (se não forem o principal)
    private fun buildTop(cnn: List<Channel>, globoNews: List<Channel>, all: List<Channel>): List<Channel> {
        val defaults = listOf(cnn.first()) + globoNews
        val saved = mainChannel
        if (saved == null || isCnn(saved)) return defaults
        val fresh = all.firstOrNull { it.url == saved.url } ?: saved
        return listOf(fresh) + defaults.filter { it.url != saved.url }
    }

    private val cnnRegex = Regex("cnn\\s*brasil", RegexOption.IGNORE_CASE)
    private fun isCnn(ch: Channel) = cnnRegex.containsMatchIn(ch.name)

    private fun isGloboNews(ch: Channel) =
        ch.name.replace(" ", "").contains("globonews", ignoreCase = true)

    private fun download(url: String): List<Channel> = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        c.inputStream.bufferedReader().use { parse(it.readText()) }
    } catch (e: Exception) { emptyList() }

    private fun fetchAll(): List<Channel> {
        val main = mainSources.asSequence().map { download(it) }.firstOrNull { it.isNotEmpty() }
            ?: emptyList()
        val extra = extraSources.flatMap { download(it) }
        return (main + extra).distinctBy { it.url }
    }

    // Baixa a lista, mantém CNN em 1º e GloboNews em 2º e verifica o resto.
    // Repete sozinho a cada 6h (2 min se falhar) sem mexer no canal que está tocando.
    private fun loadChannels() {
        val gen = ++generation
        Thread {
            val all = fetchAll()
            if (all.isEmpty()) {
                runOnUiThread { if (gen == generation) status.text = "Sem acesso à lista; nova tentativa em 2 min" }
                handler.postDelayed({ loadChannels() }, RETRY_LIST_MS)
                return@Thread
            }
            handler.postDelayed({ loadChannels() }, REFRESH_MS)
            val isFirst = !loadedOnce
            loadedOnce = true

            // 1080p primeiro; as fontes de reserva (fixas) entram no fim da fila de failover
            val cnn = (all.filter { isCnn(it) }.sortedByDescending { it.name.contains("1080") } + cnnFallbacks)
                .distinctBy { it.url }
            val globoNews = all.filter { isGloboNews(it) }.take(1)
            val rest = all.filterNot { isCnn(it) || isGloboNews(it) }

            runOnUiThread {
                if (gen != generation) return@runOnUiThread
                cnnCandidates = cnn
                if (isFirst) {
                    val top = buildTop(cnn, globoNews, all)
                    channels.clear()
                    channels.addAll(top)
                    syncNames()
                    // Só troca se a fonte for diferente da que já está tocando (evita reiniciar)
                    if (current?.url != top.first().url) play(top.first()) else current = top.first()
                }
            }

            val total = rest.size
            val done = AtomicInteger(0)
            val verified = java.util.Collections.synchronizedSet(HashSet<String>())

            // Ao terminar, remonta a lista na ordem original: CNN, GloboNews, demais ativos
            val finish = {
                runOnUiThread {
                    if (gen == generation) {
                        val top = buildTop(cnn, globoNews, all)
                        val topUrls = top.map { it.url }.toHashSet()
                        channels.clear()
                        channels.addAll(top)
                        rest.filter { it.url in verified && it.url !in topUrls }.forEach { channels.add(it) }
                        syncNames()
                        status.text = "${channels.size} canais ativos"
                    }
                }
            }
            if (total == 0) { finish(); return@Thread }

            val pool = Executors.newFixedThreadPool(16)
            rest.forEach { ch ->
                pool.execute {
                    if (gen != generation) { return@execute }
                    val ok = isAlive(ch.url)
                    if (ok) verified.add(ch.url)
                    val n = done.incrementAndGet()
                    if (n == total) { finish(); return@execute }
                    runOnUiThread {
                        if (gen != generation) return@runOnUiThread
                        // Na 1ª carga os canais aparecem aos poucos; nas atualizações a lista só troca no fim
                        if (ok && isFirst && channels.none { it.url == ch.url }) { channels.add(ch); syncNames() }
                        status.text = "Verificando $n/$total - ${verified.size} ativos"
                    }
                }
            }
            pool.shutdown()
        }.start()
    }

    private fun parse(text: String): List<Channel> {
        val out = mutableListOf<Channel>()
        var name: String? = null
        var group = ""
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF")) {
                name = l.substringAfterLast(",").trim()
                group = Regex("group-title=\"([^\"]*)\"").find(l)?.groupValues?.get(1) ?: ""
            } else if (l.isNotEmpty() && !l.startsWith("#") && name != null) {
                out.add(Channel(name, group, l)); name = null
            }
        }
        return out.distinctBy { it.url }
    }

    // Só mantém streams que realmente respondem agora
    private fun isAlive(url: String): Boolean = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 9; AFTMM) TVBrasil")
        if (c.responseCode !in 200..299) { c.disconnect(); false } else {
            val buf = ByteArray(512)
            val n = c.inputStream.read(buf)
            c.disconnect()
            if (n <= 0) false
            else if (url.contains(".m3u8")) String(buf, 0, n).contains("#EXTM3U")
            else true
        }
    } catch (e: Exception) { false }

    // ---------- Reprodução contínua ----------

    private fun play(ch: Channel) {
        current = ch
        retry = 0
        handler.removeCallbacks(restartRunnable)
        restartPending = false
        startStream(ch)
        panel.visibility = View.GONE
    }

    private fun startStream(ch: Channel) {
        player?.apply {
            setMediaItem(MediaItem.fromUri(ch.url))
            prepare()
            playWhenReady = true
        }
        lastPos = -1L
        lastProgressAt = SystemClock.elapsedRealtime()
    }

    private val restartRunnable = Runnable {
        restartPending = false
        // A cada 3 falhas seguidas tenta outra fonte da CNN, se existir
        if (retry > 0 && retry % 3 == 0 && cnnCandidates.size > 1 && current?.let { isCnn(it) } == true) {
            val next = cnnCandidates[(retry / 3) % cnnCandidates.size]
            current = next
        }
        current?.let { startStream(it) }
    }

    // Reconecta com espera crescente: 2s, 4s, 8s, 16s e no máximo 30s
    private fun scheduleRestart() {
        if (restartPending) return
        restartPending = true
        val delay = minOf(2000L shl minOf(retry, 4), 30000L)
        retry++
        handler.postDelayed(restartRunnable, delay)
    }

    // Vigia a cada 10s: despausa, reconecta se parou ou se a imagem congelou
    private val watchdog = object : Runnable {
        override fun run() {
            val p = player
            val ch = current
            if (p != null && ch != null) {
                if (!p.playWhenReady) p.playWhenReady = true
                val st = p.playbackState
                val now = SystemClock.elapsedRealtime()
                if (st == Player.STATE_IDLE || st == Player.STATE_ENDED) {
                    scheduleRestart()
                } else {
                    val pos = p.currentPosition
                    if (pos != lastPos) { lastPos = pos; lastProgressAt = now }
                    else if (now - lastProgressAt > STALL_MS) { startStream(ch) }
                }
            }
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    // ---------- Troca de canal com as setas ----------

    private val hideBanner = Runnable { banner.visibility = View.GONE }

    private fun zap(step: Int) {
        if (channels.isEmpty()) return
        var idx = channels.indexOfFirst { it.url == current?.url }
        // Fonte reserva da CNN (não aparece na lista) conta como a posição da CNN
        if (idx < 0 && current?.let { isCnn(it) } == true) idx = 0
        val next = if (idx < 0) 0 else Math.floorMod(idx + step, channels.size)
        val ch = channels[next]
        play(ch)
        banner.text = "${next + 1}/${channels.size}  ${ch.name}"
        banner.visibility = View.VISIBLE
        handler.removeCallbacks(hideBanner)
        handler.postDelayed(hideBanner, 3000)
    }

    private fun showPanel() { panel.visibility = View.VISIBLE; list.requestFocus() }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Botões de mídia do controle nunca pausam o canal
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player?.playWhenReady = true
                return true
            }
        }
        // Com a lista fechada: cima = próximo canal, baixo = canal anterior
        if (panel.visibility != View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (event?.repeatCount == 0) zap(+1); return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (event?.repeatCount == 0) zap(-1); return true
                }
            }
        }
        // Com a lista aberta, Menu define o canal selecionado como principal
        if (panel.visibility == View.VISIBLE && keyCode == KeyEvent.KEYCODE_MENU) {
            val pos = list.selectedItemPosition
            if (pos in channels.indices) setMain(channels[pos])
            return true
        }
        if (panel.visibility != View.VISIBLE &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
             keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_DPAD_LEFT)) {
            showPanel(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // Voltar só alterna a lista; não fecha o app (a tecla Home sai, o canal continua)
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (panel.visibility != View.VISIBLE) showPanel() else panel.visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        player?.let {
            it.playWhenReady = true
            if (it.playbackState == Player.STATE_IDLE) current?.let { ch -> startStream(ch) }
        }
    }

    // Sem pause no onStop: o canal segue ativo mesmo em segundo plano
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
        player?.release(); player = null
    }

    private companion object {
        const val WATCHDOG_MS = 10_000L
        const val STALL_MS = 25_000L
        const val REFRESH_MS = 6 * 60 * 60 * 1000L
        const val RETRY_LIST_MS = 2 * 60 * 1000L
    }
}
