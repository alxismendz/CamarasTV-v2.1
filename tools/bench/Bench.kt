// Banco de pruebas del motor de grabación. Requiere ffmpeg y ffprobe en el PATH.
// Ejecuta escenarios reales de red local (127.0.0.1) y verifica los archivos con ffprobe.
package bench

import org.camarastv.core.AudioStatus
import org.camarastv.core.CameraRecorder
import org.camarastv.core.CoreLog
import org.camarastv.core.RecState
import org.camarastv.core.RecorderConfig
import org.camarastv.core.RecorderListener
import org.camarastv.core.RtspEndpoint
import org.camarastv.core.StreamInfo
import java.io.File
import java.util.concurrent.TimeUnit

val work = File(System.getProperty("bench.dir", "/tmp/bench"))
const val USER = "admin"
const val PASS = "clave-de-prueba"
var failures = 0
val results = mutableListOf<String>()

fun check(name: String, ok: Boolean, detail: String = "") {
    val line = (if (ok) "PASA  " else "FALLA ") + name + if (detail.isNotEmpty()) "  — $detail" else ""
    println(line); results.add(line)
    if (!ok) failures++
}

fun run(vararg cmd: String, timeoutS: Long = 60): String {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    p.waitFor(timeoutS, TimeUnit.SECONDS)
    return out
}

fun ffmpegSource(name: String, video: List<String>, audio: List<String>?, vport: Int, aport: Int): Process {
    val cmd = mutableListOf(
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-re",
        "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=15"
    )
    if (audio != null) cmd += listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000")
    cmd += listOf("-sdp_file", File(work, "$name.sdp").absolutePath)
    cmd += listOf("-map", "0:v") + video + listOf("-f", "rtp", "rtp://127.0.0.1:$vport")
    if (audio != null) cmd += listOf("-map", "1:a") + audio + listOf("-f", "rtp", "rtp://127.0.0.1:$aport")
    return ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(File(work, "$name.ffmpeg.log")).start()
}

class Probe(val file: File) {
    val text = run("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,width,height,sample_rate,channels:format=duration", "-of", "default=nw=1", file.absolutePath)
    fun has(type: String) = text.contains("codec_type=$type")
    fun codec(type: String): String? {
        val blocks = text.split("codec_name=").drop(1)
        return blocks.firstOrNull { it.contains("codec_type=$type") }?.substringBefore('\n')
    }
    val duration: Double get() = Regex("duration=([0-9.]+)").findAll(text).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
}

/** Segundos de audio decodificado y frecuencia dominante (cruces por cero). */
fun audioStats(f: File): Pair<Double, Double> {
    val raw = File(work, f.nameWithoutExtension + ".raw")
    run("ffmpeg", "-v", "error", "-y", "-i", f.absolutePath, "-map", "0:a:0", "-ac", "1", "-ar", "8000", "-f", "s16le", raw.absolutePath)
    val b = raw.readBytes()
    val n = b.size / 2
    if (n == 0) return 0.0 to 0.0
    var crossings = 0
    var prev = 0
    for (i in 0 until n) {
        val s = (b[i * 2].toInt() and 0xff) or (b[i * 2 + 1].toInt() shl 8)
        if (i > 0 && (prev < 0) != (s < 0)) crossings++
        prev = s
    }
    val secs = n / 8000.0
    return secs to (crossings / 2.0 / secs)
}

fun videoSeconds(f: File): Double {
    val o = run("ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries", "stream=nb_read_frames", "-of", "csv=p=0", f.absolutePath)
    return (o.trim().lines().firstOrNull()?.toDoubleOrNull() ?: 0.0) / 15.0
}

fun decodeErrors(f: File): String = run("ffmpeg", "-v", "error", "-i", f.absolutePath, "-f", "null", "-").trim()

class Watch(val tag: String) : RecorderListener {
    @Volatile var state: RecState = RecState.STOPPED
    @Volatile var detail = ""
    @Volatile var info: StreamInfo? = null
    val files = java.util.Collections.synchronizedList(mutableListOf<File>())
    val states = java.util.Collections.synchronizedList(mutableListOf<RecState>())
    override fun onState(state: RecState, detail: String) { this.state = state; this.detail = detail; states.add(state) }
    override fun onStreamInfo(info: StreamInfo) { this.info = info }
    override fun onFileClosed(file: File) { files.add(file) }
}

fun recorder(name: String, path: String, dir: String, w: Watch, tcp: Boolean = true, pass: String = PASS, host: String = "127.0.0.1", port: Int = 8554, segMs: Long = 8000, audio: Boolean = true) =
    CameraRecorder(RecorderConfig(name, { RtspEndpoint(host, port, path) }, USER, pass, tcp, audio, File(work, dir), segMs), w)

fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(200) }
    return cond()
}

fun main() {
    work.deleteRecursively(); work.mkdirs()
    CoreLog.sink = { println("   [log] $it") }
    val x264 = listOf("-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-g", "30", "-pix_fmt", "yuv420p")
    val procs = listOf(
        ffmpegSource("yoosee", x264, listOf("-c:a", "pcm_alaw", "-ar", "8000", "-ac", "1"), 5004, 5006),
        ffmpegSource("aac", x264, listOf("-c:a", "aac", "-ar", "16000", "-ac", "1", "-b:a", "32k"), 5010, 5012),
        ffmpegSource("hevc", listOf("-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "keyint=30:log-level=error", "-pix_fmt", "yuv420p"), listOf("-c:a", "pcm_mulaw", "-ar", "8000", "-ac", "1"), 5020, 5022),
        ffmpegSource("mudo", x264 + listOf("-x264-params", "repeat-headers=1"), null, 5030, 0)
    )
    Runtime.getRuntime().addShutdownHook(Thread { procs.forEach { it.destroyForcibly() } })
    check("ffmpeg genera los 4 flujos de prueba", waitFor(10_000) { listOf("yoosee", "aac", "hevc", "mudo").all { File(work, "$it.sdp").length() > 0 } })
    Thread.sleep(1500)

    val sources = listOf(
        BenchSource("/onvif1", File(work, "yoosee.sdp"), listOf(5004, 5006), rtpInfo = true, backchannel = true),
        BenchSource("/aac", File(work, "aac.sdp"), listOf(5010, 5012), rtpInfo = false, sessionSendonly = true),
        BenchSource("/live/ch00_0", File(work, "hevc.sdp"), listOf(5020, 5022), rtpInfo = true),
        BenchSource("/mudo", File(work, "mudo.sdp"), listOf(5030), rtpInfo = false, stripSprop = true)
    )
    var server = TestRtspServer(8554, sources, USER, PASS, File(work, "backchannel.ulaw"))
    server.start()

    // 0) El servidor de prueba es válido para un cliente independiente (ffprobe)
    val fp = run("ffprobe", "-v", "error", "-rtsp_transport", "tcp", "-show_entries", "stream=codec_name", "-of", "csv=p=0", "rtsp://$USER:$PASS@127.0.0.1:8554/onvif1", timeoutS = 20)
    check("ffprobe (cliente independiente) lee el servidor de prueba con Digest", fp.contains("h264") && fp.contains("pcm_alaw"), fp.trim().replace('\n', ' '))

    // 1) Cuatro cámaras a la vez, TCP, segmentos de 8 s, 27 s de grabación
    val names = listOf("yoosee" to "/onvif1", "aac" to "/aac", "hevc" to "/live/ch00_0", "mudo" to "/mudo")
    val watches = names.associate { it.first to Watch(it.first) }
    val recs = names.map { (n, p) -> recorder(n, p, "rec_$n", watches[n]!!) }
    // Cámaras con problemas al mismo tiempo: IP inexistente y puerto cerrado
    val wDead = Watch("muerta"); val wClosed = Watch("cerrada")
    val dead = recorder("muerta", "/onvif1", "rec_muerta", wDead, host = "10.255.255.1")
    val closed = recorder("cerrada", "/onvif1", "rec_cerrada", wClosed, port = 9)
    (recs + dead + closed).forEach { it.start() }
    Thread.sleep(27_000)
    (recs + dead + closed).forEach { it.stop() }

    for ((n, _) in names) {
        val w = watches[n]!!
        val files = w.files.sortedBy { it.name }
        check("[$n] estado GRABANDO alcanzado", RecState.RECORDING in w.states, w.detail)
        check("[$n] se crearon ≥3 segmentos", files.size >= 3, "${files.size} archivos: ${files.joinToString { it.name }}")
        val info = w.info
        println("   [$n] info: ${info?.videoText()} · ${info?.audioText()}")
        var totalA = 0.0; var totalV = 0.0
        for (f in files) {
            val p = Probe(f)
            val errs = decodeErrors(f)
            check("[$n] ${f.name} se decodifica sin errores", errs.isEmpty(), errs.take(200))
            check("[$n] ${f.name} tiene vídeo", p.has("video"), p.codec("video") ?: "")
            val vs = videoSeconds(f); totalV += vs
            if (n == "mudo") {
                check("[$n] ${f.name} sin pista de audio (la cámara no envía)", !p.has("audio"))
            } else {
                check("[$n] ${f.name} tiene audio", p.has("audio"), p.codec("audio") ?: "")
                val (as_, freq) = audioStats(f); totalA += as_
                check("[$n] ${f.name} audio cubre el vídeo (±0.6 s)", Math.abs(as_ - vs) < 0.6, "audio=%.2fs vídeo=%.2fs".format(as_, vs))
                check("[$n] ${f.name} tono de 440 Hz intacto", Math.abs(freq - 440) < 15, "%.1f Hz".format(freq))
            }
        }
        if (n != "mudo") check("[$n] sin pérdida de audio entre segmentos", Math.abs(totalA - totalV) < 0.6 + 0.2 * files.size, "audio total=%.2fs vídeo total=%.2fs".format(totalA, totalV))
        val expectAudio = if (n == "mudo") AudioStatus.NO_AUDIO else AudioStatus.RECORDING
        check("[$n] estado de audio informado = $expectAudio", info?.audioStatus == expectAudio, info?.audioText() ?: "")
    }
    check("[aislamiento] la cámara inexistente no bloqueó a las demás", wDead.files.isEmpty() && RecState.RECORDING !in wDead.states, dead.lastError)
    check("[aislamiento] puerto cerrado informado como error de red", closed.lastError.contains("rechazada", true), closed.lastError)

    // 2) Transporte UDP
    val wu = Watch("udp")
    val ru = recorder("udp", "/onvif1", "rec_udp", wu, tcp = false, segMs = 60_000)
    ru.start(); Thread.sleep(10_000); ru.stop()
    val fu = wu.files.firstOrNull()
    check("[udp] grabación por UDP", fu != null && Probe(fu).has("video") && Probe(fu).has("audio"), fu?.let { "%.1fs".format(Probe(it).duration) } ?: wu.detail)

    // 3) Contraseña incorrecta
    val wa = Watch("auth")
    val ra = recorder("auth", "/onvif1", "rec_auth", wa, pass = "mala")
    ra.start(); val authSeen = waitFor(6000) { wa.state == RecState.AUTH_ERROR }; ra.stop()
    check("[auth] contraseña incorrecta → AUTH_ERROR (sin reintentos agresivos)", authSeen, wa.detail)

    // 4) Ruta inexistente
    val wn = Watch("404")
    val rn = recorder("404", "/no-existe", "rec_404", wn)
    rn.start(); val nf = waitFor(6000) { wn.detail.contains("404") }; rn.stop()
    check("[ruta] ruta incorrecta informada como 404", nf, wn.detail)

    // 5) Cámara que se apaga y se enciende
    val wr = Watch("reconexion")
    val rr = recorder("reconexion", "/onvif1", "rec_reconexion", wr, segMs = 60_000)
    rr.start()
    check("[reconexión] graba antes del corte", waitFor(8000) { wr.state == RecState.RECORDING })
    Thread.sleep(4000)
    server.stop() // "apagar" la cámara
    check("[reconexión] detecta la caída", waitFor(20_000) { wr.state == RecState.RETRYING || wr.state == RecState.CONNECTING }, wr.detail)
    Thread.sleep(6000)
    server = TestRtspServer(8554, sources, USER, PASS, File(work, "backchannel.ulaw"))
    server.start() // "encender" la cámara
    check("[reconexión] vuelve a GRABANDO sola", waitFor(45_000) { wr.state == RecState.RECORDING && wr.states.count { it == RecState.RECORDING } >= 2 }, wr.detail)
    Thread.sleep(5000)
    rr.stop()
    val rf = wr.files.sortedBy { it.name }
    check("[reconexión] archivo antes y después del corte", rf.size >= 2, rf.joinToString { it.name })
    rf.lastOrNull()?.let { check("[reconexión] el archivo nuevo tiene audio", Probe(it).has("audio")) }

    // 6) Archivo cortado (simula apagón): el archivo abierto debe seguir siendo legible
    val wc = Watch("corte")
    val rc = recorder("corte", "/onvif1", "rec_corte", wc, segMs = 60_000)
    rc.start(); waitFor(8000) { wc.state == RecState.RECORDING }; Thread.sleep(5000)
    val open = rc.currentFile
    val copy = File(work, "cortado.mkv")
    open?.copyTo(copy, overwrite = true) // copia en caliente = archivo sin cerrar
    rc.stop()
    check("[apagón] archivo sin cerrar sigue siendo reproducible", open != null && Probe(copy).has("video") && Probe(copy).has("audio") && videoSeconds(copy) > 2, "%.1fs de vídeo".format(videoSeconds(copy)))

    discoveryAndTalkTests(sources)

    server.stop()
    procs.forEach { it.destroy() }
    println("\n===== RESUMEN =====")
    results.forEach { println(it) }
    println(if (failures == 0) "TODAS LAS PRUEBAS PASARON" else "$failures PRUEBAS FALLARON")
    System.exit(if (failures == 0) 0 else 1)
}
