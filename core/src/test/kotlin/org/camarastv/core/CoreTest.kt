package org.camarastv.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pruebas unitarias sin red ni herramientas externas (se ejecutan en GitHub Actions). */
class CoreTest {

    @Test
    fun sdpYooseeTipico() {
        val sdp = Sdp.parse(
            "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=Session\r\na=control:*\r\n" +
                "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;profile-level-id=4D002A;sprop-parameter-sets=Z0IAH5WoFAFuQA==,aM48gA==\r\na=control:track1\r\n" +
                "m=audio 0 RTP/AVP 8\r\na=control:track2\r\n"
        )
        assertEquals(1, sdp.videos.size)
        assertEquals("H264", sdp.videos[0].codec)
        assertEquals("Z0IAH5WoFAFuQA==,aM48gA==", sdp.videos[0].params["sprop-parameter-sets"])
        assertEquals("PCMA", sdp.audios[0].codec) // tipo estático 8 sin rtpmap
        assertEquals(8000, sdp.audios[0].clockRate)
        assertEquals("rtsp://h/onvif1/track1", Sdp.resolve("rtsp://h/onvif1/", "track1"))
        assertEquals("rtsp://h/onvif1/track2", Sdp.resolve("rtsp://h/onvif1", "track2"))
        assertEquals("rtsp://x/y", Sdp.resolve("rtsp://h/onvif1", "rtsp://x/y"))
    }

    @Test
    fun sdpDireccionDesdeLaCamara() {
        // Caso real (ONVIF): audio normal "sendonly" (la cámara envía), retorno "recvonly" (la cámara recibe)
        val sdp = Sdp.parse("v=0\nm=video 0 RTP/AVP 96\na=rtpmap:96 H264/90000\na=sendonly\nm=audio 0 RTP/AVP 8\na=sendonly\n" +
            "m=audio 0 RTP/AVP 104 0 8\na=rtpmap:104 MPEG4-GENERIC/16000\na=recvonly\na=control:back\n")
        assertEquals(1, sdp.cameraAudios.size)
        assertEquals("PCMA", sdp.cameraAudios[0].codec)
        assertTrue(sdp.audios[1].isBackchannel)
        assertEquals(0, sdp.audios[1].ptFor(setOf("PCMU", "PCMA")))
        // Dirección a nivel de sesión
        val s2 = Sdp.parse("v=0\na=sendonly\nm=video 0 RTP/AVP 96\nm=audio 0 RTP/AVP 8\n")
        assertEquals(1, s2.cameraAudios.size)
    }

    @Test
    fun spsH264ConRecorte() {
        val sps = B64.decode("Z2QAFqzZQKAv+XARAAADAAEAAAMAHg8WLZY=")
        val v = H264Config.parseSps(sps)
        assertNotNull(v)
        assertEquals(640, v!!.width)
        assertEquals(360, v.height) // 368 codificado - 8 de recorte
        val avcc = H264Config.avcC(sps, B64.decode("aO+Pyw=="))
        assertEquals(1, avcc[0].toInt())
        assertEquals(0x64, avcc[1].toInt()) // perfil High
    }

    @Test
    fun spsH265() {
        val vps = B64.decode("QAEMAf//AWAAAAMAkAAAAwAAAwBdlZgJ")
        val sps = B64.decode("QgEBAWAAAAMAkAAAAwAAAwBdoAKAgC0WWVmkkyvAWgIAAAMAAgAAAwAeEA==")
        val pps = B64.decode("RAHBcrRiQA==")
        val s = H265Config.parseSps(sps)
        assertNotNull(s)
        assertEquals(1280, s!!.info.width)
        assertEquals(720, s.info.height)
        assertEquals(8, s.bitDepthLuma)
        val h = H265Config.hvcC(vps, sps, pps)!!
        assertEquals(1, h[0].toInt())
        assertEquals(3, h[22].toInt()) // tres matrices: VPS, SPS, PPS
    }

    @Test
    fun base64IdaYVuelta() {
        for (n in 0..40) {
            val d = ByteArray(n) { (it * 37 + 11).toByte() }
            assertArrayEquals(d, B64.decode(B64.encode(d)))
        }
        assertEquals("YWRtaW46MTIz", B64.encode("admin:123".toByteArray()))
    }

    @Test
    fun g711IdaYVuelta() {
        for (code in 0..255) {
            val pcm = G711.ULAW_TO_PCM[code].toInt()
            val again = G711.ULAW_TO_PCM[G711.linearToUlaw(pcm).toInt() and 0xff].toInt()
            assertEquals(pcm, again)
            val pa = G711.ALAW_TO_PCM[code].toInt()
            val againA = G711.ALAW_TO_PCM[G711.linearToAlaw(pa).toInt() and 0xff].toInt()
            assertEquals(pa, againA)
        }
    }

    @Test
    fun h264FuAReensambla() {
        val nal = ByteArray(3000) { if (it == 0) 0x65 else (it and 0xff).toByte() } // IDR
        val dep = H264Depacketizer { _, _ -> }
        val frames = mutableListOf<MediaFrame>()
        var off = 1
        var seq = 100
        while (off < nal.size) {
            val n = minOf(1000, nal.size - off)
            val start = off == 1
            val end = off + n >= nal.size
            val payload = byteArrayOf(0x7C, ((if (start) 0x80 else 0) or (if (end) 0x40 else 0) or 5).toByte()) + nal.copyOfRange(off, off + n)
            val pkt = rtp(96, seq++, 9000, end, payload)
            frames += dep.push(RtpPacket.parse(pkt, pkt.size)!!)
            off += n
        }
        assertEquals(1, frames.size)
        assertTrue(frames[0].key)
        val f = frames[0].data
        val len = ((f[0].toInt() and 0xff) shl 24) or ((f[1].toInt() and 0xff) shl 16) or ((f[2].toInt() and 0xff) shl 8) or (f[3].toInt() and 0xff)
        assertEquals(nal.size, len)
        assertArrayEquals(nal, f.copyOfRange(4, f.size))
    }

    @Test
    fun h264PerdidaDescartaFragmento() {
        val dep = H264Depacketizer { _, _ -> }
        val a = rtp(96, 1, 1, false, byteArrayOf(0x7C, 0x85.toByte(), 1, 2, 3))
        val c = rtp(96, 3, 1, true, byteArrayOf(0x7C, 0x45, 7, 8, 9)) // falta el seq 2
        dep.push(RtpPacket.parse(a, a.size)!!)
        val out = dep.push(RtpPacket.parse(c, c.size)!!)
        assertTrue(out.isEmpty())
    }

    @Test
    fun rtpInfoYAuth() {
        val r = RtspClient.parseRtpInfo("url=rtsp://h/onvif1/track1;seq=17;rtptime=123456, url=rtsp://h/onvif1/track2;seq=4;rtptime=9")
        assertEquals(2, r.size)
        assertEquals(123456L, r[0].second)
        val p = RtspClient.parseAuthParams("realm=\"HIipCamera\", nonce=\"abc\", qop=\"auth,auth-int\", stale=FALSE")
        assertEquals("HIipCamera", p["realm"])
        assertEquals("abc", p["nonce"])
        assertEquals("FALSE", p["stale"])
    }

    @Test
    fun endpointParse() {
        val (ep, u, pw) = RtspEndpoint.parse("rtsp://admin:p%40ss@192.168.1.20:8554/live/ch00_0")!!
        assertEquals("192.168.1.20", ep.host)
        assertEquals(8554, ep.port)
        assertEquals("/live/ch00_0", ep.path)
        assertEquals("admin", u)
        assertEquals("p@ss", pw)
        assertEquals(554, RtspEndpoint.parse("rtsp://10.0.0.5/onvif1")!!.first.port)
    }

    @Test
    fun redactaContrasenas() {
        val s = CoreLog.redact("rtsp://admin:secreta@10.0.0.2/x Authorization: Digest response=\"aa\" <Password Type=\"t\">zzz</Password>")
        assertFalse(s.contains("secreta"))
        assertFalse(s.contains("response=\"aa\""))
        assertFalse(s.contains("zzz"))
    }

    @Test
    fun rangosSoloPrivados() {
        assertEquals(254, NetInfo.parseRange("192.168.1.0/24").size)
        assertEquals(listOf("192.168.1.10", "192.168.1.11", "192.168.1.12"), NetInfo.parseRange("192.168.1.10-12"))
        assertTrue(NetInfo.parseRange("8.8.8.8").isEmpty()) // nunca escanear fuera de la red local
    }

    @Test
    fun mkvSeCierraConTamanosValidos() {
        val f = File.createTempFile("prueba", ".mkv")
        val w = MkvWriter(f, listOf(MkvTrack(1, false, "A_PCM/INT/LIT", null, sampleRate = 8000, channels = 1, bitDepth = 16)))
        for (i in 0 until 100) w.write(1, i * 20L, ByteArray(320), true)
        w.close()
        val b = f.readBytes()
        assertEquals(0x1A, b[0].toInt() and 0xff)
        assertTrue(b.size > 100 * 320)
        assertEquals(1980L, w.durationMs)
        f.delete()
    }

    @Test
    fun vintMinimo() {
        assertArrayEquals(byteArrayOf(0x81.toByte()), MkvWriter.vint(1))
        assertArrayEquals(byteArrayOf(0x40, 0x7F), MkvWriter.vint(127)) // 127 es reservado en 1 byte
        assertEquals(2, MkvWriter.vint(16000).size)
    }

    private fun rtp(pt: Int, seq: Int, ts: Long, marker: Boolean, payload: ByteArray): ByteArray {
        val h = byteArrayOf(0x80.toByte(), ((if (marker) 0x80 else 0) or pt).toByte(), (seq ushr 8).toByte(), seq.toByte(),
            (ts ushr 24).toByte(), (ts ushr 16).toByte(), (ts ushr 8).toByte(), ts.toByte(), 0, 0, 0, 1)
        return h + payload
    }
}
