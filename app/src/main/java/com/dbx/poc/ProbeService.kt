/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Process
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.IntBinaryOperator
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

private const val CEIL = 29000f // langit-langit limiter (sekitar -1 dBFS)
private const val ATT = 0.6f // kecepatan limiter menekan (per sampel)

/** Satu thread rekam: membaca terus dan menaruh ke penyangga. Tidak pernah menahan mixer. */
private class CaptureThread(
    private val nama: String,
    private val rec: AudioRecord,
    private val ring: ShortRing,
    private val chunk: Int,
    private val gagal: AtomicInteger,
    private val buang: AtomicInteger,
    private val blocks: AtomicInteger,
    private val zero: AtomicInteger,
    private val onMati: (String) -> Unit
) {
    @Volatile private var alive = true
    private val buf = ShortArray(chunk)
    private val th = Thread({ loop() }, "cap-$nama")

    fun start() = th.start()

    private fun loop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var bad = 0
        while (alive) {
            var off = 0
            while (alive && off < chunk) {
                val r = rec.read(buf, off, chunk - off)
                if (r > 0) {
                    off += r
                    bad = 0
                } else if (r == 0) {
                    Thread.sleep(2)
                } else {
                    gagal.incrementAndGet()
                    bad++
                    if (r == AudioRecord.ERROR_DEAD_OBJECT || bad > 100) {
                        onMati("$nama mati (kode $r)")
                        return
                    }
                    Thread.sleep(10)
                }
            }
            if (alive && off >= chunk) {
                blocks.incrementAndGet()
                var nz = false
                for (i in 0 until chunk) {
                    if (buf[i].toInt() != 0) {
                        nz = true
                        break
                    }
                }
                if (!nz) zero.incrementAndGet()
                if (!ring.writeAll(buf, chunk)) buang.incrementAndGet()
            }
        }
    }

    fun stopAndRelease() {
        alive = false
        runCatching { rec.stop() }
        runCatching { th.join(1500) }
        runCatching { rec.release() }
    }
}

/**
 * Feeder dengan pre-buffer dan toleransi jitter.
 * Tidak memangkas buffer pada ambang terlalu rendah; itu sebelumnya membuat audio
 * terpotong ketika variasi jadwal AudioRecord/AudioTrack hanya beberapa milidetik.
 */
private class Feeder(private val ring: ShortRing, private val need: Int) {
    private var primed = false

    fun pull(dst: ShortArray, kosong: AtomicInteger, buang: AtomicInteger): Boolean {
        var av = ring.available()
        if (!primed) {
            // Jangan menahan mixer saat mic belum mulai mengirim data.
            if (av < need * 3) {
                kosong.incrementAndGet()
                return false
            }
            primed = true
        }

        if (av >= need * 12) {
            val dropSamples = ((av - need * 8) / need) * need
            if (dropSamples > 0) {
                ring.drop(dropSamples)
                buang.incrementAndGet()
                av = ring.available()
            }
        }

        // Toleransi sangat pendek untuk jitter pembacaan, tanpa menahan clock mixer.
        val deadline = System.nanoTime() + 500_000L
        while (av < need && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(100_000L)
            av = ring.available()
        }
        if (av >= need) {
            ring.read(dst, need)
            return true
        }

        kosong.incrementAndGet()
        return false
    }
}

/** Penulis monitor terpisah agar AudioTrack headset yang lambat tidak menahan mixer utama. */
private class MonitorWriter(
    private val track: AudioTrack,
    private val dropped: AtomicInteger,
    private val onError: (String) -> Unit
) {
    private val queue = ShortRing(FRAMES * 2 * 16)
    @Volatile private var alive = true
    private val block = ShortArray(FRAMES * 2)
    private val worker = Thread({ loop() }, "dbx-monitor")

    fun start() {
        track.play()
        worker.start()
    }

    fun submit(data: ShortArray): Boolean {
        val ok = queue.writeAll(data, data.size)
        if (!ok) dropped.incrementAndGet()
        return ok
    }

    /** Jumlah sampel (stereo interleaved) yang masih antre menunggu ditulis ke headset. */
    fun queued(): Int = queue.available()

    private fun loop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        while (alive) {
            val queued = queue.available()
            if (queued >= block.size * 12) {
                val trim = ((queued - block.size * 8) / block.size) * block.size
                if (trim > 0) {
                    queue.drop(trim)
                    dropped.incrementAndGet()
                }
            }
            var got = 0
            while (alive && got < block.size) {
                val n = queue.read(block, got, block.size - got)
                if (n > 0) got += n
                else java.util.concurrent.locks.LockSupport.parkNanos(400_000L)
            }
            if (!alive) break
            var off = 0
            while (alive && off < block.size) {
                val w = track.write(block, off, block.size - off, AudioTrack.WRITE_BLOCKING)
                if (w > 0) off += w
                else if (w == 0) java.util.concurrent.locks.LockSupport.parkNanos(300_000L)
                else {
                    onError("monitor AudioTrack.write error $w")
                    alive = false
                }
            }
        }
    }

    fun stopAndRelease() {
        alive = false
        runCatching { track.stop() }
        runCatching { worker.join(1200) }
        runCatching { track.release() }
    }
}

/**
 * Penulis virtual-mic berjalan terpisah. Bila aplikasi siaran belum membuka mic dan AudioTrack
 * tertahan, thread mixer/monitor tetap berjalan; antrean virtual dibatasi dan dirapikan.
 */
private class TrackWriter(
    private val track: AudioTrack,
    private val dropped: AtomicInteger,
    private val onError: (String) -> Unit
) {
    private val queue = ShortRing(FRAMES * 2 * 8)
    @Volatile private var alive = true
    private val block = ShortArray(FRAMES * 2)
    private val worker = Thread({ loop() }, "dbx-virtual-mic")

    fun start() = worker.start()

    fun submit(data: ShortArray): Boolean {
        val ok = queue.writeAll(data, data.size)
        if (!ok) dropped.incrementAndGet()
        return ok
    }

    /** Jumlah sampel (stereo interleaved) yang masih antre menunggu ditulis ke virtual mic. */
    fun queued(): Int = queue.available()

    private fun loop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        while (alive) {
            var av = queue.available()
            if (av >= block.size * 6) {
                val dropSamples = ((av - block.size * 4) / block.size) * block.size
                if (dropSamples > 0) {
                    queue.drop(dropSamples)
                    dropped.incrementAndGet()
                }
            }

            var got = 0
            while (alive && got < block.size) {
                val n = queue.read(block, got, block.size - got)
                if (n > 0) got += n
                else java.util.concurrent.locks.LockSupport.parkNanos(400_000L)
            }
            if (!alive) break

            var off = 0
            while (alive && off < block.size) {
                val w = track.write(block, off, block.size - off, AudioTrack.WRITE_BLOCKING)
                if (w > 0) off += w
                else if (w == 0) java.util.concurrent.locks.LockSupport.parkNanos(300_000L)
                else {
                    onError("virtual-mic AudioTrack.write error $w")
                    alive = false
                }
            }
        }
    }

    fun stopAndRelease() {
        alive = false
        runCatching { track.stop() }
        runCatching { worker.join(1500) }
        runCatching { track.release() }
    }
}

/**
 * Berjalan di Shizuku UserService sebagai UID 0 dari Magisk Root, bukan di proses app.
 * Shizuku hanya menjadi kanal IPC; UID shell (2000) ditolak saat mulai routing.
 * code 1 = cek
 * code 2 = mulai MASTER; data = 12 int: idMic (0 = default), volInternal %, volMic %,
 *          uidSiaran (-1 = tidak ada), limiter (0/1), micAktif (0/1), semuaJenisSuara (0/1),
 *          caraTangkap (0 = policy, 1 = REMOTE_SUBMIX seperti DbxComp),
 *          sumberMic (0 = dikirim dari aplikasi lewat code 8, 1 = dibuka di proses ini),
 *          idMonitor (0 = pilih otomatis; id perangkat keluaran = monitor master), volMonitor %,
 *          UID aplikasi DBX (dikecualikan dari capture mic fisik untuk mencegah feedback).
 * code 8 = (satu arah) satu blok mic 10 ms dari aplikasi: byte-array 16-bit mono little-endian
 *          MASTER = Input 1 (audio internal, tanpa suara aplikasi siaran) + Input 2 (mic), dikirim ke jalur mic
 * code 3 = stop
 * code 4 = ubah saat berjalan; data = 4 int: volInternal %, volMic %, limiter, volMonitor %
 * code 5 = baca status & lampu (ringan, dipanggil berkali-kali per detik)
 * code 6 = diagnosa: pemutar aktif, perekam aktif, potongan dumpsys audio
 * code 7 = tes mic tanpa mix; data = 1 int: idMic
 */
class ProbeService(private val ctx: Context?) : Binder() {

    constructor() : this(null)

    private val cmdLock = Any()
    private val tearLock = Any()

    private var policy: Any? = null
    private var mix: Any? = null
    private var capMix: Any? = null
    private var track: AudioTrack? = null
    @Volatile private var virtualWriter: TrackWriter? = null
    private var capInt: CaptureThread? = null
    private var capMic: CaptureThread? = null
    // Audio balik dari aplikasi broadcast: jalur monitor saja, tidak pernah masuk master/virtual mic.
    private var capReturn: CaptureThread? = null
    private var thread: Thread? = null
    @Volatile private var appMic: ShortRing? = null
    @Volatile private var monitor: MonitorWriter? = null
    @Volatile private var volMon = 0.5f
    private val pushBuf = ShortArray(FRAMES)

    @Volatile private var playing = false
    @Volatile private var volInt = 1.0f
    @Volatile private var volMic = 1.0f
    @Volatile private var limOn = true
    @Volatile private var lastMsg = ""
    @Volatile private var trackBuf = 0

    // lampu: 0 in1 masuk, 1 in1 setelah volume, 2 in2 masuk, 3 in2 setelah volume, 4 master L, 5 master R,
    //        6 audio balik aplikasi siaran (monitor saja), 7 keluaran monitor (setelah volume monitor)
    private val lv = Array(8) { AtomicInteger(0) }

    // Penyangga yang dibaca mixer; hanya dibaca untuk menghitung tunda di status (tidak mengubah aliran).
    @Volatile private var rInt: ShortRing? = null
    @Volatile private var rMic: ShortRing? = null
    @Volatile private var rRet: ShortRing? = null
    private val grMin = AtomicInteger(1000) // gain limiter terendah (1000 = tidak menekan)

    private val cUnder = AtomicInteger()
    private val cIntEmpty = AtomicInteger()
    private val cMicEmpty = AtomicInteger()
    private val cDrop = AtomicInteger()
    private val cFailInt = AtomicInteger()
    private val cFailMic = AtomicInteger()
    private val cBlkInt = AtomicInteger()
    private val cZeroInt = AtomicInteger()
    private val cBlkMic = AtomicInteger()
    private val cZeroMic = AtomicInteger()
    // Statistik antrean penulis monitor dan virtual-mic.
    private val cMonitorDrop = AtomicInteger()
    private val cVirtualDrop = AtomicInteger()
    private val cFailReturn = AtomicInteger()
    private val cBlkReturn = AtomicInteger()
    private val cZeroReturn = AtomicInteger()
    private val cReturnEmpty = AtomicInteger()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == 8) {
            pushMic(data)
            return true
        }
        if (code == 5) {
            reply?.writeNoException()
            writeStatus(reply)
            return true
        }
        if (code in 1..7) {
            // anggap pemanggil = proses Shizuku sendiri, bukan app (cek izin MODIFY_AUDIO_ROUTING)
            val token = Binder.clearCallingIdentity()
            val hasil = try {
                when (code) {
                    1 -> probe()
                    2 -> startMix(data)
                    4 -> setLive(data)
                    6 -> diagnose()
                    7 -> micTest(data)
                    else -> stopMix()
                }
            } catch (e: Throwable) {
                "error: $e"
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            reply?.writeNoException()
            reply?.writeString(hasil)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    /** Satu blok mic dari aplikasi (satu arah, berurutan, dari satu pengirim). */
    private fun pushMic(data: Parcel) {
        val r = appMic ?: return
        val b = data.createByteArray() ?: return
        if (b.size != FRAMES * 2) return
        var nz = false
        for (i in 0 until FRAMES) {
            val v = ((b[2 * i + 1].toInt() shl 8) or (b[2 * i].toInt() and 0xFF)).toShort()
            pushBuf[i] = v
            if (v.toInt() != 0) nz = true
        }
        cBlkMic.incrementAndGet()
        if (!nz) cZeroMic.incrementAndGet()
        if (!r.writeAll(pushBuf, FRAMES)) cDrop.incrementAndGet()
    }

    private fun writeStatus(reply: Parcel?) {
        if (reply == null) return
        reply.writeInt(if (playing) 1 else 0)
        for (i in 0 until 8) reply.writeInt(lv[i].getAndSet(0))
        reply.writeInt(grMin.getAndSet(1000))
        reply.writeInt(cUnder.get())
        reply.writeInt(cIntEmpty.get())
        reply.writeInt(cMicEmpty.get())
        reply.writeInt(cDrop.get())
        reply.writeInt(cFailInt.get())
        reply.writeInt(cFailMic.get())
        reply.writeInt(trackBuf)
        reply.writeInt(cBlkInt.get())
        reply.writeInt(cZeroInt.get())
        reply.writeInt(cBlkMic.get())
        reply.writeInt(cZeroMic.get())
        reply.writeInt(cMonitorDrop.get())
        reply.writeInt(cVirtualDrop.get())
        reply.writeInt(cBlkReturn.get())
        reply.writeInt(cZeroReturn.get())
        reply.writeInt(cFailReturn.get())
        // tambahan 0.15: audio balik kosong, lalu isi antrean dalam milidetik (perkiraan tunda per jalur)
        reply.writeInt(cReturnEmpty.get())
        reply.writeInt((rInt?.available() ?: 0) * 500 / SR) // internal, stereo
        reply.writeInt((rMic?.available() ?: 0) * 1000 / SR) // mic, mono
        reply.writeInt((rRet?.available() ?: 0) * 500 / SR) // audio balik, stereo
        reply.writeInt((monitor?.queued() ?: 0) * 500 / SR) // antrean monitor, stereo
        reply.writeInt((virtualWriter?.queued() ?: 0) * 500 / SR) // antrean virtual mic, stereo
        reply.writeString(lastMsg)
    }

    private fun sh(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            (out + err).trim().ifEmpty { "(kosong)" }
        } catch (e: Throwable) {
            "gagal: $e"
        }
    }

    private fun probe(): String {
        val sb = StringBuilder()
        sb.appendLine("uid proses = ${Process.myUid()}  (2000 = shell, 0 = root)")
        sb.appendLine("Android SDK = ${Build.VERSION.SDK_INT}")
        sb.appendLine("HP = ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Context dari Shizuku = ${if (ctx != null) "ada" else "TIDAK ADA"}")
        sb.appendLine("Sedang berjalan = $playing")
        sb.appendLine()
        sb.appendLine("== id ==")
        sb.appendLine(sh("id"))
        return sb.toString()
    }

    private fun unwrap(e: Throwable): Throwable =
        (e as? InvocationTargetException)?.targetException ?: e

    private val stratNama = arrayOf(
        "identitas shell (cara DbxComp)",
        "Builder biasa",
        "Builder + context Shizuku",
        "konstruktor lama",
        "sumber MIC + identitas shell (khusus tes)"
    )

    private var shellCtx: Context? = null
    private var shellCtxTried = false

    /**
     * Context tiruan beridentitas com.android.shell (Android 12+). Proses shell yang merekam tanpa
     * identitas ini disenyapkan / ditolak sistem. Cara yang sama dipakai DbxComp (dan scrcpy).
     */
    private fun shellContext(): Context? {
        if (shellCtxTried) return shellCtx
        shellCtxTried = true
        shellCtx = try {
            val atClass = Class.forName("android.app.ActivityThread")
            val curF = atClass.getDeclaredField("sCurrentActivityThread")
            curF.isAccessible = true
            var sys: Context? = null
            val existing = curF.get(null)
            if (existing != null) {
                sys = runCatching {
                    atClass.getDeclaredMethod("getSystemContext").invoke(existing) as Context
                }.getOrNull()
            }
            if (sys == null) {
                val ctor = atClass.getDeclaredConstructor()
                ctor.isAccessible = true
                val at = ctor.newInstance()
                if (curF.get(null) == null) curF.set(null, at)
                sys = atClass.getDeclaredMethod("getSystemContext").invoke(at) as Context
            }
            val base: Context = sys!!
            object : ContextWrapper(base) {
                override fun getPackageName(): String = "com.android.shell"
                override fun getOpPackageName(): String = "com.android.shell"
                override fun getAttributionSource(): AttributionSource =
                    AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build()
                override fun getApplicationContext(): Context = this
            }
        } catch (e: Throwable) {
            null
        }
        return shellCtx
    }

    /**
     * Buka mic dengan salah satu strategi.
     * Sumber VOICE_PERFORMANCE (10) tidak ikut dialihkan aturan kita -> tidak ada umpan balik.
     * Di bawah Android 10 dipakai sumber 0, dan preset 0 TIDAK dimasukkan ke aturan.
     */
    private fun openMic(deviceId: Int, audio: AudioManager, strat: Int, log: StringBuilder): AudioRecord {
        val src = when {
            strat == 4 -> 1
            Build.VERSION.SDK_INT >= 29 -> 10
            else -> 0
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bytes = maxOf(minBuf, FRAMES * 2 * 2)
        val rec: AudioRecord = if (strat == 3) {
            AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes)
        } else {
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val b = AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bytes)
            if (Build.VERSION.SDK_INT >= 30) {
                b.setPrivacySensitive(false)
            }
            if (strat == 0 || strat == 4) {
                if (Build.VERSION.SDK_INT < 31) {
                    if (strat == 0) throw IllegalStateException("identitas shell hanya untuk Android 12+")
                } else {
                    val cx = shellContext() ?: throw IllegalStateException("context shell tidak bisa dibuat")
                    b.setContext(cx)
                }
            } else if (strat == 2) {
                val cx = ctx ?: throw IllegalStateException("context Shizuku tidak tersedia")
                if (Build.VERSION.SDK_INT < 31) throw IllegalStateException("setContext butuh Android 12+")
                b.setContext(cx)
            }
            b.build()
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord tidak terinisialisasi")
            }
            if (deviceId != 0) {
                val dev = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.id == deviceId }
                    ?: throw IllegalStateException("perangkat #$deviceId tidak ditemukan")
                val ok = rec.setPreferredDevice(dev)
                log.appendLine("       setPreferredDevice(${dev.productName}) = $ok")
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("startRecording tidak berjalan")
            }
        } catch (e: Throwable) {
            runCatching { rec.release() }
            throw e
        }
        return rec
    }

    /** Input 1 cara DbxComp: rekam REMOTE_SUBMIX (semua suara keluaran) dengan identitas shell. */
    private fun openSubmix(log: StringBuilder): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bytes = maxOf(minBuf, SR / 10 * 4) // >= 100 ms
        val cx = if (Build.VERSION.SDK_INT >= 31) shellContext() else null
        val rec: AudioRecord = if (cx != null) {
            log.appendLine("       submix dengan identitas shell")
            AudioRecord.Builder()
                .setContext(cx)
                .setAudioSource(8) // REMOTE_SUBMIX
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bytes)
                .build()
        } else {
            log.appendLine("       submix cara biasa (tanpa identitas shell)")
            AudioRecord(8, SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, bytes)
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("REMOTE_SUBMIX tidak siap (ditolak sistem)")
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("startRecording submix tidak berjalan")
            }
        } catch (e: Throwable) {
            runCatching { rec.release() }
            throw e
        }
        return rec
    }

    /** Baca +-300 ms untuk tahu apakah mic benar-benar mengalirkan suara (puncak, jumlah sampel, status silenced). */
    private fun measure(rec: AudioRecord): Triple<Int, Int, String> {
        val b = ShortArray(FRAMES)
        var peak = 0
        var n = 0
        val t0 = System.currentTimeMillis()
        for (k in 0 until 30) {
            val r = rec.read(b, 0, FRAMES)
            if (r <= 0) break
            n += r
            for (i in 0 until r) {
                val v = abs(b[i].toInt())
                if (v > peak) peak = v
            }
            if (System.currentTimeMillis() - t0 > 800) break
        }
        var sil = "?"
        if (Build.VERSION.SDK_INT >= 29) {
            sil = runCatching { rec.activeRecordingConfiguration?.isClientSilenced.toString() }
                .getOrDefault("?")
        }
        return Triple(peak, n, sil)
    }

    /** Coba beberapa cara membuka mic; pakai yang pertama yang benar-benar mengeluarkan suara. */
    private fun openMicBest(deviceId: Int, audio: AudioManager, log: StringBuilder): AudioRecord {
        var cadangan: AudioRecord? = null
        for (s in 0..3) {
            val rec = try {
                openMic(deviceId, audio, s, log)
            } catch (e: Throwable) {
                log.appendLine("       mic strategi $s (${stratNama[s]}) gagal: ${unwrap(e)}")
                continue
            }
            val (peak, n, sil) = measure(rec)
            log.appendLine("       mic strategi $s (${stratNama[s]}): dibaca=$n puncak=$peak silenced=$sil")
            if (n > 0 && peak > 0) {
                cadangan?.let { c ->
                    runCatching { c.stop() }
                    runCatching { c.release() }
                }
                log.appendLine("       -> dipakai strategi $s")
                return rec
            }
            if (cadangan == null) {
                cadangan = rec
            } else {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
        }
        val c = cadangan ?: throw IllegalStateException("semua strategi membuka mic gagal")
        log.appendLine("       -> semua strategi senyap total; tetap memakai strategi pertama yang terbuka")
        return c
    }

    /** Pilih keluaran fisik otomatis; utamakan headset kabel/USB agar jalur monitor tidak kembali ke submix. */
    private fun pilihMonitorOtomatis(audio: AudioManager): android.media.AudioDeviceInfo? {
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX &&
                it.type != AudioDeviceInfo.TYPE_BUS &&
                it.type != AudioDeviceInfo.TYPE_TELEPHONY
        }
        val prioritas = intArrayOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        )
        for (type in prioritas) {
            val dev = outputs.firstOrNull { it.type == type }
            if (dev != null) return dev
        }
        return outputs.firstOrNull()
    }

    /**
     * Monitor: master dikeluarkan ke perangkat pilihan (headset) lewat jalur TETAP ke perangkat itu,
     * sehingga tidak ikut ke submix. Penting di mode Submix karena Submix mematikan suara asli.
     */
    private fun openMonitor(audio: AudioManager, devId: Int, log: StringBuilder): MonitorWriter {
        val dev = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == devId }
            ?: throw IllegalStateException("perangkat keluaran #$devId tidak ditemukan")
        val minBuf = AudioTrack.getMinBufferSize(
            SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 2 * 2 * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        val ok = t.setPreferredDevice(dev)
        log.appendLine("       monitor: setPreferredDevice(${dev.productName}) = $ok")
        if (!ok) {
            t.release()
            throw IllegalStateException("perangkat keluaran menolak")
        }
        val writer = MonitorWriter(t, cMonitorDrop) { fail(it); playing = false }
        writer.start()
        return writer
    }

    private fun clientUid(o: Any): Int =
        runCatching { o.javaClass.getMethod("getClientUid").invoke(o) as Int }.getOrDefault(-1)

    /** Daftar pemutar & perekam yang sedang aktif, supaya terlihat siapa yang lolos / siapa yang disenyapkan. */
    private fun diagnose(): String {
        val c = ctx ?: return "tidak ada context"
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pm = c.packageManager
        fun pk(uid: Int): String =
            runCatching { pm.getPackagesForUid(uid)?.joinToString(",") }.getOrNull() ?: "?"
        val sb = StringBuilder()
        sb.appendLine("sedang berjalan = $playing")
        sb.appendLine()
        sb.appendLine("== PEMUTAR AKTIF (usage 1=MEDIA 14=GAME 0=UNKNOWN 2=VOIP) ==")
        val pl = am.activePlaybackConfigurations
        if (pl.isEmpty()) sb.appendLine("(tidak ada; putar sesuatu dulu lalu ulangi)")
        for (p in pl) {
            val a = p.audioAttributes
            val uid = clientUid(p)
            sb.appendLine("uid $uid (${pk(uid)}) usage=${a.usage} content=${a.contentType} flags=${a.flags}")
        }
        sb.appendLine()
        sb.appendLine("== PEREKAM AKTIF ==")
        val rc = am.activeRecordingConfigurations
        if (rc.isEmpty()) sb.appendLine("(tidak ada; mulai merekam di aplikasi siaran lalu ulangi)")
        for (r in rc) {
            val uid = clientUid(r)
            val sil = if (Build.VERSION.SDK_INT >= 29) r.isClientSilenced.toString() else "?"
            val dev = r.audioDevice
            sb.appendLine(
                "uid $uid (${pk(uid)}) sumber=${r.clientAudioSource} silenced=$sil " +
                    "perangkat=${dev?.type}/${dev?.productName}"
            )
        }
        sb.appendLine()
        sb.appendLine("== dumpsys audio (baris terkait mix/policy) ==")
        val baris = sh("dumpsys audio").lines()
            .filter { l ->
                val x = l.lowercase()
                "mix" in x || "dynamic" in x || "policy" in x
            }
            .take(40)
        if (baris.isEmpty()) sb.appendLine("(kosong)")
        for (l in baris) sb.appendLine(l.trim().take(160))
        return sb.toString()
    }

    /** Tes mic berbagai cara TANPA mix/policy: mengetahui apakah proses Shizuku boleh merekam sama sekali. */
    private fun micTest(data: Parcel): String = synchronized(cmdLock) {
        if (playing) return "Tes mic: tekan Stop dulu (tes dilakukan saat mix mati)."
        val c = ctx ?: return "tidak ada context"
        val audio = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val micId = if (data.dataAvail() >= 4) data.readInt() else 0
        val sb = StringBuilder("TES MIC (tanpa policy/mix). Bicara atau tepuk keras selama tes.\n")
        for (s in 0..4) {
            sb.append("S$s ${stratNama[s]}: ")
            try {
                val rec = openMic(micId, audio, s, sb)
                val (peak, n, sil) = measure(rec)
                sb.appendLine("dibaca=$n puncak=$peak silenced=$sil")
                runCatching { rec.stop() }
                runCatching { rec.release() }
            } catch (e: Throwable) {
                sb.appendLine("GAGAL ${unwrap(e)}")
            }
        }
        sb.appendLine("puncak 0 pada semua = senyap total (disenyapkan sistem / mic tertutup).")
        return sb.toString()
    }

    private fun setLive(data: Parcel): String {
        if (data.dataAvail() >= 8) {
            volInt = data.readInt().coerceIn(0, 400) / 100f
            volMic = data.readInt().coerceIn(0, 400) / 100f
        }
        if (data.dataAvail() >= 4) {
            limOn = data.readInt() != 0
        }
        if (data.dataAvail() >= 4) {
            volMon = data.readInt().coerceIn(0, 300) / 100f
        }
        return "ok"
    }

    private fun fail(msg: String) {
        lastMsg = msg
    }

    private fun startMix(data: Parcel): String = synchronized(cmdLock) {
        val log = StringBuilder()
        log.appendLine("uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL}")
        if (Process.myUid() != 0) {
            log.appendLine("GAGAL ROOT: service berjalan bukan UID 0.")
            log.appendLine("Jalankan Shizuku menggunakan backend Root Magisk, lalu sambungkan DBX lagi.")
            return log.toString()
        }
        if (playing) return "Sudah berjalan. Tekan Stop dulu."

        // bersihkan sisa percobaan sebelumnya
        runCatching { thread?.join(500) }
        teardown()

        var micId = 0
        var pInt = 100
        var pMic = 100
        var bcUid = -1
        var pLim = 1
        var micOn = true
        var allUsage = true
        var capMode = 0
        var micMode = 0
        var monDev = 0
        var monPct = 50
        var appUid = -1
        appMic = null
        if (data.dataAvail() >= 48) {
            micId = data.readInt()
            pInt = data.readInt()
            pMic = data.readInt()
            bcUid = data.readInt()
            pLim = data.readInt()
            micOn = data.readInt() != 0
            allUsage = data.readInt() != 0
            capMode = data.readInt()
            micMode = data.readInt()
            monDev = data.readInt()
            monPct = data.readInt()
            appUid = data.readInt()
        }
        volMon = monPct.coerceIn(0, 300) / 100f
        volInt = pInt.coerceIn(0, 400) / 100f
        volMic = pMic.coerceIn(0, 400) / 100f
        limOn = pLim != 0
        lastMsg = ""
        for (a in lv) a.set(0)
        grMin.set(1000)
        cUnder.set(0); cIntEmpty.set(0); cMicEmpty.set(0)
        cDrop.set(0); cFailInt.set(0); cFailMic.set(0)
        cBlkInt.set(0); cZeroInt.set(0); cBlkMic.set(0); cZeroMic.set(0); cMonitorDrop.set(0); cVirtualDrop.set(0)
        cFailReturn.set(0); cBlkReturn.set(0); cZeroReturn.set(0); cReturnEmpty.set(0)

        fun step(name: String, block: () -> Unit): Boolean {
            return try {
                block()
                log.appendLine("OK     $name")
                true
            } catch (e: Throwable) {
                log.appendLine("GAGAL  $name -> ${unwrap(e)}")
                false
            }
        }

        fun batal(): String {
            teardown()
            return log.toString()
        }

        val c = ctx
        if (c == null) {
            log.appendLine("GAGAL  context -> Shizuku tidak memberi Context ke service")
            return log.toString()
        }
        val audio = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (monDev == 0) {
            val autoMonitor = pilihMonitorOtomatis(audio)
            if (autoMonitor == null) {
                log.appendLine("GAGAL monitor: tidak ada perangkat keluaran fisik. Jalur LOOP_BACK eksklusif tidak boleh berjalan tanpa monitor.")
                return batal()
            }
            monDev = autoMonitor.id
            log.appendLine("Monitor otomatis dipilih: ${autoMonitor.productName} (device #${autoMonitor.id}).")
        }

        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val polBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val intT = Int::class.javaPrimitiveType

        var rule: Any? = null
        var returnMix: Any? = null

        if (!step("1. aturan: alihkan rekaman MIC/CAMCORDER/dll ke master") {
                val setPreset = AudioAttributes.Builder::class.java.getMethod("setCapturePreset", intT)
                val rb = ruleBuilderCls.getConstructor().newInstance()
                val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
                val capRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
                // UID aplikasi DBX dikecualikan di bawah, sehingga preset VOICE_PERFORMANCE
                // (10) juga bisa dialihkan untuk aplikasi siaran tanpa menangkap mic DBX sendiri.
                val presets = if (Build.VERSION.SDK_INT >= 29) intArrayOf(0, 1, 5, 6, 7, 9, 10)
                else intArrayOf(1, 5, 6, 7, 9)
                val dipakai = StringBuilder()
                for (p in presets) {
                    try {
                        val b = AudioAttributes.Builder()
                        setPreset.invoke(b, p)
                        addRule.invoke(rb, b.build(), capRule)
                        dipakai.append(p).append(' ')
                    } catch (e: Throwable) {
                        log.appendLine("       preset $p ditolak: ${unwrap(e)}")
                    }
                }
                if (dipakai.isEmpty()) throw IllegalStateException("tidak ada preset yang diterima")
                if (appUid >= 0) {
                    val uidRule = ruleCls.getField("RULE_MATCH_UID").getInt(null)
                    val exclude = ruleBuilderCls.getMethod("excludeMixRule", intT, Any::class.java)
                    exclude.invoke(rb, uidRule, Integer.valueOf(appUid))
                    log.appendLine("       UID aplikasi DBX ($appUid) dikecualikan dari capture fisik untuk mencegah feedback mic.")
                }
                log.appendLine("       preset dialihkan: $dipakai")
                rule = ruleBuilderCls.getMethod("build").invoke(rb)
            }) return batal()

        if (!step("2. mix loopback stereo 48 kHz (jalur masuk ke mic)") {
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule)
                mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
                val loop = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
                mixBuilderCls.getMethod("setRouteFlags", intT).invoke(mb, loop)
                mix = mixBuilderCls.getMethod("build").invoke(mb)
            }) return batal()

        fun bangunCap(usages: IntArray, excl: List<Int>) {
            val rb = ruleBuilderCls.getConstructor().newInstance()
            val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
            val usageRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            var n = 0
            for (u in usages) {
                try {
                    addRule.invoke(rb, AudioAttributes.Builder().setUsage(u).build(), usageRule)
                    n++
                } catch (e: Throwable) {
                    log.appendLine("       usage $u ditolak: ${unwrap(e)}")
                }
            }
            if (n == 0) throw IllegalStateException("tidak ada usage yang diterima")
            if (excl.isNotEmpty()) {
                val ex = ruleBuilderCls.getMethod("excludeMixRule", intT, Any::class.java)
                val uidRule = ruleCls.getField("RULE_MATCH_UID").getInt(null)
                for (u in excl) ex.invoke(rb, uidRule, Integer.valueOf(u))
            }
            val capRule = ruleBuilderCls.getMethod("build").invoke(rb)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(capRule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
            val loopback = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
            log.appendLine("       flag rute = $loopback (LOOP_BACK eksklusif; suara sumber dialihkan ke jalur virtual)")
            mixBuilderCls.getMethod("setRouteFlags", intT).invoke(mb, loopback)
            capMix = mixBuilderCls.getMethod("build").invoke(mb)
        }

        // Jalur balik aplikasi broadcast dibuat terpisah dari Input 1.
        // UID broadcast hanya ditangkap untuk monitor; tidak pernah dicampur ke master.
        if (capMode == 0 && bcUid >= 0) {
            step("2c. siapkan jalur balik broadcast khusus monitor (UID $bcUid)") {
                val rb = ruleBuilderCls.getConstructor().newInstance()
                val uidRule = ruleCls.getField("RULE_MATCH_UID").getInt(null)
                val addUidRule = ruleBuilderCls.getMethod("addRule", intT, intT)
                addUidRule.invoke(rb, bcUid, uidRule)
                val uidCaptureRule = ruleBuilderCls.getMethod("build").invoke(rb)
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
                val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(uidCaptureRule)
                mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
                val loopback = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
                mixBuilderCls.getMethod("setRouteFlags", intT).invoke(mb, loopback)
                returnMix = mixBuilderCls.getMethod("build").invoke(mb)
                log.appendLine("       UID broadcast dipisah: MONITOR-ONLY; tidak masuk Input 1/master.")
            }
        }

        var okCap = capMode == 1 // mode Submix: tidak perlu mix tangkap
        if (capMode == 0 && allUsage) {
            // uid proses ini ikut dikecualikan supaya nada suntikan kita sendiri tidak tertangkap lagi
            val ex = mutableListOf(Process.myUid())
            if (bcUid >= 0) ex.add(bcUid)
            okCap = step("2b. mix tangkap SEMUA jenis suara (uid dikecualikan: $ex)") {
                bangunCap(
                    intArrayOf(
                        AudioAttributes.USAGE_UNKNOWN,
                        AudioAttributes.USAGE_MEDIA,
                        AudioAttributes.USAGE_VOICE_COMMUNICATION,
                        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                        AudioAttributes.USAGE_GAME,
                        AudioAttributes.USAGE_ASSISTANT
                    ),
                    ex
                )
            }
        }
        if (!okCap) {
            // uid proses ini dikecualikan supaya monitor / nada suntikan kita tidak tertangkap lagi
            val ex = mutableListOf(Process.myUid())
            if (bcUid >= 0) ex.add(bcUid)
            okCap = step("2b. mix tangkap MEDIA + GAME (uid dikecualikan: $ex)") {
                bangunCap(intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME), ex)
            }
        }
        if (!okCap && monDev == 0) {
            val ex = if (bcUid >= 0) listOf(bcUid) else emptyList()
            okCap = step("2b. mix tangkap MEDIA + GAME tanpa mengecualikan uid sendiri") {
                bangunCap(intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME), ex)
            }
        }
        if (!okCap && bcUid >= 0) {
            log.appendLine("BERHENTI: aplikasi siaran tidak bisa dikecualikan, maka mix tidak dijalankan.")
            return batal()
        }
        if (capMode == 0 && !okCap) {
            log.appendLine("BERHENTI: jalur capture internal tidak berhasil dibuat. Tidak melanjutkan dengan master yang hanya berisi mic.")
            return batal()
        }

        if (!step("3. buat AudioPolicy") {
                val pb = polBuilderCls.getConstructor(Context::class.java).newInstance(c)
                val addMix = polBuilderCls.getMethod("addMix", mixCls)
                addMix.invoke(pb, mix)
                if (capMix != null) addMix.invoke(pb, capMix)
                if (returnMix != null) addMix.invoke(pb, returnMix)
                policy = polBuilderCls.getMethod("build").invoke(pb)
            }) return batal()

        if (!step("4. registerAudioPolicy (butuh MODIFY_AUDIO_ROUTING)") {
                val reg = AudioManager::class.java.getMethod("registerAudioPolicy", polCls)
                val rc = reg.invoke(audio, policy) as Int
                log.appendLine("       hasil register = $rc (0 = sukses)")
                if (rc != 0) throw IllegalStateException("register gagal, kode $rc")
            }) {
            policy = null // belum terdaftar, tidak perlu unregister
            return batal()
        }

        if (!step("5. buat AudioTrack sumber (suntik ke mic)") {
                val t = polCls.getMethod("createAudioTrackSource", mixCls).invoke(policy, mix) as? AudioTrack
                    ?: throw IllegalStateException("createAudioTrackSource mengembalikan null")
                val minFrames = AudioTrack.getMinBufferSize(
                    SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                ) / 4
                val sebelum = t.bufferSizeInFrames
                val target = maxOf(FRAMES * 4, minFrames)
                if (sebelum > target) runCatching { t.setBufferSizeInFrames(target) }
                track = t
                t.play()
                trackBuf = t.bufferSizeInFrames
                log.appendLine(
                    "       buffer track: $sebelum -> $trackBuf frame (${trackBuf * 1000 / SR} ms)"
                )
            }) return batal()

        var ringI: ShortRing? = null
        if (capMix != null) {
            step("5b. sink rekam audio internal (Input 1)") {
                val rec = polCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, capMix) as? AudioRecord
                    ?: throw IllegalStateException("createAudioRecordSink mengembalikan null")
                try {
                    rec.startRecording()
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        throw IllegalStateException("startRecording sink tidak berjalan")
                    }
                } catch (e: Throwable) {
                    runCatching { rec.release() }
                    throw e
                }
                log.appendLine("       buffer sink: ${rec.bufferSizeInFrames} frame")
                val r = ShortRing(FRAMES * 2 * 16)
                ringI = r
                capInt = CaptureThread("internal", rec, r, FRAMES * 2, cFailInt, cDrop, cBlkInt, cZeroInt) { fail(it); playing = false }
            }
        }

        var ringReturn: ShortRing? = null
        if (returnMix != null) {
            try {
                val rec = polCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, returnMix) as? AudioRecord
                    ?: throw IllegalStateException("sink audio balik broadcast mengembalikan null")
                try {
                    rec.startRecording()
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        throw IllegalStateException("sink audio balik broadcast tidak mulai merekam")
                    }
                } catch (e: Throwable) {
                    runCatching { rec.release() }
                    throw e
                }
                val r = ShortRing(FRAMES * 2 * 16)
                ringReturn = r
                capReturn = CaptureThread("broadcast-monitor", rec, r, FRAMES * 2,
                    cFailReturn, cDrop, cBlkReturn, cZeroReturn) { fail(it) }
                log.appendLine("OK     Audio balik broadcast siap: jalur monitor saja.")
            } catch (e: Throwable) {
                log.appendLine("TIDAK TERSEDIA audio balik broadcast -> ${unwrap(e)}")
                log.appendLine("       Master dan siaran tetap berjalan; monitor hanya berisi hasil DBX.")
            }
        }

        if (capMode == 1) {
            step("5b. rekam REMOTE_SUBMIX (Input 1: semua suara keluaran, cara DbxComp)") {
                val rec = openSubmix(log)
                log.appendLine("       buffer submix: ${rec.bufferSizeInFrames} frame")
                val r = ShortRing(FRAMES * 2 * 16)
                ringI = r
                capInt = CaptureThread("internal", rec, r, FRAMES * 2, cFailInt, cDrop, cBlkInt, cZeroInt) { fail(it); playing = false }
            }
            if (bcUid >= 0) {
                log.appendLine("PERHATIAN: mode Submix tidak bisa mengecualikan aplikasi siaran; suaranya bisa ikut masuk master.")
            }
        }

        // Input 2 (mic) dibuat setelah policy aktif; gagal = senyap, tidak membatalkan semuanya
        var ringM: ShortRing? = null
        if (!micOn) {
            log.appendLine("--     Input 2 (mic) DIMATIKAN (mode uji): master hanya berisi Input 1")
        } else if (micMode == 0) {
            val r = ShortRing(FRAMES * 16)
            ringM = r
            appMic = r
            log.appendLine("OK     Input 2 (mic): menunggu kiriman dari aplikasi (mic diambil di aplikasi ini)")
        } else {
            try {
                val rec = openMicBest(micId, audio, log)
                val r = ShortRing(FRAMES * 16)
                ringM = r
                capMic = CaptureThread("mic", rec, r, FRAMES, cFailMic, cDrop, cBlkMic, cZeroMic) { fail(it); playing = false }
                log.appendLine("OK     Input 2 (mic): ${if (micId == 0) "mic default" else "#$micId"}")
            } catch (e: Throwable) {
                log.appendLine("GAGAL  Input 2 (mic) -> ${unwrap(e)}  (diganti senyap)")
            }
        }

        try {
            monitor = openMonitor(audio, monDev, log)
            log.appendLine("OK     Monitor: gabungan master DBX + audio balik broadcast (jika capture diizinkan), volume ${monPct}%.")
        } catch (e: Throwable) {
            log.appendLine("GAGAL  Monitor -> ${unwrap(e)}")
            return batal()
        }

        val t = track!!
        val vw = TrackWriter(t, cVirtualDrop) { fail(it); playing = false }
        virtualWriter = vw
        rInt = ringI
        rMic = ringM
        rRet = ringReturn
        val fi = ringI?.let { Feeder(it, FRAMES * 2) }
        val fm = ringM?.let { Feeder(it, FRAMES) }
        val fr = ringReturn?.let { Feeder(it, FRAMES * 2) }
        playing = true
        vw.start()
        capInt?.start()
        capMic?.start()
        capReturn?.start()
        thread = Thread { mixLoop(t, vw, fi, fm, fr) }.also { it.start() }

        log.appendLine("OK     6. MASTER stereo berjalan: Input 1 internal ${pInt}% + Input 2 mic ${pMic}%" +
            if (limOn) ", limiter AKTIF" else ", limiter mati")
        if (bcUid >= 0 && capMode == 0) {
            log.appendLine("OK     Isolasi broadcast: audio balik diarahkan ke monitor saja; master/virtual mic tidak menerima audio balik.")
        }
        log.appendLine()
        log.appendLine("Sekarang buka aplikasi siaran / perekam dan mulai. Tekan Stop setelah selesai.")
        return log.toString()
    }

    private fun mixLoop(t: AudioTrack, virtual: TrackWriter, fi: Feeder?, fm: Feeder?, fr: Feeder?) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val ibuf = ShortArray(FRAMES * 2)
        val mbuf = ShortArray(FRAMES)
        val rbuf = ShortArray(FRAMES * 2)
        val out = ShortArray(FRAMES * 2)
        val monBuf = ShortArray(FRAMES * 2)
        val rel = (1.0 - exp(-1.0 / (0.2 * SR))).toFloat() // lepas ~200 ms
        val minOp = IntBinaryOperator { x, y -> if (x < y) x else y }
        val maxOp = IntBinaryOperator { x, y -> if (x > y) x else y }
        var gi = volInt
        var gm = volMic
        var lim = 1f
        var blk = 0
        var baseUr = 0
        var nextTick = 0L
        try {
            while (playing) {
                if (fi == null || !fi.pull(ibuf, cIntEmpty, cDrop)) java.util.Arrays.fill(ibuf, 0.toShort())
                if (fm == null || !fm.pull(mbuf, cMicEmpty, cDrop)) java.util.Arrays.fill(mbuf, 0.toShort())
                // Audio balik aplikasi siaran hanya dibaca untuk monitor; tidak menyentuh out/master.
                if (fr == null || !fr.pull(rbuf, cReturnEmpty, cDrop)) java.util.Arrays.fill(rbuf, 0.toShort())

                var pret = 0
                for (k in 0 until rbuf.size) {
                    val v = abs(rbuf[k].toInt())
                    if (v > pret) pret = v
                }
                lv[6].accumulateAndGet(pret, maxOp)

                val on = limOn
                val di = (volInt - gi) / FRAMES // volume berubah halus sepanjang blok
                val dm = (volMic - gm) / FRAMES
                var p1 = 0f; var p1g = 0f; var p2 = 0f; var p2g = 0f
                var pl = 0f; var pr = 0f; var gmin = 1f

                for (i in 0 until FRAMES) {
                    gi += di
                    gm += dm
                    val a = ibuf[2 * i].toFloat()
                    val b = ibuf[2 * i + 1].toFloat()
                    val m = mbuf[i].toFloat()
                    val ia = a * gi
                    val ib = b * gi
                    val mm = m * gm
                    p1 = max(p1, max(abs(a), abs(b)))
                    p1g = max(p1g, max(abs(ia), abs(ib)))
                    p2 = max(p2, abs(m))
                    p2g = max(p2g, abs(mm))
                    var l = ia + mm
                    var r = ib + mm
                    if (on) {
                        val pk = max(abs(l), abs(r))
                        val need = if (pk > CEIL) CEIL / pk else 1f
                        lim += (need - lim) * (if (need < lim) ATT else rel)
                        l *= lim
                        r *= lim
                    } else {
                        lim = 1f
                    }
                    if (lim < gmin) gmin = lim
                    pl = max(pl, abs(l))
                    pr = max(pr, abs(r))
                    out[2 * i] = clip16(l)
                    out[2 * i + 1] = clip16(r)
                }

                lv[0].accumulateAndGet(p1.toInt(), maxOp)
                lv[1].accumulateAndGet(p1g.toInt(), maxOp)
                lv[2].accumulateAndGet(p2.toInt(), maxOp)
                lv[3].accumulateAndGet(p2g.toInt(), maxOp)
                lv[4].accumulateAndGet(pl.toInt(), maxOp)
                lv[5].accumulateAndGet(pr.toInt(), maxOp)
                grMin.accumulateAndGet((gmin * 1000f).toInt(), minOp)

                val mt = monitor
                if (mt != null) {
                    val gmon = volMon
                    var pmon = 0
                    for (k in 0 until out.size) {
                        val monitorMix = out[k].toFloat() + rbuf[k].toFloat()
                        monBuf[k] = clip16(monitorMix * gmon)
                        val av = abs(monBuf[k].toInt())
                        if (av > pmon) pmon = av
                    }
                    lv[7].accumulateAndGet(pmon, maxOp)
                    mt.submit(monBuf)
                }

                virtual.submit(out)
                blk++
                if (blk == 25) baseUr = t.underrunCount
                if (blk > 25) cUnder.set(t.underrunCount - baseUr)

                // Mixer memakai clock blok 10 ms sendiri; writer virtual tidak boleh menahan monitor.
                if (nextTick == 0L) nextTick = System.nanoTime()
                nextTick += 10_000_000L
                val waitNs = nextTick - System.nanoTime()
                if (waitNs > 0) {
                    java.util.concurrent.locks.LockSupport.parkNanos(waitNs)
                } else if (waitNs < -30_000_000L) {
                    nextTick = System.nanoTime()
                }
            }
        } catch (e: Throwable) {
            fail("mixer berhenti: $e")
        } finally {
            playing = false
            // berhenti sendiri (error) -> lepas policy supaya mic aplikasi lain kembali normal
            teardown()
        }
    }

    private fun unregister(am: AudioManager?) {
        val p = policy ?: return
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val a = am ?: ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: throw IllegalStateException("tidak ada AudioManager")
        AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(a, p)
    }

    private fun teardown(): String = synchronized(tearLock) {
        val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        capInt?.stopAndRelease()
        capInt = null
        capMic?.stopAndRelease()
        capMic = null
        capReturn?.stopAndRelease()
        capReturn = null
        val vw = virtualWriter
        virtualWriter = null
        if (vw != null) {
            vw.stopAndRelease()
        } else {
            runCatching { track?.stop() }
            runCatching { track?.release() }
        }
        track = null
        monitor?.stopAndRelease()
        monitor = null
        var res = "tidak ada policy aktif."
        if (policy != null) {
            val r = runCatching { unregister(am) }
            res = if (r.isSuccess) "policy dilepas."
            else "unregister gagal: ${r.exceptionOrNull()?.let { unwrap(it) }}"
        }
        policy = null
        mix = null
        capMix = null
        appMic = null
        rInt = null
        rMic = null
        rRet = null
        return res
    }

    private fun stopMix(): String = synchronized(cmdLock) {
        playing = false
        runCatching { thread?.join(3000) }
        val res = teardown()
        thread = null
        lastMsg = ""
        return "Berhenti, $res"
    }
}
