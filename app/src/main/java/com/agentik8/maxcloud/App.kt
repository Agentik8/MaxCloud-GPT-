package com.agentik8.maxcloud

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        UploadManager.init(this)
    }
}
