package com.zerotts.reader

import android.app.Application

class TtsApp : Application() {
    lateinit var settings: SettingsStore
        private set
    lateinit var engine: PlaybackEngine
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsStore(this)
        engine = PlaybackEngine(this)
        Diag.start(this, settings)
    }

    companion object {
        lateinit var instance: TtsApp
            private set
    }
}
