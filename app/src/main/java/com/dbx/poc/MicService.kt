/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process

/**
 * Mic fisik ditangkap oleh proses aplikasi (izin RECORD_AUDIO normal), lalu dikirim
 * ke mixer privileged. UID aplikasi dikecualikan dari capture policy agar mic fisik
 * ini tidak masuk kembali ke virtual-mic route dan menimbulkan feedback.
 */
class MicService : Service() {

    companion object {
        const val EXTRA_DEVICE = "dev"
        @Volatile var target: IBinder? = null
        @Volatile var info: String = ""

        // Pantauan sinyal mic untuk layar status (ditulis hanya oleh thread rekam mic).
        @Volatile var dibisukan: Int = -1 // -1 belum diketahui, 0 normal, 1 dibisukan sistem
        @Volatile var blok: Long = 0L // jumlah blok 10 ms yang berhasil dibaca
        @Volatile var blokNol: Long = 0L // blok yang seluruhnya nol-murni
        @Volatile var gagalKirim: Int = 0 // blok yang gagal dikirim ke mixer
    }

    @Volatile private var run = false
    private var rec: AudioRecord? = null
    private var th: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startFg()
        stopWork()
        val err = begin(intent.getIntExtra(EXTRA_DEVICE, 0))
        if (err != null) {
            info = err
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("dbxpoc_mic", "Mic untuk DBX", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "dbxpoc_mic")
            .setContentTitle("DBX PoC")
            .setContentText("Input mikrofon dikirim ke mixer")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(5, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(5, n)
        }
    }

    private fun begin(deviceId: Int): String? {
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).let { if (it > 0) it else FRAMES * 2 * 4 }
        val bytes = maxOf(minBuf, FRAMES * 2 * 4)

        // VOICE_PERFORMANCE tidak dimasukkan ke capture policy. Jika vendor tidak
        // mendukungnya, fallback aman karena UID aplikasi dikecualikan dari policy.
        val sources = if (Build.VERSION.SDK_INT >= 29) {
            listOf(
                MediaRecorder.AudioSource.VOICE_PERFORMANCE,
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            )
        } else {
            listOf(MediaRecorder.AudioSource.MIC)
        }

        val failures = StringBuilder()
        for (source in sources) {
            var candidate: AudioRecord? = null
            try {
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                val builder = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bytes)
                // Android 11+: tandai capture DBX sebagai non-privacy-sensitive.
                // Ini meminta coexistence ketika aplikasi lain membuka mic sensitif;
                // keputusan akhir tetap berada pada kebijakan audio sistem/vendor.
                if (Build.VERSION.SDK_INT >= 30) {
                    builder.setPrivacySensitive(false)
                }
                candidate = builder.build()

                if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord tidak terinisialisasi")
                }
                if (deviceId != 0) {
                    val am = getSystemService(android.media.AudioManager::class.java)
                    val dev = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
                        .firstOrNull { it.id == deviceId }
                        ?: throw IllegalStateException("perangkat mic #$deviceId tidak ditemukan")
                    if (!candidate.setPreferredDevice(dev)) {
                        throw IllegalStateException("perangkat ${dev.productName} menolak routing")
                    }
                }
                candidate.startRecording()
                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("startRecording tidak berjalan")
                }
                val opened = candidate
                    ?: throw IllegalStateException("AudioRecord kosong")
                rec = opened
                dibisukan = -1
                blok = 0L
                blokNol = 0L
                gagalKirim = 0
                run = true
                val privacyMode = if (Build.VERSION.SDK_INT >= 30) "non-sensitive" else "default"
                info = "mic aktif; source=$source; capture=$privacyMode"
                th = Thread { loop(opened) }.also { it.start() }
                return null
            } catch (e: Throwable) {
                runCatching { candidate?.stop() }
                runCatching { candidate?.release() }
                failures.append("source $source: ${e.message}; ")
            }
        }
        return "Mic gagal dibuka. ${failures}"
    }

    private fun loop(r: AudioRecord) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val samples = ShortArray(FRAMES)
        val bytes = ByteArray(FRAMES * 2)
        var bad = 0
        var fails = 0
        var lastConfigCheck = 0L
        while (run) {
            if (Build.VERSION.SDK_INT >= 29) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastConfigCheck >= 500) {
                    lastConfigCheck = now
                    val silenced = runCatching { r.activeRecordingConfiguration?.isClientSilenced }.getOrNull()
                    if (silenced != null) {
                        dibisukan = if (silenced) 1 else 0
                        info = if (silenced) "mic dibuka tetapi DISILENCE oleh sistem" else "mic aktif; capture berjalan"
                    }
                }
            }
            var off = 0
            while (run && off < FRAMES) {
                val n = r.read(samples, off, FRAMES - off, AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    off += n
                    bad = 0
                } else if (n == 0) {
                    java.util.concurrent.locks.LockSupport.parkNanos(500_000L)
                } else {
                    bad++
                    if (bad > 30 || n == AudioRecord.ERROR_DEAD_OBJECT) {
                        info = "mic berhenti; kode=$n"
                        run = false
                        break
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L)
                }
            }
            if (!run || off != FRAMES) break

            var nz = false
            for (i in 0 until FRAMES) {
                val v = samples[i].toInt()
                if (v != 0) nz = true
                bytes[2 * i] = (v and 0xFF).toByte()
                bytes[2 * i + 1] = (v shr 8).toByte()
            }
            blok++
            if (!nz) blokNol++
            val binder = target
            if (binder == null) {
                info = "menunggu mixer privileged"
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L)
                continue
            }
            val data = Parcel.obtain()
            try {
                data.writeByteArray(bytes)
                if (!binder.transact(8, data, null, IBinder.FLAG_ONEWAY)) {
                    fails++
                    gagalKirim++
                    if (fails > 30) {
                        info = "mixer tidak menerima blok mic"
                        run = false
                    }
                } else {
                    fails = 0
                }
            } catch (e: Throwable) {
                fails++
                gagalKirim++
                if (fails > 30) {
                    info = "koneksi mixer gagal: ${e.message}"
                    run = false
                }
            } finally {
                data.recycle()
            }
        }
        runCatching { r.stop() }
    }

    private fun stopWork() {
        run = false
        runCatching { th?.join(1000) }
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        rec = null
        th = null
    }

    override fun onDestroy() {
        stopWork()
        dibisukan = -1
        super.onDestroy()
    }
}
