/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Layanan aksesibilitas KOSONG. Tidak membaca layar, tidak menerima event, tidak melakukan apa pun.
 *
 * Satu-satunya tujuan: Android memperlakukan UID aplikasi yang punya layanan aksesibilitas aktif
 * secara khusus pada aturan capture mic bersamaan. Dugaannya, mic DBX (MicService, UID yang sama)
 * tidak lagi dibisukan saat aplikasi siaran naik ke layar depan dan ikut merekam.
 * Ini PERLU DIUJI di HP; hasilnya terlihat di status "mic aplikasi" dan di Diagnosa (silenced=...).
 */
class DbxA11yService : AccessibilityService() {

    companion object {
        @Volatile var aktif: Boolean = false
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        aktif = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // sengaja kosong
    }

    override fun onInterrupt() {
        // sengaja kosong
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        aktif = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        aktif = false
        super.onDestroy()
    }
}
